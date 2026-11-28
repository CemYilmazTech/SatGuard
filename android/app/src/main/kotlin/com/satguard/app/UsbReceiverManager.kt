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
    private val onLog: (Long, String) -> Unit,
    private val onInfo: (ReceiverInfo) -> Unit,
    private val onSummary: (Map<String, Any>) -> Unit,
    private val onFrame: (SkyFrame) -> Unit,
) {
    companion object {
        private const val ACTION_PERMISSION = "com.satguard.app.USB_PERMISSION"
        // Most likely first. The last baud that worked for a device is tried before these.
        private val BAUDS = listOf(115200, 9600, 38400, 57600, 230400, 460800)
    }

    private val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val prefs = context.getSharedPreferences("usb_receiver", Context.MODE_PRIVATE)
    private val asked = HashSet<String>() // devices we already showed the permission dialog for
    private var session: Session? = null
    private var started = false

    private val rescan = Runnable { scan() }

    private fun log(message: String) {
        val at = System.currentTimeMillis()
        android.util.Log.i("SatGuardUSB", message)
        main.post { onLog(at, message) }
    }

    private inline fun <T> trace(name: String, operation: () -> T): T {
        log("Begin $name")
        val start = SystemClock.elapsedRealtime()
        try {
            val result = operation()
            log("Done $name (${SystemClock.elapsedRealtime() - start} ms)")
            return result
        } catch (e: Exception) {
            log("$name failed: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    private var lastInventory: String? = null

    fun start() {
        if (started) return
        started = true
        log("USB console ready. Starting device discovery.")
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
        log("Monitoring stopped")
        started = false
        main.removeCallbacks(rescan)
        try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
        session?.alive = false
        session = null
    }

    /** Look for an already-attached device (first one wins for now). */
    fun scan() {
        if (!started || session != null) return
        main.removeCallbacks(rescan)
        try {
            scanDevices()
        } catch (e: Exception) {
            log("USB discovery failed: ${e.javaClass.simpleName}: ${e.message}")
            onInfo(ReceiverInfo("portUnavailable", "USB"))
            main.postDelayed(rescan, 2000)
        }
    }

    private fun scanDevices() {
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(usb).firstOrNull()
        val inventory = usb.deviceList.values.joinToString { "%04X:%04X".format(it.vendorId, it.productId) }
        val description = "Devices: ${inventory.ifEmpty { "none" }}. Driver: ${driver?.javaClass?.simpleName ?: "none"}"
        if (description != lastInventory) {
            log(description)
            lastInventory = description
        }
        if (driver == null) {
            main.postDelayed(rescan, 2000)
            return
        }
        val device = driver.device
        if (!usb.hasPermission(device)) {
            if (asked.add(device.deviceName)) {
                log("Requesting permission for ${device.deviceName}")
                requestPermission(device)
            }
            return
        }
        val conn = trace("openDevice ${device.deviceName} (permission granted)") { usb.openDevice(device) }
        if (conn == null) {
            log("openDevice returned null")
            main.postDelayed(rescan, 2000)
            onInfo(ReceiverInfo("portUnavailable", "USB"))
            return
        }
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
            log("Broadcast ${i.action} · ${device?.deviceName}")
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    device?.deviceName?.let { asked.remove(it) } // a re-plug may ask again
                    scan()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    device?.deviceName?.let { asked.remove(it) }
                    if (session == null) {
                        onInfo(ReceiverInfo("disconnected", "USB"))
                        scan()
                    }
                    if (device != null && session?.device?.deviceName == device.deviceName) session?.alive = false
                }
                ACTION_PERMISSION ->
                    if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) scan()
                    else {
                        log("USB permission denied")
                        onInfo(ReceiverInfo("permissionDenied", "USB"))
                    }
            }
        }
    }

    private inner class Session(driver: UsbSerialDriver, private val conn: UsbDeviceConnection) : Thread("usb-gnss") {
        val device: UsbDevice = driver.device
        private val port: UsbSerialPort = driver.ports[0]
        private val label = "USB: " + (device.productName ?: "serial device")
        @Volatile var alive = true

        private val rxLine = StringBuilder()
        private val hexDigits = "0123456789ABCDEF"

        private fun emitRx(fragment: Boolean = false) {
            if (rxLine.isEmpty()) return
            val at = System.currentTimeMillis()
            val prefix = if (fragment) "RX [fragment] " else "RX "
            val message = prefix + rxLine.toString()
            rxLine.setLength(0)
            main.post { onLog(at, message) }
        }

        // ESP summaries and NMEA use ASCII. Keep partial lines across serial reads
        // and escape control bytes so malformed input is also visible in the UI.
        private fun recordRx(bytes: ByteArray, count: Int) {
            for (i in 0 until count) {
                val value = bytes[i].toInt() and 0xff
                when (value) {
                    10, 13 -> emitRx()
                    in 32..126 -> rxLine.append(value.toChar())
                    else -> rxLine.append("\\x")
                        .append(hexDigits[value ushr 4]).append(hexDigits[value and 15])
                }
                if (rxLine.length >= 1024) emitRx(fragment = true)
            }
        }

        override fun run() {
            try {
                trace("port.open") { port.open(conn) }
                // ESP32 devkits wire DTR/RTS to EN/IO0; leave both de-asserted so the board
                // is not held in reset or dropped into the bootloader. It may still reboot once.
                try { trace("setDTR(false)") { port.setDTR(false) } } catch (_: Exception) {}
                try { trace("setRTS(false)") { port.setRTS(false) } } catch (_: Exception) {}

                post(ReceiverInfo("searching", label))
                while (alive && !detectAndRead()) { /* retry the baud list */ }
            } catch (e: Exception) {
                log("USB worker stopped: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                emitRx(fragment = true)
                val portError = alive
                alive = false
                try { trace("port.close") { port.close() } } catch (_: Exception) {}
                main.post {
                    if (session !== this@Session) return@post
                    session = null
                    if (started) {
                        onInfo(ReceiverInfo(if (portError) "portUnavailable" else "disconnected", label))
                        main.postDelayed(rescan, 2000) // reconnect if still attached
                    }
                }
            }
        }

        private fun post(info: ReceiverInfo) { main.post { if (started && session === this@Session && alive) onInfo(info) } }

        /** Lock after two valid NMEA sentences or one complete board summary, then read until detach. */
        private fun detectAndRead(): Boolean {
            log("Selecting baud rates")
            val key = "baud_${device.vendorId}_${device.productId}"
            val order = (listOf(prefs.getInt(key, 0)) + BAUDS).filter { it > 0 }.distinct()
            val buf = ByteArray(2048)
            for (baud in order) {
                if (!alive) return false
                trace("setParameters $baud baud 8N1") {
                    port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                }
                val summary = EspSummary()
                val probe = NmeaDriver(FrameListener { })
                var firstRead = true
                var received = 0L
                var nextUpdate = 0L
                var preview = ""
                val until = SystemClock.elapsedRealtime() + if (baud == 115200) 10000L else 3500L
                while (alive && SystemClock.elapsedRealtime() < until) {
                    val n = if (firstRead) {
                        firstRead = false
                        trace("first read at $baud baud (250 ms timeout)") { port.read(buf, 250) }
                    } else port.read(buf, 250)
                    val now = SystemClock.elapsedRealtime()
                    if (n > 0) {
                        recordRx(buf, n)
                        received += n
                        preview = String(buf, 0, n, Charsets.US_ASCII)
                            .map { if (it in ' '..'~') it else ' ' }
                            .joinToString("").trim().takeLast(96)
                    }
                    if (now >= nextUpdate) {
                        val sample = if (preview.isBlank()) "" else "\nLast bytes: $preview"
                        log("$baud baud: read $n bytes; $received total$sample")
                        post(ReceiverInfo("searching", "$label · $baud baud · $received bytes this attempt$sample", baud = baud))
                        nextUpdate = now + 750
                    }
                    if (n <= 0) continue
                    probe.feed(buf, n, now)
                    summary.feed(buf, n, now)
                    val raw = probe.validSentences >= 2
                    if (raw || summary.matches >= 1) {
                        log("Recognized ${if (raw) "NMEA" else EspSummary.NAME} at $baud baud")
                        prefs.edit().putInt(key, baud).apply()
                        val driver = NmeaDriver(FrameListener { frame -> main.post { if (alive) onFrame(frame) } })
                        post(ReceiverInfo("connected", label, if (raw) driver.name else EspSummary.NAME,
                            baud, if (raw) driver.capabilities else emptySet()))
                        fun publishSummary() {
                            val sample = summary.snapshot()
                            main.post { if (alive) onSummary(sample) }
                        }
                        if (!raw) publishSummary()
                        while (alive) {
                            val size = port.read(buf, 200)
                            val at = SystemClock.elapsedRealtime()
                            recordRx(buf, size)
                            if (raw) {
                                if (size > 0) driver.feed(buf, size, at) else driver.idle(at)
                            } else if (size > 0 && summary.feed(buf, size, at)) {
                                publishSummary()
                            }
                        }
                        return true
                    }
                }
                emitRx(fragment = true)
                log("Probe ended at $baud baud: $received bytes, ${summary.matches} summaries, ${probe.validSentences} NMEA sentences")
            }
            return false
        }
    }
}
