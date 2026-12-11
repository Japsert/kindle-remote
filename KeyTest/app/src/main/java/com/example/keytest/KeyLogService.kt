package com.example.keytest

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors

@SuppressLint("MissingPermission")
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

    // Standard 8-byte boot keyboard report, no report ID
    private val descriptor = intArrayOf(
        0x05, 0x01, 0x09, 0x06, 0xA1, 0x01,
        0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
        0x95, 0x01, 0x75, 0x08, 0x81, 0x01,
        0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x25, 0x65, 0x05, 0x07, 0x19, 0x00, 0x29, 0x65, 0x81, 0x00,
        0xC0
    ).map { it.toByte() }.toByteArray()

    private var hid: BluetoothHidDevice? = null
    private var host: BluetoothDevice? = null
    private lateinit var adapter: BluetoothAdapter
    private lateinit var status: TextView
    private lateinit var lastKey: TextView

    private val KINDLE_MAC = "10:09:F9:E3:0F:4E"

    private fun pairKindle() {
        val d = adapter.getRemoteDevice(KINDLE_MAC)
        if (d.bondState == BluetoothDevice.BOND_BONDED) {
            hid?.connect(d); ui("bonded, connecting")
        } else ui("createBond: ${d.createBond()}")
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            val s = i.getIntExtra(
                BluetoothDevice.EXTRA_BOND_STATE,
                -1
            )  // 10 none, 11 bonding, 12 bonded
            ui("bond ${d.address}: $s")
            if (s == BluetoothDevice.BOND_BONDED && d.address == KINDLE_MAC) hid?.connect(d)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
//        window.attributes = window.attributes.also { it.screenBrightness = 0.01f }

        status = TextView(this).apply { text = "Starting..."; setTextColor(Color.GRAY) }
        lastKey = TextView(this).apply { text = "Last key: -"; setTextColor(Color.GRAY) }
        fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label; setOnClickListener { onClick() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(24, 24, 24, 24)
            addView(status); addView(lastKey)
            addView(btn("Make discoverable") {
                startActivity(
                    Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                        .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 120)
                )
            })
            addView(btn("Connect...") { pickDevice() })
            addView(btn("Pair Kindle") { pairKindle() })
            addView(btn("Next") { press(NEXT) })
            addView(btn("Prev") { press(PREV) })
        })

        registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))

        val perms =
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
        if (perms.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) setupBluetooth()
        else requestPermissions(perms, 1)
    }

    override fun onRequestPermissionsResult(
        code: Int,
        perms: Array<out String>,
        results: IntArray
    ) {
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) setupBluetooth()
        else ui("Bluetooth permissions denied")
    }

    private fun ui(msg: String) = runOnUiThread { status.text = msg }

    private fun setupBluetooth() {
        adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        adapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                val h = proxy as BluetoothHidDevice
                hid = h
                val sdp = BluetoothHidDeviceAppSdpSettings(
                    "Page Remote", "Page turner", "DIY",
                    BluetoothHidDevice.SUBCLASS1_KEYBOARD, descriptor)
                h.unregisterApp()
                val ok = h.registerApp(sdp, null, null, Executors.newSingleThreadExecutor(), callback)
                ui("registerApp called: $ok")
            }
            override fun onServiceDisconnected(profile: Int) { hid = null }
        }, BluetoothProfile.HID_DEVICE)
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            ui("HID registered: $registered")
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) host = device
            else if (device == host) host = null
            val s = when (state) {
                BluetoothProfile.STATE_CONNECTED -> "connected"
                BluetoothProfile.STATE_CONNECTING -> "connecting"
                else -> "disconnected"
            }
            ui("${device.name ?: device.address}: $s")
        }
    }

    private fun pickDevice() {
        val devs = adapter.bondedDevices.toList()
        AlertDialog.Builder(this)
            .setItems(devs.map { it.name ?: it.address }
                .toTypedArray()) { _, i -> hid?.connect(devs[i]) }
            .show()
    }

    private fun press(key: Int) {
        val h = hid ?: return
        val d = host ?: return
        h.sendReport(d, 0, byteArrayOf(0, 0, key.toByte(), 0, 0, 0, 0, 0))
        h.sendReport(d, 0, ByteArray(8))  // release
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        lastKey.text = "Last key: ${KeyEvent.keyCodeToString(keyCode)} (scan ${event.scanCode})"
        keyMap[keyCode]?.let {
            if (event.repeatCount == 0) press(it)
            return true
        }
        if (event.repeatCount == 0) {
            if (keyCode in nextKeys) press(NEXT) else if (keyCode in prevKeys) press(PREV)
        }
        return keyCode in nextKeys || keyCode in prevKeys || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        keyCode in keyMap || keyCode in nextKeys || keyCode in prevKeys || super.onKeyUp(keyCode, event)

    override fun onDestroy() {
        unregisterReceiver(bondReceiver)
        hid?.unregisterApp()
        hid?.let { h ->
            h.connectedDevices.forEach { h.disconnect(it) }
            h.unregisterApp()
        }
        hid?.let { adapter.closeProfileProxy(BluetoothProfile.HID_DEVICE, it) }
        super.onDestroy()
    }
}