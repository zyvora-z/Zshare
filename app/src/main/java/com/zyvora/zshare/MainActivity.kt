package com.zyvora.zshare

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.View
import android.widget.*
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.integration.android.IntentIntegrator
import java.io.*
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.Executors

class MainActivity : Activity() {
    companion object {
        private const val PORT = 8988
        private const val MAGIC = 0x5A595652
        private const val PICK = 510
        private const val PERMISSION = 511
        private const val BT_REQUEST = 512
        private const val MAX_SIZE = 8L * 1024 * 1024 * 1024
    }
    private val worker = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var fileText: TextView
    private lateinit var qrImage: ImageView
    private lateinit var qrHint: TextView
    private lateinit var progress: ProgressBar
    private var selectedUri: Uri? = null
    private var selectedName = ""
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    private var server: ServerSocket? = null
    @Volatile private var serverStarted = false
    @Volatile private var token = ""
    @Volatile private var sending = false
    private var receiving = false
    private var pendingQr = ""
    private var pendingAction = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.statusText)
        fileText = findViewById(R.id.fileText)
        qrImage = findViewById(R.id.qrImage)
        qrHint = findViewById(R.id.qrHint)
        progress = findViewById(R.id.progressBar)
        findViewById<Button>(R.id.sendButton).setOnClickListener { chooseFile() }
        findViewById<Button>(R.id.receiveButton).setOnClickListener { beginReceive() }
        startServer()
    }

    private fun bluetoothReady(): Boolean {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) { showStatus("بلوتوث در این گوشی در دسترس نیست."); return false }
        if (Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.BLUETOOTH_CONNECT), PERMISSION)
            return false
        }
        return try {
            if (!adapter.isEnabled) {
                startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), BT_REQUEST)
                showStatus("روشن‌کردن بلوتوث را در پنجره اندروید تأیید کن.")
                false
            } else true
        } catch (_: SecurityException) { showStatus("مجوز بلوتوث لازم است."); false }
    }

    private fun wifiPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33)
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.ACCESS_FINE_LOCATION)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasWifiPermission(): Boolean =
        wifiPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun requestWifiPermission() {
        ActivityCompat.requestPermissions(this, wifiPermissions(), PERMISSION)
    }

    private fun chooseFile() {
        pendingAction = "send"
        if (!bluetoothReady()) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, PICK)
    }

    @Deprecated("Legacy result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == IntentIntegrator.REQUEST_CODE) {
            val scan = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
            if (scan?.contents != null) connectFromQr(scan.contents)
            else showStatus("اسکن QR لغو شد.")
            return
        }
        if (requestCode == BT_REQUEST) {
            if (resultCode == RESULT_OK) {
                val action = pendingAction
                pendingAction = ""
                if (action == "receive") beginReceive() else if (action == "send") chooseFile()
            } else showStatus("بلوتوث روشن نشد.")
            return
        }
        if (requestCode == PICK && resultCode == RESULT_OK) {
            selectedUri = data?.data ?: return
            selectedName = displayName(selectedUri!!)
            fileText.text = "فایل انتخاب‌شده: " + selectedName
            scanQr()
        }
        if (requestCode == BT_REQUEST && resultCode == RESULT_OK && selectedUri == null) showStatus("بلوتوث روشن شد؛ دریافت را دوباره انتخاب کن.")
    }

    private fun displayName(uri: Uri): String {
        var name = "shared_file"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(0) ?: name
        }
        return File(name).name
    }

    private fun scanQr() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), PERMISSION)
            return
        }
        IntentIntegrator(this).apply {
            setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            setPrompt("QR گوشی دریافت‌کننده را اسکن کن")
            setBeepEnabled(false)
            setOrientationLocked(true)
        }.initiateScan()
    }

    private fun beginReceive() {
        pendingAction = "receive"
        if (!bluetoothReady()) return
        if (!hasWifiPermission()) {
            requestWifiPermission()
            return
        }
        receiving = true
        sending = false
        startServer()
        showStatus("در حال آماده‌سازی هات‌اسپات...")
        val wifi = getSystemService(WIFI_SERVICE) as WifiManager
        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    hotspot = reservation
                    val (ssid, pass) = try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            val config = reservation.softApConfiguration
                            (config.ssid ?: "") to (config.passphrase ?: "")
                        } else {
                            @Suppress("DEPRECATION")
                            val config = reservation.wifiConfiguration
                            config?.SSID?.trim('"').orEmpty() to config?.preSharedKey?.trim('"').orEmpty()
                        }
                    } catch (e: Exception) {
                        showStatus("خواندن مشخصات هات‌اسپات ناموفق بود: " + (e.message ?: "خطا"))
                        return
                    }
                    if (ssid.isBlank()) { showStatus("اندروید نام هات‌اسپات را برنگرداند."); return }
                    token = newToken()
                    val hotspotIp = findHotspotIp()
                    if (hotspotIp.isBlank()) { showStatus("IP هات‌اسپات پیدا نشد؛ اتصال QR ممکن نیست."); return }
                    val qr = "zshare://connect?ssid=" + Uri.encode(ssid) +
                        "&password=" + Uri.encode(pass) + "&ip=" + hotspotIp + "&port=" + PORT +
                        "&token=" + Uri.encode(token)
                    main.post {
                        qrImage.setImageBitmap(createQr(qr))
                        qrImage.visibility = View.VISIBLE
                        qrHint.visibility = View.VISIBLE
                        qrHint.text = "QR را با گوشی فرستنده اسکن کن؛ تا پایان انتقال این صفحه را باز نگه دار."
                        showStatus("هات‌اسپات روشن شد؛ منتظر اسکن QR هستم.")
                    }
                }
                override fun onStopped() {
                    hotspot = null
                    showStatus("هات‌اسپات توسط سیستم متوقف شد. دوباره دریافت را بزن.")
                }
                override fun onFailed(reason: Int) {
                    val detail = when (reason) {
                        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "کانال Wi-Fi در دسترس نیست."
                        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> "هات‌اسپات معمولی یا حالت ناسازگار Wi-Fi فعال است؛ آن را خاموش کن و دوباره تلاش کن."
                        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "سیاست دستگاه اجازه ساخت هات‌اسپات محلی نمی‌دهد."
                        else -> "خطای عمومی سیستم Wi-Fi."
                    }
                    showStatus("ساخت هات‌اسپات ناموفق بود: " + detail + " (کد " + reason + ")")
                }
            }, main)
        } catch (e: Exception) { showStatus("خطای هات‌اسپات: " + (e.message ?: "نامشخص")) }
    }

    private fun findHotspotIp(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            val found = mutableListOf<Pair<Int, String>>()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                val addresses = networkInterface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        val ip = address.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("172.20.")) {
                            val iface = networkInterface.name.lowercase()
                            val priority = if (iface.contains("ap") || iface.contains("wlan")) 0 else 1
                            found.add(priority to ip)
                        }
                    }
                }
            }
            return found.sortedBy { it.first }.firstOrNull()?.second ?: "192.168.49.1"
        } catch (_: Exception) { return "" }
    }

    private fun createQr(value: String): android.graphics.Bitmap {
        val matrix = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 720, 720)
        val pixels = IntArray(720 * 720)
        for (y in 0 until 720) for (x in 0 until 720)
            pixels[y * 720 + x] = if (matrix[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
        return android.graphics.Bitmap.createBitmap(pixels, 720, 720, android.graphics.Bitmap.Config.ARGB_8888)
    }

    private fun connectFromQr(raw: String) {
        try {
            val qr = Uri.parse(raw)
            require(qr.scheme == "zshare" && qr.host == "connect") { "QR متعلق به ZYVORA Share نیست." }
            val ssid = qr.getQueryParameter("ssid") ?: error("SSID در QR نیست.")
            val pass = qr.getQueryParameter("password") ?: ""
            // The QR's advertised IP can be stale or belong to another interface.
            // Resolve the actual hotspot gateway from the Wi-Fi network after Android connects.
            val port = (qr.getQueryParameter("port") ?: PORT.toString()).toInt()
            token = qr.getQueryParameter("token") ?: error("توکن امنیتی موجود نیست.")
            if (Build.VERSION.SDK_INT < 29) { showStatus("اتصال خودکار QR به Android 10 یا جدیدتر نیاز دارد."); return }
            if (!hasWifiPermission()) {
                pendingQr = raw
                requestWifiPermission()
                return
            }
            showStatus("درخواست اتصال به گوشی مقصد...")
            val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).apply {
                if (pass.isNotEmpty()) setWpa2Passphrase(pass)
            }.build()
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .setNetworkSpecifier(spec).build()
            val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            cm.requestNetwork(request, object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val gateway = resolveHotspotGateway(network)
                    if (gateway.isNullOrBlank()) {
                        sending = false
                        showStatus("شبکه Wi-Fi وصل شد، اما آدرس گوشی دریافت‌کننده پیدا نشد. دریافت را دوباره فعال و QR تازه اسکن کن.")
                        return
                    }
                    showStatus("اتصال محلی برقرار شد؛ انتقال فایل شروع می‌شود.")
                    sendFile(network, gateway, port)
                }
                override fun onUnavailable() { sending = false; showStatus("اتصال انجام نشد؛ QR را دوباره اسکن کن.") }
            })
            showStatus("درخواست اتصال را در پنجره اندروید تأیید کن.")
        } catch (e: Exception) { showStatus("QR نامعتبر است: " + (e.message ?: "خطا")) }
    }

    private fun resolveHotspotGateway(network: Network): String? {
        return try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val properties = cm.getLinkProperties(network) ?: return null
            properties.routes.firstOrNull { route ->
                route.isDefaultRoute && route.gateway is Inet4Address &&
                    !route.gateway.isAnyLocalAddress && !route.gateway.isLoopbackAddress
            }?.gateway?.hostAddress
        } catch (_: Exception) {
            null
        }
    }

    private fun sendFile(network: Network, host: String, port: Int) {
        if (sending) return
        sending = true
        val uri = selectedUri ?: run { showStatus("فایلی انتخاب نشده."); sending = false; return }
        worker.execute {
            try {
                val size = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                require(size in -1L..MAX_SIZE) { "حجم فایل مجاز نیست." }
                if (size < 0L) main.post { progress.isIndeterminate = true }
                network.socketFactory.createSocket().use { socket ->
                    socket.tcpNoDelay = true
                    socket.keepAlive = true
                    socket.connect(InetSocketAddress(host, port), 25000)
                    val out = DataOutputStream(socket.getOutputStream())
                    out.writeInt(MAGIC)
                    out.writeUTF(token)
                    out.writeUTF(selectedName)
                    out.writeLong(size)
                    contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(65536)
                        var sent = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            sent += count
                            require(sent <= MAX_SIZE) { "حجم فایل از سقف مجاز بیشتر است." }
                            if (size > 0) main.post { progress.progress = (sent * 100 / size).toInt().coerceIn(0, 100) }
                        }
                    } ?: error("فایل قابل خواندن نیست.")
                    out.flush()
                }
                showStatus("ارسال کامل شد.")
                main.post { progress.isIndeterminate = false; progress.progress = 100 }
            } catch (e: Exception) {
                sending = false
                main.post { progress.isIndeterminate = false }
                val detail = e.message ?: "خطای شبکه"
                showStatus(if (detail.contains("ENETUNREACH", true)) "مسیر اتصال به گوشی دریافت‌کننده برقرار نشد. دریافت‌کننده باید هات‌اسپات را دوباره فعال کند و QR جدید نمایش دهد." else "ارسال ناموفق: " + detail)
            }
        }
    }

    private fun startServer() {
        if (serverStarted) return
        serverStarted = true
        worker.execute {
            try {
                val listener = ServerSocket(PORT)
                server = listener
                while (!listener.isClosed) {
                    val socket = listener.accept()
                    worker.execute { receiveFile(socket) }
                }
            } catch (e: Exception) {
                if (!isFinishing) showStatus("سرویس دریافت متوقف شد: " + (e.message ?: "خطا"))
            } finally { serverStarted = false }
        }
    }

    private fun receiveFile(socket: java.net.Socket) {
        var target: File? = null
        try {
            socket.use { client ->
                client.soTimeout = 120000
                val input = DataInputStream(client.getInputStream())
                require(input.readInt() == MAGIC) { "پروتکل ناشناخته است." }
                require(input.readUTF() == token && token.isNotBlank()) { "توکن نشست نامعتبر است." }
                val name = safeName(input.readUTF())
                val size = input.readLong()
                require(size in -1L..MAX_SIZE) { "حجم فایل نامعتبر است." }
                val folder = File(getExternalFilesDir(null), "Received").apply { mkdirs() }
                target = File(folder, uniqueName(folder, name))
                target!!.outputStream().buffered().use { output ->
                    val buffer = ByteArray(65536)
                    var received = 0L
                    while (size < 0L || received < size) {
                        val wanted = if (size < 0L) buffer.size else minOf(buffer.size.toLong(), size - received).toInt()
                        val count = input.read(buffer, 0, wanted)
                        if (count < 0) break
                        received += count
                        require(received <= MAX_SIZE) { "حجم فایل از سقف مجاز بیشتر است." }
                        output.write(buffer, 0, count)
                        if (size > 0L) main.post { progress.progress = (received * 100 / size).toInt().coerceIn(0, 100) }
                    }
                    require(size < 0L || received == size) { "انتقال ناقص بود." }
                }
            }
            val file = target ?: error("فایل ذخیره نشد.")
            saveToDownloads(file)
            main.post { progress.isIndeterminate = false; progress.progress = 100 }
            showStatus("دریافت کامل شد: " + file.name)
        } catch (e: Exception) {
            target?.delete()
            main.post { progress.isIndeterminate = false }
            showStatus("دریافت ناموفق: " + (e.message ?: "خطا"))
        }
    }

    private fun saveToDownloads(file: File) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime(file.name))
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/ZYVORA Share")
        }
        val collection = if (Build.VERSION.SDK_INT >= 29)
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Files.getContentUri("external")
        val uri = contentResolver.insert(collection, values) ?: error("ذخیره در Downloads ناموفق بود.")
        try {
            contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: error("فایل مقصد باز نشد.")
        } catch (e: Exception) { contentResolver.delete(uri, null, null); throw e }
    }

    private fun mime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        "pdf" -> "application/pdf"
        "apk" -> "application/vnd.android.package-archive"
        else -> "application/octet-stream"
    }

    private fun safeName(value: String): String =
        File(value.replace("\\\\", "/")).name.replace(Regex("[\\\\u0000-\\\\u001F]"), "_").take(180).ifBlank { "shared_file" }

    private fun uniqueName(folder: File, name: String): String {
        if (!File(folder, name).exists()) return name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var n = 1
        while (true) {
            val candidate = if (ext.isBlank()) base + "_" + n else base + "_" + n + "." + ext
            if (!File(folder, candidate).exists()) return candidate
            n++
        }
    }

    private fun newToken(): String {
        val bytes = ByteArray(20)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun showStatus(message: String) { main.post { status.text = message } }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == PERMISSION && results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) {
            when {
                pendingAction == "receive" -> { pendingAction = ""; beginReceive() }
                pendingAction == "send" && selectedUri == null -> { pendingAction = ""; chooseFile() }
                pendingQr.isNotBlank() -> { val qr = pendingQr; pendingQr = ""; connectFromQr(qr) }
                receiving -> beginReceive()
                selectedUri != null -> scanQr()
            }
        } else if (requestCode == PERMISSION) {
            pendingAction = ""
            showStatus("مجوز لازم تأیید نشد.")
        }
    }

    override fun onDestroy() {
        try { server?.close() } catch (_: Exception) {}
        try { hotspot?.close() } catch (_: Exception) {}
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        super.onDestroy()
    }
}