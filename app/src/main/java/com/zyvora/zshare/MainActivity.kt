package com.zyvora.zshare

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WifiManager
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
    private val executor = Executors.newCachedThreadPool()
    private var selectedUri: Uri? = null
    private var serverSocket: ServerSocket? = null
    private var wifiManager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null
    private lateinit var status: TextView
    private lateinit var selectedText: TextView
    private lateinit var ipInput: EditText
    private lateinit var progress: ProgressBar
    private lateinit var peerText: TextView

    private val picker = 501

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        status = findViewById(R.id.statusText)
        selectedText = findViewById(R.id.selectedFileText)
        ipInput = findViewById(R.id.ipInput)
        progress = findViewById(R.id.progressBar)
        peerText = findViewById(R.id.peerText)

        findViewById<Button>(R.id.selectButton).setOnClickListener {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, picker)
        }
        findViewById<Button>(R.id.sendButton).setOnClickListener { openFilePicker() }
        findViewById<Button>(R.id.receiveButton).setOnClickListener { beginReceiveMode() }
        findViewById<Button>(R.id.wifiDirectButton).setOnClickListener { discoverPeers() }
        findViewById<Button>(R.id.hotspotButton).setOnClickListener { startLocalHotspot() }

        setupWifiDirect()
        startReceiver()
        requestWifiPermissionIfNeeded()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == picker && resultCode == RESULT_OK) {
            selectedUri = data?.data
            selectedUri?.let {
                try { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                selectedText.text = displayName(it)
                status.text = "در حال جست‌وجوی دستگاه مقصد..."
                discoverPeers()
            }
        }
    }

    private fun displayName(uri: Uri): String {
        var name = "selected_file"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) name = it.getString(0) ?: name
        }
        return name
    }

    private fun sendSelectedFile() {
        val uri = selectedUri ?: run {
            toast("First select a file")
            return
        }
        val host = ipInput.text.toString().trim()
        if (host.isBlank()) {
            toast("Enter receiver IP address")
            return
        }
        executor.execute {
            try {
                val name = displayName(uri)
                val size = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                val socket = Socket(host, port)
                DataOutputStream(socket.getOutputStream()).use { out ->
                    out.writeUTF(name)
                    out.writeLong(size)
                    contentResolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var sent = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            out.write(buffer, 0, count)
                            sent += count
                            if (size > 0) {
                                val percent = ((sent * 100) / size).toInt().coerceIn(0, 100)
                                runOnUiThread { progress.progress = percent }
                            }
                        }
                        out.flush()
                    } ?: throw IllegalStateException("Cannot read selected file")
                }
                socket.close()
                runOnUiThread { status.text = "Transfer completed"; progress.progress = 100 }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Send failed: ${e.message}" }
            }
        }
    }

    private fun startReceiver() {
        if (serverSocket != null) {
            status.text = "Receiver is already running on port $port"
            return
        }
        executor.execute {
            try {
                val socketServer = ServerSocket(port)
                serverSocket = socketServer
                runOnUiThread { status.text = "Waiting for incoming file on port $port" }
                while (!socketServer.isClosed) {
                    val client = socketServer.accept()
                    executor.execute { receiveFile(client) }
                }
            } catch (e: Exception) {
                runOnUiThread { status.text = "Receiver stopped: ${e.message}" }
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
                val outputFile = File(folder, name)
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
                    status.text = "Received: ${outputFile.name}"
                    toast("Saved to app Downloads")
                }
            }
        } catch (e: Exception) {
            runOnUiThread { status.text = "Receive failed: ${e.message}" }
        }
    }

    private fun setupWifiDirect() {
        wifiManager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        channel = wifiManager?.initialize(this, mainLooper, null)
        p2pReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        val activeChannel = channel ?: return
                        wifiManager?.requestPeers(activeChannel) { peers ->
                            val devices = peers.deviceList.toList()
                            peerText.text = if (devices.isEmpty()) "No Wi-Fi Direct peers found" else
                                devices.joinToString("\n") { it.deviceName + " — " + it.status }
                            if (devices.isNotEmpty()) {
                                val labels = devices.map { it.deviceName + " (" + it.status + ")" }.toTypedArray()
                                runOnUiThread {
                                    AlertDialog.Builder(this@MainActivity)
                                        .setTitle("Select device to connect")
                                        .setItems(labels) { _, index -> connectToPeer(devices[index]) }
                                        .setNegativeButton("Cancel", null)
                                        .show()
                                }
                            }
                        }
                    }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        val activeChannel = channel ?: return
                        wifiManager?.requestConnectionInfo(activeChannel) { info ->
                            if (info.groupFormed) {
                                val ownerIp = info.groupOwnerAddress?.hostAddress
                                runOnUiThread {
                                    if (info.isGroupOwner) status.text = "Connected — this device is group owner; receiver is ready"
                                    else {
                                        if (ownerIp != null) ipInput.setText(ownerIp)
                                        status.text = "Connected to group owner: " + (ownerIp ?: "IP unavailable")
                                    }
                                }
                            } else runOnUiThread { status.text = "Wi-Fi Direct disconnected" }
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") registerReceiver(p2pReceiver, filter)
    }

    private fun openFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, picker)
    }

    private fun beginReceiveMode() {
        startReceiver()
        if (!hasWifiPermission()) { requestWifiPermissionIfNeeded(); return }
        val activeChannel = channel ?: return
        try {
            wifiManager?.createGroup(activeChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { runOnUiThread { status.text = "گوشی آماده دریافت است؛ گوشی دیگر را روی ارسال بگذار." } }
                override fun onFailure(reason: Int) { runOnUiThread { status.text = "آماده‌سازی اتصال ناموفق بود: " + reason } }
            })
        } catch (e: SecurityException) { status.text = "مجوز Wi-Fi Direct لازم است." }
    }

    private fun hasWifiPermission(): Boolean = Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun requestWifiPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 23 && !hasWifiPermission()) requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 701)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 701) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) status.text = "مجوز تأیید شد؛ ارسال یا دریافت را انتخاب کن."
            else status.text = "برای پیدا کردن دستگاه‌های نزدیک باید مجوز مکان را بدهی."
        }
    }
    private fun discoverPeers() {
        if (!hasWifiPermission()) { requestWifiPermissionIfNeeded(); status.text = "مجوز دستگاه‌های نزدیک لازم است."; return }
        try {
            val activeChannel = channel ?: run {
                status.text = "Wi-Fi Direct is unavailable"
                return
            }
            wifiManager?.discoverPeers(activeChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { status.text = "Searching for Wi-Fi Direct devices..." }
                override fun onFailure(reason: Int) { status.text = "Wi-Fi Direct discovery failed: $reason" }
            })
        } catch (e: SecurityException) {
            status.text = "Wi-Fi permission required: ${e.message}"
        }
    }

    private fun connectToPeer(device: WifiP2pDevice) {
        val activeChannel = channel ?: return
        val config = WifiP2pConfig().apply { deviceAddress = device.deviceAddress }
        try {
            wifiManager?.connect(activeChannel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { runOnUiThread { status.text = "Connecting to " + device.deviceName + "..." } }
                override fun onFailure(reason: Int) { runOnUiThread { status.text = "Connection failed: " + reason } }
            })
        } catch (e: SecurityException) { status.text = "Wi-Fi permission required: " + e.message }
    }
    private fun startLocalHotspot() {
        if (Build.VERSION.SDK_INT < 26) {
            toast("Local hotspot requires Android 8 or newer")
            return
        }
        val manager = getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (hotspotReservation != null) { toast("Hotspot already running"); return }
        try {
            manager.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    hotspotReservation = reservation
                    val config = reservation.wifiConfiguration
                    runOnUiThread {
                        status.text = "Hotspot SSID: " + (config?.SSID ?: "check Wi-Fi settings") + " | Password: " + (config?.preSharedKey ?: "check Wi-Fi settings") + " | Connect other device and enter its receiver IP."
                    }
                }
                override fun onFailed(reason: Int) {
                    runOnUiThread { status.text = "Hotspot could not start: $reason" }
                }
            }, null)
        } catch (e: SecurityException) {
            status.text = "Hotspot permission required: ${e.message}"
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
