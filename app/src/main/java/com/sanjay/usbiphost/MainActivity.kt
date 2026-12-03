package com.sanjay.usbiphost

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var usbManager: UsbManager
    private lateinit var statusText: TextView
    private var usbIpServer: UsbIpServer? = null

    private val ACTION_USB_PERMISSION = "com.sanjay.usbiphost.USB_PERMISSION"

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device: UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }

                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                        updateStatus("USB permission granted - Starting host...")
                        startServer(device)
                    } else {
                        updateStatus("USB permission denied")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    usbIpServer?.stop()
                    updateStatus("USB device detached - Session closed")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 48)
        }

        val title = TextView(this).apply {
            text = "USB/IP Session Host (Port 3240)"
            textSize = 20f
        }

        statusText = TextView(this).apply {
            text = "Status: Connect USB scanner via OTG and tap Start"
            setPadding(0, 32, 0, 32)
        }

        val startBtn = Button(this).apply {
            text = "Start Sharing"
            setOnClickListener { detectAndRequestUsb() }
        }

        val releaseBtn = Button(this).apply {
            text = "Release Session"
            setOnClickListener {
                usbIpServer?.releaseSession()
                updateStatus("Session released - Ready for next attach")
            }
        }

        val stopBtn = Button(this).apply {
            text = "Stop Host"
            setOnClickListener { usbIpServer?.stop() }
        }

        layout.addView(title)
        layout.addView(statusText)
        layout.addView(startBtn)
        layout.addView(releaseBtn)
        layout.addView(stopBtn)
        setContentView(layout)

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun detectAndRequestUsb() {
        val deviceList = usbManager.deviceList
        if (deviceList.isEmpty()) {
            updateStatus("No OTG USB device found")
            return
        }

        val device = deviceList.values.first()
        if (usbManager.hasPermission(device)) {
            startServer(device)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val permissionIntent = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
            updateStatus("Requesting USB permission...")
            usbManager.requestPermission(device, permissionIntent)
        }
    }

    private fun startServer(device: UsbDevice) {
        usbIpServer?.stop()
        usbIpServer = UsbIpServer(usbManager, device) { msg ->
            updateStatus(msg)
        }
        usbIpServer?.start(3240)
    }

    private fun updateStatus(message: String) {
        runOnUiThread {
            statusText.text = "Status: $message"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        usbIpServer?.stop()
        unregisterReceiver(usbReceiver)
    }
}
