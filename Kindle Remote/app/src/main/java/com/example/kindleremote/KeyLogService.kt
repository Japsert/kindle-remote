package com.example.kindleremote

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.util.TypedValue
import android.view.*
import android.view.KeyEvent.*
import android.widget.*
import java.time.LocalTime
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * Owns the Bluetooth HID registration for the whole process lifetime (never unregisters
 * while running). The Kindle connects to us; the phone never initiates or touches bonds.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class HidService : Service() {

    companion object {
        @Volatile var instance: HidService? = null
        @Volatile var status = "Starting..."   // main screen
        var onChange: (() -> Unit)? = null
        val history = ArrayDeque<String>()     // debug menu, newest first; main thread only
        private val main = Handler(Looper.getMainLooper())
        private const val KEEPALIVE_MS = 20_000L
        private const val BOUNCE_GAP_MS = 60_000L

        fun log(msg: String, newStatus: String? = null) {
            if (newStatus != null) status = newStatus
            main.post {
                history.addFirst("${LocalTime.now().toString().take(8)}  $msg")
                if (history.size > 30) history.removeLast()
                onChange?.invoke()
            }
        }
    }

    // Standard 8-byte boot keyboard report, no report ID
    private val descriptor = intArrayOf(
        0x05, 0x01, 0x09, 0x06, 0xA1, 0x01,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
        0xC0
    ).map { it.toByte() }.toByteArray()

    private lateinit var adapter: BluetoothAdapter
    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private var isRegistered = false
    private var stopping = false
    private var bouncing = false
    private var lastBounce = -BOUNCE_GAP_MS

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
        if (adapter.isEnabled) setup() else log("Bluetooth is off", "Bluetooth off")
        main.postDelayed(keepalive, KEEPALIVE_MS)
    }

    fun info() = "Bluetooth: ${if (adapter.isEnabled) "on" else "off"}\n" +
            "HID registered: ${if (isRegistered) "yes" else "no"}\n" +
            "Host: ${host?.name ?: "none"}"

    private fun setup() {
        adapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                val h = proxy as BluetoothHidDevice
                hid = h
                val sdp = BluetoothHidDeviceAppSdpSettings(
                    "Page Remote", "Page turner", "DIY",
                    BluetoothHidDevice.SUBCLASS1_KEYBOARD, descriptor)
                val ok = h.registerApp(sdp, null, null, Executors.newSingleThreadExecutor(), callback)
                log("registerApp: $ok")
                if (!ok) bounce("registerApp refused")
            }
            override fun onServiceDisconnected(profile: Int) { hid = null }
        }, BluetoothProfile.HID_DEVICE)
    }

    /** Same fix as `adb shell svc bluetooth disable/enable`, rate-limited. */
    private fun bounce(why: String) {
        if (adapter.state != BluetoothAdapter.STATE_ON) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastBounce < BOUNCE_GAP_MS)
            return log("$why, not restarting again so soon", "Stuck, toggle Bluetooth")
        lastBounce = now; bouncing = true
        log("$why, restarting Bluetooth", "Restarting...")
        adapter.disable()
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_TURNING_OFF -> { hid = null; host = null; isRegistered = false }
                BluetoothAdapter.STATE_OFF -> {
                    hid = null; host = null; isRegistered = false
                    if (bouncing) { bouncing = false; adapter.enable() }
                    else log("Bluetooth is off", "Bluetooth off")
                }
                BluetoothAdapter.STATE_ON -> { log("Bluetooth is on", "Starting..."); setup() }
            }
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            isRegistered = registered
            log("HID registered: $registered", if (registered && host == null) "Disconnected" else null)
            if (!registered && !stopping && hid != null) main.post { bounce("Registration lost") }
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
            log("${device.name ?: device.address}: $s", when {
                host != null -> "Connected!"
                state == BluetoothProfile.STATE_CONNECTING -> "Connecting..."
                else -> "Disconnected"
            })
        }
    }

    /** An all-zero report is a no-op for the Kindle; a failed send means the link is dead. */
    private val keepalive = object : Runnable {
        override fun run() {
            val h = hid; val d = host
            if (h != null && d != null && !h.sendReport(d, 0, ByteArray(8))) {
                log("Keepalive failed, dropping link"); h.disconnect(d)
            }
            main.postDelayed(this, KEEPALIVE_MS)
        }
    }

    /** Returns false when the key could not be sent. */
    fun press(key: Int): Boolean {
        val h = hid ?: return false
        val d = host ?: return false
        val sent = h.sendReport(d, 0, byteArrayOf(0, 0, key.toByte(), 0, 0, 0, 0, 0))
        return h.sendReport(d, 0, ByteArray(8)) && sent  // always release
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

/** Picture of the keypad: top row dim (system), free keys grey, used keys bright. */
private class KeypadView(context: Context) : View(context) {

    // "label icon" per key, row by row. Edit this when you remap keys on the Kindle.
    private val keys = listOf(
        "✆", "—", "●", "—", "✕",
        "QW !", "ER", "TY ☼+", "UI", "OP",
        "AS ?", "DF ←", "GH", "JK →", "L",
        "ZX", "CV ☾", "BN ☼−", "M bar", "⌫",
        "▲▼", "sym", "space", "aA", "↵",
    )
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private fun gray(v: Int) = Color.rgb(v, v, v)

    override fun onDraw(c: Canvas) {
        val side = min(width, height).toFloat()
        val cell = side / 5
        val left = (width - side) / 2
        val top = height - side  // at the bottom, next to the real keys
        c.clipPath(Path().apply {
            addRoundRect(left, top, left + side, top + side, cell * .6f, cell * .6f, Path.Direction.CW)
        })
        keys.forEachIndexed { i, key ->
            val parts = key.split(" ")
            val icon = parts.getOrNull(1)
            val menu = icon == "?" || icon == "!"
            val x = left + i % 5 * cell
            val y = top + i / 5 * cell
            val cx = x + cell / 2
            p.color = gray(if (i < 5) 14 else if (icon == null) 30 else if (menu) 85 else 235)
            c.drawRect(x + 2, y + 2, x + cell - 2, y + cell - 2, p)
            p.color = gray(if (i < 5) 70 else if (icon == null) 120 else if (menu) 255 else 0)
            if (icon == null) {
                p.textSize = cell * .26f
                c.drawText(parts[0], cx, y + cell * .6f, p)
                return@forEachIndexed
            }
            p.textSize = cell * .2f
            c.drawText(parts[0], cx, y + cell * .85f, p)
            if (icon == "bar") {  // a page with its status bar
                p.style = Paint.Style.STROKE; p.strokeWidth = 3f
                c.drawRect(cx - cell * .17f, y + cell * .16f, cx + cell * .17f, y + cell * .62f, p)
                p.style = Paint.Style.FILL
                c.drawRect(cx - cell * .17f, y + cell * .50f, cx + cell * .17f, y + cell * .62f, p)
            } else {
                p.textSize = cell * .4f
                c.drawText(icon, cx, y + cell * .54f, p)
            }
        }
    }
}

class MainActivity : Activity() {

    // HID keyboard usage IDs: Right Arrow (Kindle 106) and Left Arrow (Kindle 105)
    private val NEXT = 0x4F
    private val PREV = 0x50

    private lateinit var status: TextView
    private lateinit var help: View
    private lateinit var debug: ScrollView
    private lateinit var debugText: TextView
    private var lastKey = "-"

    /** Android keycode -> HID usage ID. Top row (system) keys are left out on purpose. */
    private fun usage(k: Int): Int? = when (k) {
        in KEYCODE_A..KEYCODE_Z -> 0x04 + k - KEYCODE_A
        in KEYCODE_1..KEYCODE_9 -> 0x1E + k - KEYCODE_1
        KEYCODE_0 -> 0x27
        KEYCODE_DPAD_RIGHT -> NEXT
        KEYCODE_DPAD_LEFT -> PREV
        // Up/down key: free like SYM, sends its own codes so it can be remapped
        KEYCODE_DPAD_UP, KEYCODE_VOLUME_UP -> 0x3F       // F6 = 64
        KEYCODE_DPAD_DOWN, KEYCODE_VOLUME_DOWN -> 0x40   // F7 = 65
        KEYCODE_ENTER -> 0x28                             // Kindle 28
        KEYCODE_DEL -> 0x2A                               // 14
        KEYCODE_SPACE -> 0x2C                             // 57
        KEYCODE_SYM -> 0x3A                               // F1 = 59
        KEYCODE_SHIFT_LEFT, KEYCODE_SHIFT_RIGHT -> 0x3B   // F2 = 60
        KEYCODE_STAR -> 0x3C                              // F3 = 61
        KEYCODE_POUND -> 0x3D                             // F4 = 62
        KEYCODE_ALT_LEFT, KEYCODE_ALT_RIGHT -> 0x3E       // F5 = 63
        else -> null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(android.R.style.Theme_Material_NoActionBar_Fullscreen)
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.also { it.screenBrightness = 0.01f }

        fun text(px: Float) = TextView(this).apply {
            setTextColor(Color.LTGRAY); setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
        }
        status = text(52f).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        }
        help = KeypadView(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE }
        debugText = text(20f).apply { setPadding(20, 20, 20, 20) }
        debug = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK); visibility = View.GONE; addView(debugText)
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(status); addView(help); addView(debug)
        })

        val perms =
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        if (perms.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) start()
        else requestPermissions(perms, 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) start()
        else HidService.log("Bluetooth permissions denied", "Allow Bluetooth access")
    }

    private fun start() {
        startForegroundService(Intent(this, HidService::class.java))
        if (!unrestricted())
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
    }

    private fun unrestricted() =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    override fun onResume() {
        super.onResume()
        HidService.onChange = ::refresh
        refresh()
    }

    override fun onPause() { HidService.onChange = null; super.onPause() }

    private fun refresh() {
        status.text = HidService.status
        if (debug.visibility != View.VISIBLE) return
        debugText.text = """
            |Status: ${HidService.status}
            |${HidService.instance?.info() ?: "Service not running"}
            |Battery unrestricted: ${if (unrestricted()) "yes" else "no"}
            |Last key: $lastKey
            |
            |Not connecting? Reconnect in BTManager on the Kindle.
            |Connected, no page turns? Check the Kindle's button mapper.
            |Stuck? Turn Bluetooth off and on here.
            |
            |${HidService.history.joinToString("\n")}
        """.trimMargin()
    }

    private fun toggle(v: View) {
        val open = v.visibility != View.VISIBLE
        help.visibility = View.GONE
        debug.visibility = View.GONE
        if (open) v.visibility = View.VISIBLE
    }

    // dispatchKeyEvent sees keys before any view can consume them
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val key = usage(code)
        if (event.action == ACTION_DOWN && event.repeatCount == 0) {
            val name = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
            lastKey = "$name (scan ${event.scanCode})"
            when {
                code == KEYCODE_A -> toggle(help)
                code == KEYCODE_Q -> toggle(debug)
                key == null -> HidService.log("No mapping for $name")
                HidService.instance?.press(key) != true -> HidService.log("$name not sent")
            }
            refresh()
        }
        return key != null || super.dispatchKeyEvent(event)
    }
}