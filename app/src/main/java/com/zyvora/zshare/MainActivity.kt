package com.zyvora.zshare

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val port = 8988
    private val picker = 501
    private val permissionRequest = 701
    private val executor = Executors.newCachedThreadPool()

    private var selectedUri: Uri? = null
    private var serverSocket: ServerSocket? = null
    private var wifiManager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null

    private var sendPending = false
    private var receivePending = false
    private var connectionRequested = false
    private var transferStarted = false

    private lateinit var status: TextView
    private lateinit var selectedText: TextView
    private lateinit var ipInput: EditText
    private lateinit var progress: ProgressBar
    private lateinit var peerText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.statusText)
        selectedText = findViewById(R.id.selectedFileText)
        ipInput = findViewById(R.id.ipInput)
        progress = findViewById(R.id.progressBar)
        peerText = findViewById(R.id.peerText)

        findViewById<Button>(R.id.sendButton).setOnClickListener { openFilePicker() }
        findViewById<Button>(R.id.receiveButton).setOnClickListener { beginReceiveMode() }
        findViewById<Button>(R.id.wifiDirectButton).setOnClickListener { discoverPeers() }
        findViewById<Button>(R.id.hotspotButton).setOnClickListener { startLocalHotspot() }

        setupWifiDirect()
        startReceiver()
        requestWifiPermissionIfNeeded()
    }

    private fun openFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, picker)
    }

    @Deprecated("Deprecated by Android; retained for compatibility with the current Activity-based project")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == picker && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            selectedUri = uri
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
                // Some document providers do not offer persistable URI grants.
            }
            selectedText.text = displayName(uri)
            progress.progress = 0
            sendPending = true
            connectionRequested = false
            transferStarted = false
            status.text = "در حال پیدا کردن گوشی مقصد..."
            if (hasWifiPermission()) discoverPeers() else requestWifiPermissionIfNeeded()
        }
    }

    private fun displayName(uri: Uri): String {
        var name = "received_file"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) name = cursor.getString(0) ?: name
        }
        return name
    }

    private fun setupWifiDirect() {
        wifiManager = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        channel = wifiManager?.initialize(this, mainLooper, null)
        p2pReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val enabled = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        runOnUiThread {
                            if (!enabled) status.text = "وای‌فای گوشی را روشن کن."
                        }
                    }
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> requestPeerList()
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> requestConnectionInfo()
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(p2pReceiver, filter)
        }
    }

    private fun requestPeerList() {
        val manager = wifiManager ?: return
        val activeChannel = channel ?: return
        try {
            manager.requestPeers(activeChannel) { peers ->
                val devices = peers.deviceList.toList()
                runOnUiThread {
                    peerText.text = if (devices.isEmpty()) "گوشی آماده دریافت پیدا نشد" else
                        devices.joinToString("\n") { it.deviceName.ifBlank { it.deviceAddress } }
                }

                if (!sendPending || connectionRequested || devices.isEmpty()) return@requestPeers

                val candidates = devices.filter { it.status != WifiP2pDevice.UNAVAILABLE }
                if (candidates.isEmpty()) return@requestPeers

                if (candidates.size == 1) {
                    connectionRequested = true
                    connectToPeer(candidates.first())
                } else {
                    val labels = candidates.map { it.deviceName.ifBlank { it.deviceAddress } }.toTypedArray()
                    runOnUiThread {
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("انتخاب گوشی مقصد")
                            .setItems(labels) { _, index ->
                                connectionRequested = true
                                connectToPeer(candidates[index])
                            }
                            .setNegativeButton("لغو") { _, _ ->
                                sendPending = false
                                connectionRequested = false
                            }
                            .show()
                    }
                }
            }
        } catch (e: SecurityException) {
            runOnUiThread { status.text = "مجوز Wi-Fi لازم است: ${e.message}" }
        }
    }

    private fun requestConnectionInfo() {
        val manager = wifiManager ?: return
        val activeChannel = channel ?: return
        try {
            manager.requestConnectionInfo(activeChannel) { info ->
                if (!info.groupFormed) {
                    runOnUiThread { status.text = if (receivePending) "در انتظار اتصال گوشی فرستنده..." else "اتصال برقرار نیست" }
                    return@requestConnectionInfo
                }

                val ownerIp = info.groupOwnerAddress?.hostAddress
                if (info.isGroupOwner) {
                    runOnUiThread {
                        status.text = "اتصال آماده است؛ منتظر فایل..."
                        peerText.text = "این گوشی میزبان اتصال است."
                    }
                } else if (ownerIp != null) {
                    runOnUiThread {
                        ipInput.setText(ownerIp)
                        status.text = "گوشی پیدا شد؛ در حال اتصال برای انتقال..."
                    }
                    if (sendPending && !transferStarted) {
                        transferStarted = true
                        sendSelectedFile(ownerIp)
                    }
                }
            }
        } catch (e: SecurityException) {
            runOnUiThread { status.text = "مجوز Wi-Fi لازم است: ${e.message}" }
        }
    }

    private fun beginReceiveMode() {
        receivePending = true
        sendPending = false
        startReceiver()
        if (!hasWifiPermission()) {
            requestWifiPermissionIfNeeded()
            return
        }
        val manager = wifiManager ?: return
        val activeChannel = channel ?: return
        status.text = "در حال آماده‌سازی دریافت..."
        try {
            manager.createGroup(activeChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    runOnUiThread { status.text = "آماده دریافت؛ گوشی فرستنده می‌تواند ارسال را بزند." }
                }
                override fun onFailure(reason: Int) {
                    // A group may already exist from a previous connection; check it before reporting failure.
                    manager.requestConnectionInfo(activeChannel) { info ->
                        runOnUiThread {
                            status.text = if (info.groupFormed && info.isGroupOwner)
                                "آماده دریافت؛ گوشی فرستنده را متصل کن."
                            else "ایجاد اتصال ناموفق بود ($reason). وای‌فای را خاموش و روشن کن."
                        }
                    }
                }
            })
        } catch (e: SecurityException) {
            status.text = "برای Wi-Fi Direct مجوز لازم است."
        }
    }

    private fun discoverPeers() {
        if (!hasWifiPermission()) {
            requestWifiPermissionIfNeeded()
            status.text = "برای پیدا کردن گوشی‌های نزدیک، مجوز را تأیید کن."
            return
        }
        val manager = wifiManager ?: return
        val activeChannel = channel ?: return
        try {
            manager.discoverPeers(activeChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    runOnUiThread { status.text = "در حال جست‌وجوی گوشی‌های نزدیک..." }
                    requestPeerList()
                }
                override fun onFailure(reason: Int) {
                    runOnUiThread { status.text = "جست‌وجوی Wi-Fi Direct ناموفق بود ($reason)." }
                }
            })
        } catch (e: SecurityException) {
            status.text = "مجوز Wi-Fi لازم است: ${e.message}"
        }
    }

    private fun connectToPeer(device: WifiP2pDevice) {
        val manager = wifiManager ?: return
        val activeChannel = channel ?: return
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            groupOwnerIntent = 0
        }
        try {
            manager.connect(activeChannel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    runOnUiThread { status.text = "در حال اتصال به ${device.deviceName}..." }
                }
                override fun onFailure(reason: Int) {
                    connectionRequested = false
                    runOnUiThread { status.text = "اتصال ناموفق بود ($reason). گوشی مقصد را روی دریافت بگذار." }
                }
            })
        } catch (e: SecurityException) {
            connectionRequested = false
            runOnUiThread { status.text = "مجوز Wi-Fi لازم است: ${e.message}" }
        }
    }

    private fun sendSelectedFile(hostOverride: String? = null) {
        val uri = selectedUri ?: return
        val host = hostOverride ?: ipInput.text.toString().trim()
        if (host.isBlank()) {
            transferStarted = false
            status.text = "گوشی مقصد پیدا نشد؛ گوشی مقابل را روی دریافت بگذار."
            return
        }

        executor.execute {
            var socket: Socket? = null
            try {
                val name = displayName(uri)
                val size = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                socket = Socket()
                socket.connect(java.net.InetSocketAddress(host, port), 15000)
                DataOutputStream(socket.getOutputStream()).use { output ->
                    output.writeUTF(name)
                    output.writeLong(size)
                    val input = contentResolver.openInputStream(uri) ?: throw IllegalStateException("فایل قابل خواندن نیست")
                    input.use {
                        val buffer = ByteArray(64 * 1024)
                        var sent = 0L
                        while (true) {
                            val count = it.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            sent += count
                            if (size > 0) {
                                val percent = ((sent * 100) / size).toInt().coerceIn(0, 100)
                                runOnUiThread { progress.progress = percent }
                            }
                        }
                    }
                    output.flush()
                }
                runOnUiThread {
                    status.text = "ارسال فایل کامل شد."
                    progress.progress = 100
                }
            } catch (e: Exception) {
                transferStarted = false
                runOnUiThread { status.text = "ارسال ناموفق بود: ${e.message}" }
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }
        }
    }

    private fun startReceiver() {
        if (serverSocket != null) return
        executor.execute {
            try {
                val listening = ServerSocket(port)
                serverSocket = listening
                runOnUiThread { status.text = "سرویس دریافت آماده است." }
                while (!listening.isClosed) {
                    val client = listening.accept()
                    executor.execute { receiveFile(client) }
                }
            } catch (e: Exception) {
                if (serverSocket?.isClosed != true) {
                    runOnUiThread { status.text = "سرویس دریافت متوقف شد: ${e.message}" }
                }
            }
        }
    }

    private fun receiveFile(socket: Socket) {
        try {
            socket.use { client ->
                val input = DataInputStream(client.getInputStream())
                val name = File(input.readUTF()).name.ifBlank { "received_file" }
                val size = input.readLong()
                val folder = getExternalFilesDir("Downloads") ?: filesDir
                if (!folder.exists()) folder.mkdirs()
                val outputFile = File(folder, uniqueFileName(folder, name))
                var received = 0L
                outputFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        received += count
                        if (size > 0) {
                            val percent = ((received * 100) / size).toInt().coerceIn(0, 100)
                            runOnUiThread { progress.progress = percent }
                        }
                    }
                }
                runOnUiThread {
                    status.text = "دریافت کامل شد: ${outputFile.name}"
                    toast("فایل در پوشه اختصاصی Zshare ذخیره شد.")
                }
            }
        } catch (e: Exception) {
            runOnUiThread { status.text = "دریافت ناموفق بود: ${e.message}" }
        }
    }

    private fun uniqueFileName(folder: File, original: String): String {
        if (!File(folder, original).exists()) return original
        val base = original.substringBeforeLast('.', original)
        val extension = original.substringAfterLast('.', "")
        var index = 1
        while (true) {
            val candidate = if (extension.isBlank()) "${base}_${index}" else "${base}_${index}.${extension}"
            if (!File(folder, candidate).exists()) return candidate
            index++
        }
    }

    private fun hasWifiPermission(): Boolean {
        return Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestWifiPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 23 && !hasWifiPermission()) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), permissionRequest)
        }
    }

    @Deprecated("Deprecated by Android")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permissionRequest) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                status.text = "مجوز تأیید شد."
                when {
                    receivePending -> beginReceiveMode()
                    sendPending -> discoverPeers()
                }
            } else {
                status.text = "برای جست‌وجوی دستگاه‌های نزدیک باید مجوز مکان را بدهی."
            }
        }
    }

    private fun startLocalHotspot() {
        if (Build.VERSION.SDK_INT < 26) {
            toast("هات‌اسپات محلی به اندروید ۸ یا جدیدتر نیاز دارد.")
            return
        }
        val manager = getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (hotspotReservation != null) {
            toast("هات‌اسپات از قبل روشن است.")
            return
        }
        try {
            manager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    hotspotReservation = reservation
                    val config = reservation.wifiConfiguration
                    runOnUiThread {
                        status.text = "هات‌اسپات: ${config?.SSID ?: "تنظیمات Wi-Fi"}"
                        peerText.text = "رمز: ${config?.preSharedKey ?: "در تنظیمات Wi-Fi ببین"}؛ برای این روش ممکن است IP گیرنده لازم باشد."
                    }
                }
                override fun onFailed(reason: Int) {
                    runOnUiThread { status.text = "هات‌اسپات روشن نشد: $reason" }
                }
            }, null)
        } catch (e: SecurityException) {
            status.text = "مجوز هات‌اسپات لازم است: ${e.message}"
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        try { p2pReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        try { hotspotReservation?.close() } catch (_: Exception) {}
        executor.shutdownNow()
        super.onDestroy()
    }
}
