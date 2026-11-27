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
 */
@Suppress("DEPRECATION")
class GnssMonitorService : Service() {

    companion object {
        const val CH_STATUS = "satguard_status"
        const val CH_ALERT = "satguard_alerts"
        const val NOTIF_STATUS = 1

        @Volatile var running = false
        @Volatile var sink: EventChannel.EventSink? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private var registered = false
    private var lastNotifUpdate = 0L
    private var gainAt = -10000L
    private var gains: Map<Channel, Double> = emptyMap()
    private var statusAt = -10000L
    private var lastObservation = -1L
    private var inputSource = ""
    private val guardsBySource = mapOf("status" to AnomalyDetector(), "raw" to AnomalyDetector())
    private var incidentOpen = false
    private var incidentSource = ""
    private var navRegistered = false
    private var nextAlertId = 100
    private val watchdog = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (lastObservation < 0 || now - lastObservation > 5000)
                emit(mapOf("type" to "guard", "summary" to "Waiting for current GNSS observations"))
            main.postDelayed(this, 3000)
        }
    }

    // Accept Galileo I/NAV pages for consumers. Reception alone never produces
    // an authentication verdict. Unsupported navigation callbacks are optional.
    private val locationListener = object : android.location.LocationListener {
        override fun onLocationChanged(location: android.location.Location) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Legacy location callback")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
    }
    private val navCallback = object : GnssNavigationMessage.Callback() {
        override fun onGnssNavigationMessageReceived(page: GnssNavigationMessage) {
            if (page.type != GnssNavigationMessage.TYPE_GAL_I ||
                page.status != GnssNavigationMessage.STATUS_PARITY_PASSED ||
                page.data.size != 29) return
            emit(mapOf("type" to "inav", "svid" to page.svid, "messageId" to page.messageId,
                "submessageId" to page.submessageId, "elapsedNanos" to SystemClock.elapsedRealtimeNanos(),
                "data" to page.data))
        }
    }


    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val first = buildStatus("Protection is ON - waiting for Galileo signals")
        try {
            if (Build.VERSION.SDK_INT >= 29) {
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

        register()
        running = true
        return START_STICKY
    }

    override fun onDestroy() {
        unregister()
        running = false
        super.onDestroy()
    }

    // ---------- GNSS ----------

    @SuppressLint("MissingPermission") // checked in onStartCommand
    private fun register() {
        if (registered) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm.registerGnssMeasurementsCallback(measurementsCallback, main)
        lm.registerGnssStatusCallback(statusCallback, main)
        navRegistered = try {
            lm.registerGnssNavigationMessageCallback(navCallback, main)
        } catch (_: UnsupportedOperationException) { false }
        if (lm.getProvider(LocationManager.GPS_PROVIDER) != null)
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, locationListener, main.looper)
        main.post(watchdog)
        registered = true
    }

    private fun unregister() {
        if (!registered) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm.unregisterGnssMeasurementsCallback(measurementsCallback)
        lm.unregisterGnssStatusCallback(statusCallback)
        if (navRegistered) lm.unregisterGnssNavigationMessageCallback(navCallback)
        lm.removeUpdates(locationListener)
        main.removeCallbacks(watchdog)
        registered = false
    }

    private fun emit(event: Map<String, Any?>) {
        try {
            sink?.success(event)
        } catch (e: Exception) {
            sink = null // UI engine is gone
        }
    }

    private val measurementsCallback = object : GnssMeasurementsEvent.Callback() {
        override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
            val galileo = event.measurements.filter {
                it.constellationType == GnssStatus.CONSTELLATION_GALILEO && it.cn0DbHz > 0
            }
            val cn0 = galileo.map { it.cn0DbHz }
            val elapsed = SystemClock.elapsedRealtime()
            gains = if (Build.VERSION.SDK_INT >= 33) event.gnssAutomaticGainControls
                .filter { it.carrierFrequencyHz > 0 && it.levelDb.isFinite() }
                .associate { Channel.from(it.constellationType, it.carrierFrequencyHz.toDouble()) to it.levelDb }
            else emptyMap()
            gainAt = elapsed
            if (elapsed - statusAt > 3500) {
                val sky: Sky = mutableMapOf()
                for (m in event.measurements) {
                    val hz = if (Build.VERSION.SDK_INT >= 26 && m.hasCarrierFrequencyHz())
                        m.carrierFrequencyHz.toDouble() else null
                    sky.observe(Channel.from(m.constellationType, hz), m.svid, m.cn0DbHz)
                }
                assess("raw", elapsed, sky)
            }

            emit(
                mapOf(
                    "type" to "measurements",
                    "timeNanos" to event.clock.timeNanos,
                    "measurements" to galileo.map { measurementToMap(it) },
                )
            )

            val now = System.currentTimeMillis()
            if (now - lastNotifUpdate > 5_000) {
                lastNotifUpdate = now
                val text = if (cn0.isEmpty()) "Protection is ON - no Galileo signals"
                else "Protection is ON - %d Galileo signals, C/N0 %.1f dB-Hz".format(cn0.size, cn0.average())
                (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(NOTIF_STATUS, buildStatus(text))
            }
        }

        override fun onStatusChanged(status: Int) {
            // 0 = not supported, 1 = ready, 2 = location disabled, 3 = not allowed
            emit(mapOf("type" to "supportStatus", "status" to status))
        }
    }

    private val statusCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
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
            statusAt = SystemClock.elapsedRealtime()
            assess("status", statusAt, sky)
            emit(mapOf("type" to "status", "satellites" to sats))
        }
    }

    private fun assess(source: String, now: Long, sky: Sky) {
        val switched = inputSource != source
        inputSource = source
        val guard = guardsBySource.getValue(source)
        lastObservation = now
        val results = guard.process(now, sky, if (now - gainAt <= 2000) gains else emptyMap())
        val newEvents = results.filterValues { it.notifyUser }
        val open = results.any { (_, result) -> result.incidentActive }
        val summary = when {
            open -> results.filterValues { it.incidentActive }.entries.joinToString { "${it.key.label}: ${it.value.state}" }
            results.any { it.value.state == "Reception degraded" } -> "Reception degraded"
            sky.isEmpty() -> "No usable satellite signals"
            results.any { it.value.state == "Receiver gain changed" } -> "Receiver gain changed"
            else -> "Monitoring satellite reception"
        }
        emit(mapOf("type" to "guard", "summary" to summary))
        if (newEvents.isNotEmpty() && !incidentOpen) {
            incidentSource = source
            val message = newEvents.entries.joinToString { (band, r) ->
                "${band.label}: gain fell and ${r.affected} of ${r.total} previous satellites weakened or disappeared."
            }
            val title = "Suspected RF interference"
            notifyAlert(title, message)
            emit(mapOf("type" to "alert", "alertType" to "interference", "title" to title,
                "message" to message, "timeMs" to System.currentTimeMillis()))
        }
        if (open) incidentOpen = true
        else if (!switched && sky.isNotEmpty() && results.values.any { it.state == "Monitoring" }
            && source == incidentSource) incidentOpen = false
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
