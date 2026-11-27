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
    private val detector = AnomalyDetector()
    private var registered = false
    private var lastNotifUpdate = 0L
    private var nextAlertId = 100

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
        registered = true
    }

    private fun unregister() {
        if (!registered) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm.unregisterGnssMeasurementsCallback(measurementsCallback)
        lm.unregisterGnssStatusCallback(statusCallback)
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
            val agc = galileo.mapNotNull {
                if (Build.VERSION.SDK_INT >= 26 && it.hasAutomaticGainControlLevelDb())
                    it.automaticGainControlLevelDb else null
            }

            emit(
                mapOf(
                    "type" to "measurements",
                    "timeNanos" to event.clock.timeNanos,
                    "measurements" to galileo.map { measurementToMap(it) },
                )
            )

            for (alert in detector.process(cn0, agc)) {
                notifyAlert(alert)
                emit(
                    mapOf(
                        "type" to "alert",
                        "alertType" to alert.type,
                        "title" to alert.title,
                        "message" to alert.message,
                        "timeMs" to System.currentTimeMillis(),
                    )
                )
            }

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
            val sats = mutableListOf<Map<String, Any?>>()
            for (i in 0 until status.satelliteCount) {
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
            emit(mapOf("type" to "status", "satellites" to sats))
        }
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

    private fun notifyAlert(a: Alert) {
        val n = NotificationCompat.Builder(this, CH_ALERT)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(a.title)
            .setContentText(a.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(a.message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(nextAlertId++, n)
    }
}
