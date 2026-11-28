// Place at: android/app/src/main/kotlin/com/satguard/app/GnssMonitorService.kt
package com.satguard.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.GnssMeasurement
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.LocationManager
import android.os.Build
import android.location.GnssNavigationMessage
import android.os.SystemClock
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.EventChannel

/**
 * Owns the GNSS callbacks so protection keeps running when the UI is closed.
 * The Flutter UI only attaches/detaches through [sink].
 *
 * Two independent receivers are monitored in parallel: the phone's own GNSS ("phone") and an
 * optional USB receiver ("usb"). Each has its own [ReceiverState] (guards, gain, incident flags),
 * so one can never open or close the other's incident. Every event sent to Dart carries a
 * "receiver" field.
 *
 * Detection and alert generation live in [DetectorPipeline], shared with [ReceiverReplay].
 */
@Suppress("DEPRECATION")
class GnssMonitorService : Service() {

    companion object {
        const val CH_STATUS = "satguard_status"
        const val CH_ALERT = "satguard_alerts"
        const val NOTIF_STATUS = 1

        // Accessed only on the Android main looper by the service and Flutter bridge.
        private val usbLog = java.util.ArrayDeque<Map<String, Any?>>()
        private val recent = java.util.ArrayDeque<Map<String, Any?>>()
        private val alerts = java.util.ArrayDeque<Map<String, Any?>>()
        private val latest = mutableMapOf<String, Map<String, Any?>>()
        fun usbConsoleSnapshot(): List<Map<String, Any?>> = usbLog.toList()

        fun attach(target: EventChannel.EventSink?) {
            sink = target
            target?.success(mapOf("type" to "session", "now" to SystemClock.elapsedRealtime()))
            usbLog.forEach { target?.success(it) }
            usbInfo?.let { target?.success(it) }
            recent.forEach { target?.success(it) }
            latest.values.forEach { target?.success(it) }
            alerts.forEach { target?.success(it) }
        }
        @Volatile var running = false
        @Volatile var sink: EventChannel.EventSink? = null

        /** The running service, for MainActivity's simulate/stopSimulation calls (main thread). */
        @Volatile var instance: GnssMonitorService? = null

        /** Last USB receiver state; MainActivity replays it when the UI attaches. */
        @Volatile var usbInfo: Map<String, Any?>? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val checks = NavigationChecks()
    private val pipeline = DetectorPipeline(this::emit, this::notifyAlert, report = { rx, now, tracked, used, cn0, gain, degraded ->
        MapReporter.get(this).observation(rx, now, tracked, used, cn0, gain, degraded)
    })

    // Simulation: the same detectors, alert events and real notifications, fed by ReceiverReplay
    // readings while the phone's live callbacks are paused. Alerts are labelled "(Simulation)".
    private val simAlerts = mutableListOf<Map<String, Any?>>()
    private val simPipeline = DetectorPipeline(
        { rx, event ->
            if (event["type"] == "alert") {
                simAlerts.add(event)
                emit(rx, event + ("title" to "${event["title"]} (Simulation)"))
            } else emit(rx, event)
        },
        { title, message -> notifyAlert("$title (Simulation)", message) }
    )
    private var play: ReceiverReplay.Playback? = null
    private var playBase = 0L
    private var playSecond = 0
    private var simulating = false
    private val playTick = Runnable { stepSimulation() }
    private var registered = false
    private var lastNotifUpdate = 0L
    private var navRegistered = false
    private var nextAlertId = 100

    private val phone = ReceiverState("phone", "Phone")
    private val usbRx = ReceiverState("usb", "USB")
    private val receivers = listOf(phone, usbRx)
    private var usb: UsbReceiverManager? = null

    private var comparison = FixComparison()
    private var espSample: Map<String, Any>? = null
    private var comparisonAlert = false

    private val watchdog = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            updateComparison(now)
            for (rx in receivers) {
                if (rx === phone && simulating) continue
                if (rx.active && (rx.lastObservation < 0 || now - rx.lastObservation > 5000))
                    emit(rx, mapOf("type" to "guard", "summary" to "Waiting for current GNSS observations"))
            }
            if (!simulating) pipeline.updateIntegrity(phone, checks, now)
            main.postDelayed(this, 3000)
        }
    }

    // Accept Galileo I/NAV pages for consumers. Reception alone never produces
    // an authentication verdict. Unsupported navigation callbacks are optional.
    private val locationListener = object : android.location.LocationListener {
        override fun onLocationChanged(location: android.location.Location) {
            if (simulating) return
            val now = SystemClock.elapsedRealtime()
            checks.location(location, now)
            MapReporter.get(this@GnssMonitorService).location(location)
            if (location.provider == LocationManager.GPS_PROVIDER && location.latitude.isFinite() && location.longitude.isFinite()) {
                comparison.phone(location.elapsedRealtimeNanos / 1000000, location.latitude, location.longitude,
                    if (location.hasAccuracy()) location.accuracy.toDouble() else null)
                updateComparison(now)
                emit(phone, mapOf("type" to "fix", "at" to location.elapsedRealtimeNanos / 1000000,
                    "lat" to location.latitude, "lon" to location.longitude,
                    "accuracy" to if (location.hasAccuracy()) location.accuracy.toDouble() else null))
            }
            pipeline.updateIntegrity(phone, checks, now)
        }
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Legacy location callback")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
    }
    private val navCallback = object : GnssNavigationMessage.Callback() {
        override fun onGnssNavigationMessageReceived(page: GnssNavigationMessage) {
            if (simulating) return
            if (page.type != GnssNavigationMessage.TYPE_GAL_I ||
                page.status != GnssNavigationMessage.STATUS_PARITY_PASSED ||
                page.data.size != 29) return
            emit(phone, mapOf("type" to "inav", "svid" to page.svid, "messageId" to page.messageId,
                "submessageId" to page.submessageId, "elapsedNanos" to SystemClock.elapsedRealtimeNanos(),
                "data" to page.data))
        }
    }


    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        recent.clear()
        latest.clear()
        alerts.clear()
        emit(phone, mapOf("type" to "session", "now" to SystemClock.elapsedRealtime()))
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val first = buildStatus("Protection is ON - waiting for Galileo signals")
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                // Location only for now. connectedDevice is added once a USB device is actually
                // connected (Android 14 refuses that type before the user granted USB access).
                startForeground(NOTIF_STATUS, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(NOTIF_STATUS, first)
            }
        } catch (e: Exception) {
            // e.g. Android refused to start a location service from the background
            stopSelf()
            return START_NOT_STICKY
        }

        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            stopSelf()
            return START_NOT_STICKY
        }

        try { register() } catch (_: SecurityException) {
            stopSelf()
            return START_NOT_STICKY
        }
        startUsb()
        MapReporter.get(this).monitoring(true)
        running = true
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacks(playTick)
        play?.close()
        play = null
        simulating = false
        instance = null
        checks.stop()
        usb?.stop()
        usb = null
        usbInfo = null
        unregister()
        MapReporter.get(this).monitoring(false)
        running = false
        super.onDestroy()
    }

    // ---------- GNSS (phone) ----------

    @SuppressLint("MissingPermission") // checked in onStartCommand
    private fun register() {
        if (registered) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        registered = true
        lm.registerGnssMeasurementsCallback(measurementsCallback, main)
        lm.registerGnssStatusCallback(statusCallback, main)
        navRegistered = try {
            lm.registerGnssNavigationMessageCallback(navCallback, main)
        } catch (_: UnsupportedOperationException) { false }
        if (lm.getProvider(LocationManager.GPS_PROVIDER) != null)
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, main.looper)
        if (lm.getProvider(LocationManager.NETWORK_PROVIDER) != null)
            lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 3000L, 0f, locationListener, main.looper)
        checks.start()
        main.post(watchdog)
        phone.active = true
    }

    private fun unregister() {
        if (!registered) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm.unregisterGnssMeasurementsCallback(measurementsCallback)
        lm.unregisterGnssStatusCallback(statusCallback)
        if (navRegistered) lm.unregisterGnssNavigationMessageCallback(navCallback)
        lm.removeUpdates(locationListener)
        main.removeCallbacks(watchdog)
        receivers.forEach { it.active = false }
        registered = false
    }

    private fun emit(rx: ReceiverState, event: Map<String, Any?>) {
        val tagged = event + ("receiver" to rx.id)
        when (val type = event["type"] as String) {
            "fix", "integrity", "guard", "supportStatus", "simulation" -> latest[rx.id + type] = tagged
            "trend" -> {
                recent.addLast(tagged)
                val cutoff = (event["at"] as Long) - 300000
                while (recent.size > 700 || (recent.first["at"] as Long) < cutoff) recent.removeFirst()
            }
            "alert" -> { alerts.addLast(tagged); if (alerts.size > 64) alerts.removeFirst() }
        }
        try {
            sink?.success(tagged)
        } catch (e: Exception) {
            sink = null // UI engine is gone
        }
    }

    private val measurementsCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
            if (simulating) return
            val galileo = event.measurements.filter {
                it.constellationType == GnssStatus.CONSTELLATION_GALILEO && it.cn0DbHz > 0
            }
            val cn0 = galileo.map { it.cn0DbHz }
            val elapsed = SystemClock.elapsedRealtime()
            checks.clock(event.clock, elapsed)
            phone.gains = if (Build.VERSION.SDK_INT >= 33) event.gnssAutomaticGainControls
                .filter { it.carrierFrequencyHz > 0 && it.levelDb.isFinite() }
                .associate { Channel.from(it.constellationType, it.carrierFrequencyHz.toDouble()) to it.levelDb }
            else emptyMap()
            phone.gainAt = elapsed
            if (elapsed - phone.statusAt > 3500) {
                val sky: Sky = mutableMapOf()
                for (m in event.measurements) {
                    val hz = if (Build.VERSION.SDK_INT >= 26 && m.hasCarrierFrequencyHz())
                        m.carrierFrequencyHz.toDouble() else null
                    sky.observe(Channel.from(m.constellationType, hz), m.svid, m.cn0DbHz)
                }
                pipeline.assess(phone, "raw", elapsed, sky)
            }

            emit(
                phone,
                mapOf(
                    "type" to "measurements",
                    "timeNanos" to event.clock.timeNanos,
                    "measurements" to galileo.map { measurementToMap(it) },
                )
            )

            val now = SystemClock.elapsedRealtime()
            if (now - lastNotifUpdate > 5_000) {
                lastNotifUpdate = now
                val usbNote = if (usbRx.active) " · USB receiver on" else ""
                val text = if (cn0.isEmpty()) "Protection is ON - no Galileo signals$usbNote"
                else "Protection is ON - %d Galileo signals, C/N0 %.1f dB-Hz%s".format(cn0.size, cn0.average(), usbNote)
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIF_STATUS, buildStatus(text))
            }
        }

        override fun onStatusChanged(status: Int) {
            // 0 = not supported, 1 = ready, 2 = location disabled, 3 = not allowed
            emit(phone, mapOf("type" to "supportStatus", "status" to status))
        }
    }

    private val statusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            if (simulating) return
            val sky: Sky = mutableMapOf()
            val sats = mutableListOf<Map<String, Any?>>()
            for (i in 0 until status.satelliteCount) {
                val hz = if (Build.VERSION.SDK_INT >= 26 && status.hasCarrierFrequencyHz(i))
                    status.getCarrierFrequencyHz(i).toDouble() else null
                sky.observe(Channel.from(status.getConstellationType(i), hz),
                    status.getSvid(i), status.getCn0DbHz(i).toDouble())
                if (status.getConstellationType(i) != GnssStatus.CONSTELLATION_GALILEO) continue
                sats.add(
                    mapOf(
                        "svid" to status.getSvid(i),
                        "cn0DbHz" to status.getCn0DbHz(i).toDouble(),
                        "elevationDeg" to status.getElevationDegrees(i).toDouble(),
                        "azimuthDeg" to status.getAzimuthDegrees(i).toDouble(),
                        "usedInFix" to status.usedInFix(i),
                        "carrierFrequencyHz" to
                                if (Build.VERSION.SDK_INT >= 26 && status.hasCarrierFrequencyHz(i))
                                    status.getCarrierFrequencyHz(i).toDouble() else null,
                    )
                )
            }
            phone.statusAt = SystemClock.elapsedRealtime()
            val used = sats.filter { it["usedInFix"] == true && (it["cn0DbHz"] as Double) > 0 }
                .map { it["svid"] }.distinct().size
            pipeline.assess(phone, "status", phone.statusAt, sky, used)
            emit(phone, mapOf("type" to "status", "satellites" to sats))
        }
    }

    // ---------- GNSS (USB receiver) ----------

    private fun startUsb() {
        if (usb != null) return
        usb = UsbReceiverManager(this, main, this::onUsbLog, this::onUsbInfo, this::onUsbSummary, this::onUsbFrame).also { it.start() }
    }

    private fun onUsbLog(at: Long, message: String) {
        val event = mapOf("type" to "usbLog", "receiver" to "usb", "timeMs" to at, "message" to message)
        usbLog.addLast(event)
        if (usbLog.size > 100) usbLog.removeFirst()
        emit(usbRx, event)
    }

    private fun onUsbSummary(sample: Map<String, Any>) {
        espSample = sample
        updateComparison(SystemClock.elapsedRealtime())
    }

    private fun updateComparison(now: Long) {
        val info = usbInfo ?: return
        val sample = espSample ?: return
        val check: Map<String, Any?> = if (simulating) mapOf("state" to "Paused during simulation")
                    else comparison.evaluate(now, sample)
        val summary = sample + ("comparison" to check)
        if (info["summary"] == summary) return
        val disagreement = check["state"] == "Position disagreement"
        if (disagreement && !comparisonAlert) {
            val title = "Phone and USB positions disagree"
            val message = "Three fresh fix pairs exceeded 50 m. Latest separation: %.0f m.".format(check["meters"])
            emit(usbRx, mapOf("type" to "alert", "alertType" to "receiverDisagreement",
                "title" to title, "message" to message, "at" to now, "timeMs" to System.currentTimeMillis()))
            notifyAlert(title, message)
        }
        comparisonAlert = disagreement
        val event = info + ("summary" to summary)
        usbInfo = event
        emit(usbRx, event)
    }

    private fun onUsbInfo(info: ReceiverInfo) {
        espSample = if (info.state == "connected" && info.protocol == EspSummary.NAME) emptyMap() else null
        comparison.resetUsb()
        comparisonAlert = false
        if (info.state == "connected") {
            recent.removeAll { it["receiver"] == usbRx.id }
            latest.remove(usbRx.id + "guard")
            usbRx.reset() // fresh guards for a (re)connected receiver
            elevateForUsb()
        }
        usbRx.active = info.state == "connected"
        if (info.state != "connected") MapReporter.get(this).forget(usbRx.id)
        val event = mapOf<String, Any?>(
            "type" to "receiverInfo",
            "receiver" to usbRx.id,
            "state" to info.state,
            "label" to info.label,
            "protocol" to info.protocol,
            "baud" to info.baud,
            "capabilities" to info.capabilities.map { it.name },
            "detectionLevel" to info.detectionLevel,
        )
        usbInfo = event
        emit(usbRx, event)
        updateComparison(SystemClock.elapsedRealtime())
    }

    /** Android 14+ wants the connectedDevice type once a USB device is in use (declared in the manifest). */
    private fun elevateForUsb() {
        if (Build.VERSION.SDK_INT < 29) return
        try {
            startForeground(
                NOTIF_STATUS, buildStatus("Protection is ON - USB receiver connected"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (_: Exception) { /* stay on the location type */ }
    }

    private fun onUsbFrame(frame: SkyFrame) {
        val rx = usbRx
        if (!rx.active) return
        val sky: Sky = mutableMapOf()
        val sats = mutableListOf<Map<String, Any?>>()
        for (o in frame.observations) {
            sky.observe(o.channel, o.svid, o.cn0)
            if (o.channel.constellation != GnssStatus.CONSTELLATION_GALILEO) continue
            sats.add(
                mapOf(
                    "svid" to o.svid,
                    "cn0DbHz" to o.cn0,
                    "elevationDeg" to o.elevationDeg,
                    "azimuthDeg" to o.azimuthDeg,
                    "usedInFix" to null,
                    "carrierFrequencyHz" to o.carrierHz,
                )
            )
        }
        frame.gains?.let { rx.gains = it; rx.gainAt = frame.atMs } // future UBX driver (MON-RF)
        rx.statusAt = frame.atMs
        pipeline.assess(rx, "status", frame.atMs, sky)
        emit(rx, mapOf("type" to "status", "satellites" to sats))
    }

    private fun measurementToMap(m: GnssMeasurement): Map<String, Any?> = mapOf(
        "svid" to m.svid,
        "cn0DbHz" to m.cn0DbHz,
        "basebandCn0DbHz" to
                if (Build.VERSION.SDK_INT >= 30 && m.hasBasebandCn0DbHz()) m.basebandCn0DbHz else null,
        "carrierFrequencyHz" to
                if (Build.VERSION.SDK_INT >= 26 && m.hasCarrierFrequencyHz()) m.carrierFrequencyHz.toDouble() else null,
        "agcDb" to
                if (Build.VERSION.SDK_INT >= 26 && m.hasAutomaticGainControlLevelDb()) m.automaticGainControlLevelDb else null,
        "pseudorangeRateMps" to m.pseudorangeRateMetersPerSecond,
        "receivedSvTimeNanos" to m.receivedSvTimeNanos,
        "state" to m.state,
        "multipathIndicator" to m.multipathIndicator,
        "adrState" to m.accumulatedDeltaRangeState,
    )

    // ---------- simulation ----------

    /** Replays one detector case in real time (one replay second per second). Main thread. */
    fun startSimulation(id: String) {
        val now = SystemClock.elapsedRealtime()
        val playback = ReceiverReplay.playback(id, now, simPipeline, phone) { emit(phone, it) }
        if (play != null) finishSimulation(stopped = true)
        phone.reset()
        simAlerts.clear()
        play = playback
        playBase = now
        playSecond = 0
        comparison = FixComparison()
        simulating = true
        updateComparison(SystemClock.elapsedRealtime())
        emit(phone, mapOf(
            "type" to "simulation", "state" to "running", "id" to id,
            "title" to playback.case.title, "signal" to playback.case.signal,
            "expected" to playback.case.expected, "startedAt" to now,
            "changeAtMs" to ReceiverReplay.CHANGE_AT_MS,
            "durationMs" to playback.seconds * 1000L,
        ))
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIF_STATUS, buildStatus("Simulation running - ${playback.case.title}"))
        main.post(playTick)
    }

    fun stopSimulation() {
        if (play != null) finishSimulation(stopped = true)
    }

    private fun stepSimulation() {
        val playback = play ?: return
        val second = playSecond
        if (second >= playback.seconds) { finishSimulation(stopped = false); return }
        try {
            playback.step(second)
        } catch (e: Exception) {
            finishSimulation(stopped = true)
            return
        }
        playSecond = second + 1
        val wait = playBase + playSecond * 1000L - SystemClock.elapsedRealtime()
        main.postDelayed(playTick, maxOf(0L, wait))
    }

    private fun finishSimulation(stopped: Boolean) {
        val playback = play ?: return
        main.removeCallbacks(playTick)
        play = null
        simulating = false
        val outcome = playback.outcome(simAlerts)
        playback.close()
        // Drop the simulated readings; the live view starts again from scratch.
        recent.removeAll { it["receiver"] == phone.id && (it["at"] as Long) >= playBase }
        listOf("fix", "integrity", "guard").forEach { latest.remove(phone.id + it) }
        phone.reset()
        emit(phone, mapOf(
            "type" to "simulation", "state" to (if (stopped) "stopped" else "finished"),
            "id" to playback.case.id, "title" to playback.case.title,
            "expected" to playback.case.expected,
            "observed" to outcome["observed"], "passed" to outcome["passed"],
        ))
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIF_STATUS, buildStatus("Protection is ON - waiting for Galileo signals"))
    }

    // ---------- notifications ----------

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Protection status", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Security alerts", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, packageManager.getLaunchIntentForPackage(packageName),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildStatus(text: String): Notification =
        NotificationCompat.Builder(this, CH_STATUS)
            .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
            .setContentTitle("SatGuard")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .build()

    private fun notifyAlert(title: String, message: String) {
        val n = NotificationCompat.Builder(this, CH_ALERT)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(nextAlertId++, n)
    }
}