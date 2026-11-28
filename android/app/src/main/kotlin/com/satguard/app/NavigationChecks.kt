package com.satguard.app

import android.location.GnssClock
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.math.abs

/** Compares only named providers. No coordinates are sent to the time service. */
internal class NavigationChecks {
    companion object {
        /** Satellite vs reference time must differ by more than this plus both error bounds. */
        const val TIME_TOLERANCE_MS = 5000.0
    }
    private data class Reference(val utc: Long, val elapsed: Long, val errorMs: Long)
    private val worker = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var reference: Reference? = null
    private val guard = IntegrityGuard()
    private var gps: Location? = null
    private var network: Location? = null
    private var usedGps = -1L
    private var usedNetwork = -1L
    private var discontinuity: Int? = null
    private var meters = 0.0
    private var offsetSeconds = 0.0

    fun start() {
        worker.scheduleWithFixedDelay({
            var conn: HttpsURLConnection? = null
            try {
                val url = URL("https://www.google.com/generate_204?sg=" + UUID.randomUUID())
                val request = url.openConnection() as HttpsURLConnection
                conn = request
                request.useCaches = false
                request.instanceFollowRedirects = false
                request.connectTimeout = 3000
                request.readTimeout = 3000
                request.setRequestProperty("Cache-Control", "no-cache")
                val begin = SystemClock.elapsedRealtime()
                if (request.responseCode == 204) {
                    val utc = request.date
                    val end = SystemClock.elapsedRealtime()
                    val rtt = end - begin
                    if (utc > 0 && rtt in 0..2000 && request.getHeaderFieldInt("Age", 0) == 0)
                        recordReference(utc + 500, begin + rtt / 2, 1000 + rtt)
                }
            } catch (_: java.io.IOException) {
                // The last successful reference expires independently.
            } finally { conn?.disconnect() }
        }, 0, 60, TimeUnit.SECONDS)
    }
    fun stop() { worker.shutdownNow() }

    /** Online time reference: [utc] observed at [elapsed] (elapsedRealtime ms), ±[errorMs]. */
    fun recordReference(utc: Long, elapsed: Long, errorMs: Long) {
        reference = Reference(utc, elapsed, errorMs)
    }

    @Suppress("DEPRECATION")
    fun location(fix: Location, now: Long) {
        val isGps = fix.provider == LocationManager.GPS_PROVIDER
        if (!isGps && fix.provider != LocationManager.NETWORK_PROVIDER) return
        if (fix.isFromMockProvider || !fix.hasAccuracy() ||
            !fix.accuracy.isFinite() || fix.accuracy <= 0 ||
            fix.accuracy > (if (isGps) 75f else 200f)) {
            if (isGps) gps = null else network = null
            guard.position.reset()
            return
        }
        if (isGps) gps = fix else network = fix
        val g = gps ?: return
        val n = network ?: return
        val gt = g.elapsedRealtimeNanos / 1000000
        val nt = n.elapsedRealtimeNanos / 1000000
        if (gt <= usedGps || nt <= usedNetwork || now - gt !in 0..8000 ||
            now - nt !in 0..8000 || abs(gt - nt) > 3000) return
        meters = g.distanceTo(n).toDouble()
        usedGps = gt
        usedNetwork = nt
        val limit = IntegrityGuard.positionLimit(g.accuracy.toDouble(), n.accuracy.toDouble(), gt - nt)
        guard.position.update(maxOf(gt, nt), meters > limit)
    }

    /** Live path: unpacks GnssClock and hands the values to [clockReading]. */
    fun clock(clock: GnssClock, now: Long) {
        val count = clock.hardwareClockDiscontinuityCount
        if (Build.VERSION.SDK_INT < 29 || !clock.hasElapsedRealtimeNanos() ||
            !clock.hasFullBiasNanos() || !clock.hasLeapSecond()) {
            if (discontinuity != count) guard.time.reset()
            discontinuity = count
            guard.time.reset()
            return
        }
        val uncertainty = if (clock.hasBiasUncertaintyNanos()) clock.biasUncertaintyNanos else 0.0
        val timeError = if (clock.hasTimeUncertaintyNanos()) clock.timeUncertaintyNanos else 0.0
        val alignError = if (clock.hasElapsedRealtimeUncertaintyNanos())
            clock.elapsedRealtimeUncertaintyNanos else 0.0
        clockReading(
            now = now,
            stampMs = clock.elapsedRealtimeNanos / 1000000,
            timeNanos = clock.timeNanos,
            fullBiasNanos = clock.fullBiasNanos,
            biasNanos = if (clock.hasBiasNanos()) clock.biasNanos else 0.0,
            leapSecond = clock.leapSecond,
            discontinuityCount = count,
            errorMs = (uncertainty + timeError + alignError) / 1e6,
        )
    }

    /** Shared by the live service and the replay: decoded receiver clock values. */
    fun clockReading(
        now: Long, stampMs: Long, timeNanos: Long, fullBiasNanos: Long, biasNanos: Double,
        leapSecond: Int, discontinuityCount: Int, errorMs: Double,
    ) {
        if (discontinuity != discontinuityCount) guard.time.reset()
        discontinuity = discontinuityCount
        val ref = reference
        if (ref == null || now - ref.elapsed !in 0..120000 || leapSecond !in 1..64) {
            guard.time.reset()
            return
        }
        if (now - stampMs !in 0..2000) { guard.time.reset(); return }
        if (!errorMs.isFinite() || errorMs !in 0.0..500.0) { guard.time.reset(); return }
        val gpsTimeMs = (timeNanos.toDouble() - fullBiasNanos - biasNanos) / 1e6
        val utc = gpsTimeMs + 315964800000.0 - leapSecond * 1000.0
        offsetSeconds = (utc - (ref.utc + stampMs - ref.elapsed)) / 1000
        if (!offsetSeconds.isFinite()) { guard.time.reset(); return }
        guard.time.update(stampMs, abs(offsetSeconds) * 1000 > TIME_TOLERANCE_MS + ref.errorMs + errorMs)
    }

    fun status(now: Long) = mapOf("type" to "integrity", "position" to guard.position.state(now),
        "time" to guard.time.state(now), "meters" to meters, "seconds" to offsetSeconds)
    fun warning(now: Long): String? {
        if (!guard.shouldNotify(now)) return null
        return "Satellite and network positions differ by %.0f m. Satellite time differs from the network reference by %.1f s. Cross-check your location before relying on it.".format(meters, abs(offsetSeconds))
    }
}