package com.example.kindleremote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Owns the Bluetooth HID registration for the whole process lifetime (never unregisters
 * while running). The Kindle connects to us; the phone never initiates or touches bonds.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class HidService : Service() {

    companion object {
        @Volatile var instance: HidService? = null
        @Volatile var last = "Starting..."
        var onStatus: ((String) -> Unit)? = null
        private const val KEEPALIVE_MS = 20_000L
        private const val BOUNCE_GAP_MS = 60_000L
    }

    // Standard 8-byte boot keyboard report, no report ID
    private val descriptor = intArrayOf(
        0x05, 0x01, 0x09, 0x06, 0xA1, 0x01,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
        0xC0
    ).map { it.toByte() }.toByteArray()

    private val main = Handler(Looper.getMainLooper())
    private lateinit var adapter: BluetoothAdapter
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var stopping = false
    private var bouncing = false
    private var lastBounce = -BOUNCE_GAP_MS

    private fun ui(msg: String) { last = msg; main.post { onStatus?.invoke(msg) } }

    override fun onBind(i: Intent?): IBinder? = null
    override fun onStartCommand(i: Intent?, flags: Int, id: Int) = START_STICKY

    override fun onCreate() {
        super.onCreate()
        instance = this
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("hid", "Page remote", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, Notification.Builder(this, "hid")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Page remote running").build())
        adapter = getSystemService(BluetoothManager::class.java).adapter
        registerReceiver(stateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        if (adapter.isEnabled) setup() else ui("Bluetooth is off")
        main.postDelayed(keepalive, KEEPALIVE_MS)
    }

    private fun setup() {
        adapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                val h = proxy as BluetoothHidDevice
                hid = h
                val sdp = BluetoothHidDeviceAppSdpSettings(
                    "Page Remote", "Page turner", "DIY",
                    BluetoothHidDevice.SUBCLASS1_KEYBOARD, descriptor)
                val ok = h.registerApp(sdp, null, null, Executors.newSingleThreadExecutor(), callback)
                ui("registerApp: $ok")
                if (!ok) bounce("registerApp refused")
            }
            override fun onServiceDisconnected(profile: Int) { hid = null }
        }, BluetoothProfile.HID_DEVICE)
    }

    /** Same fix as `adb shell svc bluetooth disable/enable`, rate-limited. */
    private fun bounce(why: String) {
        if (adapter.state != BluetoothAdapter.STATE_ON) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastBounce < BOUNCE_GAP_MS) return ui("$why (not restarting BT again so soon)")
        lastBounce = now; bouncing = true
        ui("$why: restarting Bluetooth")
        adapter.disable()
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_TURNING_OFF -> { hid = null; host = null }
                BluetoothAdapter.STATE_OFF -> {
                    hid = null; host = null; ui("Bluetooth is off")
                    if (bouncing) { bouncing = false; adapter.enable() }
                }
                BluetoothAdapter.STATE_ON -> setup()
            }
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            ui("HID registered: $registered")
            if (!registered && !stopping && hid != null) main.post { bounce("registration lost") }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) host = device
            else if (state == BluetoothProfile.STATE_DISCONNECTED && device == host) host = null
            val s = when (state) {
                BluetoothProfile.STATE_CONNECTED -> "connected"
                BluetoothProfile.STATE_CONNECTING -> "connecting"
                BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"
                else -> "disconnected"
            }
            ui("${device.name ?: device.address}: $s")
        }
    }

    /** An all-zero report is a no-op for the Kindle; a failed send means the link is dead. */
    private val keepalive = object : Runnable {
        override fun run() {
            val h = hid; val d = host
            if (h != null && d != null && !h.sendReport(d, 0, ByteArray(8))) {
                ui("keepalive failed, dropping link"); h.disconnect(d)
            }
            main.postDelayed(this, KEEPALIVE_MS)
        }
    }

    /** Returns false when there is no connected host. */
    fun press(key: Int): Boolean {
        val h = hid ?: return false
        val d = host ?: return false
        h.sendReport(d, 0, byteArrayOf(0, 0, key.toByte(), 0, 0, 0, 0, 0))
        h.sendReport(d, 0, ByteArray(8))  // release
        return true
    }

    override fun onDestroy() {
        stopping = true; instance = null
        main.removeCallbacksAndMessages(null)
        unregisterReceiver(stateReceiver)
        hid?.let { h ->
            h.connectedDevices.forEach { h.disconnect(it) }
            h.unregisterApp()
            adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, h)
        }
        super.onDestroy()
    }
}

class MainActivity : Activity() {

    // HID keyboard usage IDs. Alternative: 0x4F = Right Arrow, 0x50 = Left Arrow
    private val NEXT = 0x4F  // Page Down
    private val PREV = 0x50  // Page Up

    // Edit these once you see your keys' names on screen
    private val nextKeys =
        setOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN)
    private val prevKeys =
        setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_VOLUME_UP)

    // Android keycode -> HID usage ID (letters: a=0x04 ... z=0x1D)
    private val keyMap = mapOf(
        KeyEvent.KEYCODE_J to 0x0D,
        KeyEvent.KEYCODE_D to 0x07,
        KeyEvent.KEYCODE_T to 0x17,
        KeyEvent.KEYCODE_B to 0x05,
    )

    private lateinit var status: TextView
    private lateinit var lastKey: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
//        window.attributes = window.attributes.also { it.screenBrightness = 0.01f }

        status = TextView(this).apply { text = "Starting..."; setTextColor(Color.GRAY) }
        lastKey = TextView(this).apply { text = "Last key: -"; setTextColor(Color.GRAY) }
        fun btn(label: String, key: Int) = Button(this).apply {
            text = label; setOnClickListener { send(key) }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(24, 24, 24, 24)
            addView(status); addView(lastKey)
            addView(btn("Next", NEXT)); addView(btn("Prev", PREV))
        })

        val perms =
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        if (perms.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) start()
        else requestPermissions(perms, 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) start()
        else status.text = "Bluetooth permissions denied"
    }

    private fun start() {
        startForegroundService(Intent(this, HidService::class.java))
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    override fun onResume() {
        super.onResume()
        HidService.onStatus = { status.text = it }
        status.text = HidService.last
    }

    override fun onPause() { HidService.onStatus = null; super.onPause() }

    private fun send(k: Int) {
        if (HidService.instance?.press(k) != true) lastKey.append(" - not connected")
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        lastKey.text = "Last key: ${KeyEvent.keyCodeToString(keyCode)} (scan ${event.scanCode})"
        val k = keyMap[keyCode] ?: if (keyCode in nextKeys) NEXT else if (keyCode in prevKeys) PREV else null
        if (k == null) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0) send(k)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        keyCode in keyMap || keyCode in nextKeys || keyCode in prevKeys || super.onKeyUp(keyCode, event)
}