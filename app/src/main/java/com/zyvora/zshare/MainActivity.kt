package com.zyvora.zshare

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.p2p.*
import android.os.*
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.*
import androidx.core.content.FileProvider
import java.io.*
import java.net.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    companion object {
        const val PORT = 8988
        const val PICK = 501
        const val PERMISSION = 701
        const val MAGIC = 0x5A595652
        const val MAX_SIZE = 8L * 1024 * 1024 * 1024
    }

    private val pool = Executors.newCachedThreadPool()
    private val handler = Handler(Looper.getMainLooper())
    private val serverStarted = AtomicBoolean(false)
    private var server: ServerSocket? = null
    private var manager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    private var fileUri: Uri? = null
    private var selectedApkFile: File? = null
    private var sendMode = false
    private var receiveMode = false
    private var connecting = false
    private var sending = false
    private var retries = 0
    private var installAfterPermission: File? = null

    private lateinit var status: TextView
    private lateinit var selected: TextView
    private lateinit var ipInput: EditText
    private lateinit var progress: ProgressBar
    private lateinit var peersText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.statusText)
        selected = findViewById(R.id.selectedFileText)
        ipInput = findViewById(R.id.ipInput)
        progress = findViewById(R.id.progressBar)
        peersText = findViewById(R.id.peerText)
        findViewById<Button>(R.id.sendButton).setOnClickListener { showSendOptions() }
        findViewById<Button>(R.id.receiveButton).setOnClickListener { startReceiving() }
        findViewById<Button>(R.id.wifiDirectButton).setOnClickListener {
            if (sendMode) discover() else startReceiving()
        }
        findViewById<Button>(R.id.hotspotButton).setOnClickListener { hotspotAction() }
        setupP2p()
        startServer()
        askPermission()
    }

    private fun showSendOptions() {
        AlertDialog.Builder(this).setTitle("چه چیزی ارسال شود؟")
            .setItems(arrayOf("فایل از حافظه", "برنامه نصب‌شده")) { _, choice ->
                if (choice == 0) chooseFile() else chooseInstalledApp()
            }.show()
    }

    private fun chooseInstalledApp() {
        pool.execute {
            try {
                val apps = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
                    .filter { (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 }
                    .filter { it.splitSourceDirs.isNullOrEmpty() }
                    .sortedBy { it.loadLabel(packageManager).toString().lowercase() }
                runOnUiThread {
                    if (apps.isEmpty()) { toast("برنامه قابل انتقال تک‌فایلی پیدا نشد."); return@runOnUiThread }
                    val labels = apps.map { it.loadLabel(packageManager).toString() }.toTypedArray()
                    AlertDialog.Builder(this).setTitle("انتخاب برنامه")
                        .setItems(labels) { _, index -> exportInstalledApp(apps[index]) }
                        .setNegativeButton("لغو", null).show()
                }
            } catch (e: Exception) { runOnUiThread { toast("فهرست برنامه‌ها خوانده نشد: " + e.message) } }
        }
    }

    private fun exportInstalledApp(app: android.content.pm.ApplicationInfo) {
        pool.execute {
            try {
                val source = File(app.sourceDir)
                val folder = File(cacheDir, "shared_apks").apply { mkdirs() }
                val label = app.loadLabel(packageManager).toString().replace(Regex("[^A-Za-z0-9._-]"), "_").take(60).ifBlank { "app" }
                val output = File(folder, label + ".apk")
                source.inputStream().use { input -> output.outputStream().use { input.copyTo(it) } }
                runOnUiThread {
                    selectedApkFile = output
                    fileUri = null
                    selected.text = app.loadLabel(packageManager).toString() + " • APK"
                    progress.progress = 0
                    sendMode = true
                    receiveMode = false
                    connecting = false
                    sending = false
                    discover()
                }
            } catch (e: Exception) { runOnUiThread { toast("استخراج APK ناموفق بود: " + e.message) } }
        }
    }
    private fun chooseFile() {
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
        if (requestCode != PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        fileUri = uri
        selectedApkFile = null
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        val name = fileName(uri)
        selected.text = name
        progress.progress = 0
        sendMode = true
        receiveMode = false
        connecting = false
        sending = false
        discover()
    }

    private fun fileName(uri: Uri): String {
        var name = "shared_file"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(0) ?: name
        }
        return File(name).name
    }

    private fun setupP2p() {
        manager = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        channel = manager?.initialize(this, mainLooper) {
            show("ارتباط Wi-Fi Direct قطع شد؛ دوباره تلاش کن.")
            connecting = false
        }
        receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val on = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        if (!on) show("وای‌فای گوشی را روشن کن.")
                    }
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> getPeers()
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> connectionInfo()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(receiver, filter)
    }

    private fun permitted(): Boolean {
        return if (Build.VERSION.SDK_INT >= 33)
            checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) == PackageManager.PERMISSION_GRANTED
        else Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun askPermission() {
        if (Build.VERSION.SDK_INT >= 33 && !permitted())
            requestPermissions(arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES), PERMISSION)
        else if (Build.VERSION.SDK_INT in 23..32 && !permitted())
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), PERMISSION)
    }

    private fun discover() {
        if (!permitted()) { askPermission(); show("مجوز دستگاه‌های نزدیک را تأیید کن."); return }
        val m = manager ?: return
        val c = channel ?: return
        retries = 0
        connecting = false
        sendMode = true
        show("در حال جست‌وجوی گوشی مقصد...")
        discoverAgain(m, c)
    }

    private fun discoverAgain(m: WifiP2pManager, c: WifiP2pManager.Channel) {
        if (!sendMode || connecting || retries >= 12) return
        retries++
        try {
            m.discoverPeers(c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    handler.postDelayed({
                        getPeers()
                        if (sendMode && !connecting) discoverAgain(m, c)
                    }, 1800)
                }
                override fun onFailure(reason: Int) {
                    if (retries < 12) handler.postDelayed({ discoverAgain(m, c) }, 1800)
                    else show("گوشی پیدا نشد؛ گوشی مقصد را روی دریافت بگذار.")
                }
            })
        } catch (_: SecurityException) { show("مجوز Wi-Fi لازم است.") }
    }

    private fun getPeers() {
        val m = manager ?: return
        val c = channel ?: return
        if (!permitted()) return
        try {
            m.requestPeers(c) { list ->
                val devices = list.deviceList.toList().filter { it.status != WifiP2pDevice.UNAVAILABLE }
                runOnUiThread {
                    peersText.text = if (devices.isEmpty()) "در انتظار گوشی مقصد..." else
                        devices.joinToString("\n") { it.deviceName.ifBlank { it.deviceAddress } }
                }
                if (!sendMode || connecting || devices.isEmpty()) return@requestPeers
                if (devices.size == 1) {
                    connecting = true
                    connect(devices[0])
                } else runOnUiThread {
                    AlertDialog.Builder(this).setTitle("انتخاب گوشی مقصد")
                        .setItems(devices.map { it.deviceName.ifBlank { it.deviceAddress } }.toTypedArray()) { _, i ->
                            connecting = true
                            connect(devices[i])
                        }.setNegativeButton("لغو") { _, _ -> sendMode = false }.show()
                }
            }
        } catch (_: SecurityException) { show("مجوز Wi-Fi لازم است.") }
    }

    private fun connect(device: WifiP2pDevice) {
        val m = manager ?: return
        val c = channel ?: return
        try {
            m.connect(c, WifiP2pConfig().apply {
                deviceAddress = device.deviceAddress
                groupOwnerIntent = 0
            }, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { show("در حال اتصال به " + device.deviceName + "...") }
                override fun onFailure(reason: Int) {
                    connecting = false
                    show("اتصال ناموفق بود (" + reason + ").")
                }
            })
        } catch (_: SecurityException) { connecting = false; show("مجوز Wi-Fi لازم است.") }
    }

    private fun connectionInfo() {
        val m = manager ?: return
        val c = channel ?: return
        if (!permitted()) return
        try {
            m.requestConnectionInfo(c) { info ->
                if (!info.groupFormed) return@requestConnectionInfo
                val host = info.groupOwnerAddress?.hostAddress ?: return@requestConnectionInfo
                if (info.isGroupOwner) {
                    receiveMode = true
                    show("اتصال برقرار شد؛ آماده دریافت فایل.")
                } else if (sendMode && !sending) {
                    sending = true
                    show("اتصال برقرار شد؛ انتقال شروع شد.")
                    sendFile(host)
                }
            }
        } catch (_: SecurityException) { show("مجوز Wi-Fi لازم است.") }
    }

    private fun startReceiving() {
        receiveMode = true
        sendMode = false
        connecting = false
        startServer()
        if (!permitted()) { askPermission(); return }
        val m = manager ?: return
        val c = channel ?: return
        show("در حال آماده‌سازی دریافت...")
        try {
            m.createGroup(c, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { show("آماده دریافت؛ در گوشی دیگر ارسال را بزن.") }
                override fun onFailure(reason: Int) {
                    m.requestConnectionInfo(c) { info ->
                        show(if (info.groupFormed && info.isGroupOwner) "گروه آماده است؛ منتظر فایل..." else "ساخت اتصال ناموفق بود (" + reason + ").")
                    }
                }
            })
        } catch (_: SecurityException) { show("مجوز Wi-Fi لازم است.") }
    }

    private fun sendFile(host: String) {
        val uri = fileUri
        val localFile = selectedApkFile
        if (uri == null && localFile == null) { sending = false; show("اول یک فایل یا برنامه انتخاب کن."); return }
        pool.execute {
            try {
                val name = localFile?.name ?: fileName(uri!!)
                val size = localFile?.length() ?: (contentResolver.openAssetFileDescriptor(uri!!, "r")?.use { it.length } ?: -1L)
                Socket().use { socket ->
                    socket.tcpNoDelay = true
                    socket.connect(InetSocketAddress(host, PORT), 20000)
                    DataOutputStream(socket.getOutputStream()).use { out ->
                        out.writeInt(MAGIC)
                        out.writeUTF(name)
                        out.writeLong(size)
                        (localFile?.inputStream() ?: contentResolver.openInputStream(uri!!))?.use { input ->
                            val buffer = ByteArray(65536)
                            var sent = 0L
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                sent += n
                                if (size > 0) runOnUiThread { progress.progress = (sent * 100 / size).toInt().coerceIn(0, 100) }
                            }
                            out.flush()
                        } ?: error("فایل قابل خواندن نیست")
                    }
                }
                show("ارسال کامل شد: " + name)
                runOnUiThread { progress.progress = 100 }
            } catch (e: Exception) {
                sending = false
                show("ارسال ناموفق بود: " + (e.message ?: "خطای شبکه"))
            }
        }
    }

    private fun startServer() {
        if (!serverStarted.compareAndSet(false, true)) return
        pool.execute {
            try {
                val listening = ServerSocket(PORT)
                server = listening
                show("سرویس دریافت آماده است.")
                while (!listening.isClosed) {
                    val client = listening.accept()
                    pool.execute { receiveFile(client) }
                }
            } catch (e: Exception) {
                if (!isFinishing) show("سرویس دریافت متوقف شد: " + (e.message ?: "خطا"))
            } finally { serverStarted.set(false) }
        }
    }

    private fun receiveFile(socket: Socket) {
        var target: File? = null
        try {
            socket.use { client ->
                client.soTimeout = 120000
                val input = DataInputStream(client.getInputStream())
                require(input.readInt() == MAGIC) { "فرمت انتقال ناشناخته است" }
                val name = safeName(input.readUTF())
                val size = input.readLong()
                require(size in -1L..MAX_SIZE) { "حجم فایل غیرمجاز است" }
                val folder = File(filesDir, "received").apply { mkdirs() }
                target = File(folder, uniqueName(folder, name))
                var received = 0L
                target!!.outputStream().buffered().use { output ->
                    val buffer = ByteArray(65536)
                    while (size < 0 || received < size) {
                        val wanted = if (size > 0) minOf(buffer.size.toLong(), size - received).toInt() else buffer.size
                        val n = input.read(buffer, 0, wanted)
                        if (n < 0) break
                        output.write(buffer, 0, n)
                        received += n
                        if (size > 0) runOnUiThread { progress.progress = (received * 100 / size).toInt().coerceIn(0, 100) }
                    }
                }
                if (size >= 0) require(received == size) { "انتقال ناقص بود" }
            }
            val file = target ?: error("فایل ذخیره نشد")
            copyToDownloads(file)
            show("دریافت کامل شد: " + file.name)
            if (file.extension.equals("apk", true)) runOnUiThread {
                AlertDialog.Builder(this).setTitle("برنامه دریافت شد")
                    .setMessage(file.name + "\nبرای نصب باید تأیید اندروید را انجام بدهی.")
                    .setPositiveButton("نصب برنامه") { _, _ -> installApk(file) }
                    .setNegativeButton("بعداً", null).show()
            } else runOnUiThread { toast("فایل در Downloads/ZYVORA Share ذخیره شد.") }
        } catch (e: Exception) {
            target?.delete()
            show("دریافت ناموفق بود: " + (e.message ?: "خطای انتقال"))
        }
    }

    private fun copyToDownloads(file: File) {
        if (Build.VERSION.SDK_INT < 29) return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime(file))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/ZYVORA Share")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: return
        try {
            contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
        } catch (e: Exception) { contentResolver.delete(uri, null, null); throw e }
    }

    private fun mime(file: File): String = when (file.extension.lowercase()) {
        "apk" -> "application/vnd.android.package-archive"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    private fun installApk(file: File) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            installAfterPermission = file
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + packageName)))
            toast("اجازه نصب برنامه برای Zshare را فعال کن.")
            return
        }
        try {
            val uri = FileProvider.getUriForFile(this, packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) { toast("بازکردن نصب‌کننده ناموفق بود: " + e.message) }
    }

    override fun onResume() {
        super.onResume()
        val file = installAfterPermission
        if (file != null && (Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls())) {
            installAfterPermission = null
            installApk(file)
        }
    }

    private fun safeName(value: String): String {
        val clean = File(value.replace("\\", "/")).name.replace(Regex("[\\u0000-\\u001F]"), "_").take(180)
        return clean.ifBlank { "shared_file" }
    }

    private fun uniqueName(folder: File, name: String): String {
        if (!File(folder, name).exists()) return name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var i = 1
        while (true) {
            val candidate = if (ext.isBlank()) base + "_" + i else base + "_" + i + "." + ext
            if (!File(folder, candidate).exists()) return candidate
            i++
        }
    }

    private fun hotspotAction() {
        if (receiveMode) startHotspot() else {
            val input = EditText(this).apply { hint = "IP گوشی دریافت‌کننده" }
            AlertDialog.Builder(this).setTitle("اتصال از طریق هات‌اسپات")
                .setMessage("به هات‌اسپات گوشی مقصد وصل شو و IP نمایش‌داده‌شده در آن گوشی را وارد کن.")
                .setView(input).setPositiveButton("ارسال") { _, _ ->
                    val host = input.text.toString().trim()
                    if (host.isNotEmpty()) { sending = true; sendFile(host) } else toast("IP وارد نشده است.")
                }.setNegativeButton("لغو", null).show()
        }
    }

    private fun startHotspot() {
        if (Build.VERSION.SDK_INT < 26) { toast("هات‌اسپات به Android 8 یا جدیدتر نیاز دارد."); return }
        if (hotspot != null) { toast("هات‌اسپات روشن است."); return }
        val wifi = getSystemService(Context.WIFI_SERVICE) as WifiManager
        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    hotspot = reservation
                    val config = reservation.wifiConfiguration
                    val ip = localIp()
                    runOnUiThread {
                        AlertDialog.Builder(this@MainActivity).setTitle("هات‌اسپات آماده است")
                            .setMessage("نام: " + (config?.SSID ?: "Wi-Fi") + "\nرمز: " + (config?.preSharedKey ?: "تنظیمات Wi-Fi") + "\nIP: " + ip + "\nگوشی فرستنده را به این شبکه وصل کن.")
                            .setPositiveButton("باشه", null).show()
                    }
                    show("هات‌اسپات آماده؛ منتظر فایل...")
                }
                override fun onFailed(reason: Int) { show("هات‌اسپات روشن نشد (" + reason + ").") }
            }, null)
        } catch (_: SecurityException) { show("اجازه هات‌اسپات داده نشده است.") }
    }

    private fun localIp(): String {
        try {
            val all = NetworkInterface.getNetworkInterfaces()
            while (all.hasMoreElements()) {
                val nic = all.nextElement()
                if (!nic.isUp || nic.isLoopback) continue
                val addresses = nic.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet4Address && !address.isLoopbackAddress) {
                        val ip = address.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("172.20.")) return ip
                    }
                }
            }
        } catch (_: Exception) {}
        return "IP پیدا نشد"
    }

    private fun show(message: String) = runOnUiThread { status.text = message }
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    @Deprecated("Legacy permission callback")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == PERMISSION) {
            if (results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED) {
                when { receiveMode -> startReceiving(); sendMode -> discover() }
            } else show("برای اتصال بی‌سیم باید مجوز دستگاه‌های نزدیک را بدهی.")
        }
    }

    override fun onDestroy() {
        try { receiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { server?.close() } catch (_: Exception) {}
        try { hotspot?.close() } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        pool.shutdownNow()
        super.onDestroy()
    }
}
