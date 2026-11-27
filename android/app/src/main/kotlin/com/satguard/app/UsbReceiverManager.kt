// Place at: android/app/src/main/kotlin/com/satguard/app/UsbReceiverManager.kt
package com.satguard.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber

/**
 * Finds a USB serial GNSS receiver (ESP32 bridge, GNSS dongle), asks for permission, detects the
 * baud rate, reads it on a worker thread and reports normalized frames on the main thread.
 * Reconnects automatically after unplug/replug. Owned by GnssMonitorService.
 */
internal class UsbReceiverManager(
    private val context: Context,
    private val main: Handler,
    private val onInfo: (ReceiverInfo) -> Unit,
    private val onFrame: (SkyFrame) -> Unit,
) {
    companion object {
        private const val ACTION_PERMISSION = "com.satguard.app.USB_PERMISSION"
        // Most likely first. The last baud that worked for a device is tried before these.
        private val BAUDS = listOf(9600, 115200, 38400, 57600, 230400, 460800)
    }

    private val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val prefs = context.getSharedPreferences("usb_receiver", Context.MODE_PRIVATE)
    private val asked = HashSet<String>() // devices we already showed the permission dialog for
    private var session: Session? = null
    private var started = false

    fun start() {
        if (started) return
        started = true
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(ACTION_PERMISSION)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        scan()
    }

    fun stop() {
        if (!started) return
        started = false
        try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
        session?.alive = false
        session = null
    }

    /** Look for an already-attached device (first one wins for now). */
    fun scan() {
        if (!started || session != null) return
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(usb).firstOrNull() ?: return
        val device = driver.device
        if (!usb.hasPermission(device)) {
            if (asked.add(device.deviceName)) requestPermission(device)
            return
        }
        val conn = usb.openDevice(device) ?: return
        session = Session(driver, conn).also { it.start() }
    }

    private fun requestPermission(device: UsbDevice) {
        // Explicit intent + FLAG_MUTABLE: the system fills in the extras (required on Android 14+).
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(
            context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName), flags
        )
        usb.requestPermission(device, pi)
    }

    private val receiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(c: Context, i: Intent) {
            val device: UsbDevice? =
                if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                else i.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    device?.deviceName?.let { asked.remove(it) } // a re-plug may ask again
                    scan()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null && session?.device?.deviceName == device.deviceName) session?.alive = false
                }
                ACTION_PERMISSION ->
                    if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) scan()
            }
        }
    }

    private inner class Session(driver: UsbSerialDriver, private val conn: UsbDeviceConnection) : Thread("usb-gnss") {
        val device: UsbDevice = driver.device
        private val port: UsbSerialPort = driver.ports[0]
        private val label = "USB: " + (device.productName ?: "serial device")
        @Volatile var alive = true

        override fun run() {
            try {
                port.open(conn)
                // ESP32 devkits wire DTR/RTS to EN/IO0; leave both de-asserted so the board
                // is not held in reset or dropped into the bootloader. It may still reboot once.
                try { port.setDTR(false) } catch (_: Exception) {}
                try { port.setRTS(false) } catch (_: Exception) {}

                post(ReceiverInfo("searching", label))
                var baud: Int? = null
                while (alive && baud == null) baud = lockOnto()
                if (baud == null) return

                val nmea = NmeaDriver(FrameListener { frame -> main.post { if (alive) onFrame(frame) } })
                post(ReceiverInfo("connected", label, nmea.name, baud, nmea.capabilities))

                val buf = ByteArray(2048)
                while (alive) {
                    val n = port.read(buf, 200)
                    val now = SystemClock.elapsedRealtime()
                    if (n > 0) nmea.feed(buf, n, now) else nmea.idle(now)
                }
            } catch (_: Exception) {
                // unplugged or port error: fall through to cleanup
            } finally {
                alive = false
                try { port.close() } catch (_: Exception) {}
                main.post {
                    if (session === this@Session) session = null
                    if (started) {
                        onInfo(ReceiverInfo("disconnected", label))
                        main.postDelayed({ scan() }, 2000) // reconnect if still attached
                    }
                }
            }
        }

        private fun post(info: ReceiverInfo) { main.post { if (started) onInfo(info) } }

        /** Try each baud for ~1.5 s; the right one is where valid NMEA sentences appear. */
        private fun lockOnto(): Int? {
            val key = "baud_${device.vendorId}_${device.productId}"
            val order = (listOf(prefs.getInt(key, 0)) + BAUDS).filter { it > 0 }.distinct()
            val buf = ByteArray(1024)
            for (baud in order) {
                if (!alive) return null
                port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                val probe = NmeaDriver(FrameListener { })
                val until = SystemClock.elapsedRealtime() + 1500
                while (alive && SystemClock.elapsedRealtime() < until) {
                    val n = port.read(buf, 250)
                    if (n > 0) probe.feed(buf, n, SystemClock.elapsedRealtime())
                    if (probe.validSentences >= 2) {
                        prefs.edit().putInt(key, baud).apply()
                        return baud
                    }
                }
            }
            return null
        }
    }
}
