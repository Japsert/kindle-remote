package com.example.keytest

import android.accessibilityservice.AccessibilityService
import android.os.PowerManager
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class KeyLogService : AccessibilityService() {

    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val action = if (event.action == KeyEvent.ACTION_DOWN) "DOWN" else "UP"
        val line = "${fmt.format(Date())} $action " +
                "${KeyEvent.keyCodeToString(event.keyCode)} " +
                "scan=${event.scanCode} screenOn=${pm.isInteractive}"
        Log.d("KEYTEST", line)
        File(filesDir, "keylog.txt").appendText(line + "\n")
        return false // don't consume the key, just observe
    }
}