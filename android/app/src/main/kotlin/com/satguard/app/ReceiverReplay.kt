package com.satguard.app

import android.location.Location
import android.location.LocationManager

/**
 * Detector simulation cases. A case only changes receiver readings; [DetectorPipeline] decides
 * whether to alert, exactly as in the live service.
 *
 * A [Playback] produces one replay second per [Playback.step] call. The caller owns the clock:
 * GnssMonitorService steps it once a second in real time (status, measurements, fix, trend,
 * guard, integrity and alert events through the normal path), while [runCase] steps it in a loop
 * for the instant startup self-test.
 */
internal object ReceiverReplay {
    /** Replay time (ms) at which every case applies its change. */
    const val CHANGE_AT_MS = 20_000L
    // Each run ends ~8 s after the expected alert (RF ~5 s, navigation ~10 s after the change).
    private const val RF_SECONDS = 33
    private const val NAV_SECONDS = 38

    private const val GPS_ACCURACY_M = 8f
    private const val NETWORK_ACCURACY_M = 45f
    private const val REFERENCE_ERROR_MS = 1100L
    private const val CLOCK_ERROR_MS = 1.0
    private const val START_UTC_MS = 1790000000000L
    private const val LEAP_SECONDS = 18
    private const val LATITUDE = 42.70
    private const val LONGITUDE = 23.32
    private const val E1_HZ = 1575420000.0

    private val SATELLITES = listOf(5, 12, 19, 30)
    private val ELEVATION = listOf(62.0, 45.0, 33.0, 21.0)
    private val AZIMUTH = listOf(40.0, 130.0, 220.0, 310.0)

    /** What changes at [CHANGE_AT_MS]. Everything else is a healthy receiver. */
    internal class Scenario(
        val signal: Double = 39.0,       // C/N0 of the first satellite; the others are +1, +2, +3
        val gain: Double? = -40.0,       // receiver gain, null = receiver reports none
        val signalDrop: Double = 0.0,    // dB lost by every signal at the change
        val gainChange: Double = 0.0,    // dB change of the gain at the change
        val latitudeShift: Double = 0.0, // degrees the satellite fix moves north
        val clockShiftMs: Long = 0,      // receiver clock jump
    )

    internal class Case(
        val id: String,
        val kind: String, // "rf" | "nav"
        val title: String,
        val signal: String,
        val expected: String,
        val expectedTypes: List<String>,
        val scenario: Scenario,
    ) {
        val seconds: Int get() = if (kind == "rf") RF_SECONDS else NAV_SECONDS
    }

    private const val RF_BASE = "Four Galileo E1 satellites (E5, E12, E19, E30)"
    private const val NAV_BASE = "Satellite and network fixes agree, receiver clock matches the online time reference."

    private val all = listOf(
        Case("rf_drop", "rf", "Signal and gain drop",
            "$RF_BASE at 39–42 dB-Hz, receiver gain −40 dB. At 20 s every signal drops 11 dB and gain drops 9 dB.",
            "Suspected Galileo interference", listOf("interference"),
            Scenario(signal = 39.0, gain = -40.0, signalDrop = 11.0, gainChange = -9.0)),
        Case("rf_weak", "rf", "Weaker receiver baseline",
            "$RF_BASE at 32–35 dB-Hz, receiver gain −53 dB. At 20 s every signal drops 11 dB and gain drops 9 dB.",
            "Suspected Galileo interference", listOf("interference"),
            Scenario(signal = 32.0, gain = -53.0, signalDrop = 11.0, gainChange = -9.0)),
        Case("rf_indoor", "rf", "Indoor-like signal loss",
            "$RF_BASE at 39–42 dB-Hz, receiver gain −40 dB. At 20 s every signal drops 11 dB, gain stays at −40 dB.",
            "No alert", emptyList(),
            Scenario(signal = 39.0, gain = -40.0, signalDrop = 11.0)),
        Case("rf_no_gain", "rf", "Gain unavailable",
            "$RF_BASE at 39–42 dB-Hz, receiver reports no gain. At 20 s every signal drops 11 dB.",
            "No alert", emptyList(),
            Scenario(signal = 39.0, gain = null, signalDrop = 11.0)),
        Case("nav_both", "nav", "Shifted coordinates and receiver clock",
            "$NAV_BASE At 20 s the satellite fix moves 0.011° north (≈1.2 km) and the receiver clock jumps +12 s. Network fix and time reference stay put.",
            "Possible navigation spoofing", listOf("spoofing"),
            Scenario(latitudeShift = 0.011, clockShiftMs = 12000)),
        Case("nav_position", "nav", "Shifted coordinates only",
            "$NAV_BASE At 20 s the satellite fix moves 0.011° north (≈1.2 km). Receiver clock unchanged.",
            "No alert", emptyList(),
            Scenario(latitudeShift = 0.011)),
        Case("nav_clock", "nav", "Shifted receiver clock only",
            "$NAV_BASE At 20 s the receiver clock jumps +12 s. Satellite fix unchanged.",
            "No alert", emptyList(),
            Scenario(clockShiftMs = 12000)),
        Case("nav_none", "nav", "Unchanged receiver",
            "$NAV_BASE Nothing changes.",
            "No alert", emptyList(),
            Scenario()),
    )

    private fun find(id: String) =
        all.firstOrNull { it.id == id } ?: throw IllegalArgumentException("Unknown case $id")

    private fun fix(provider: String, latitude: Double, accuracy: Float, now: Long) =
        Location(provider).apply {
            this.latitude = latitude
            longitude = LONGITUDE
            this.accuracy = accuracy
            elapsedRealtimeNanos = now * 1000000L
        }

    /**
     * One case in progress. [base] is the SystemClock.elapsedRealtime() value at replay second 0;
     * every timestamp handed to the detectors is [base] + replay time, so the dashboard's clock,
     * charts and alert markers line up with real time. [out] receives the receiver-side events
     * the live service would send (status, measurements, fix); the pipeline emits the rest.
     */
    internal class Playback(
        val case: Case,
        private val base: Long,
        private val pipeline: DetectorPipeline,
        private val rx: ReceiverState,
        private val out: (Map<String, Any?>) -> Unit,
    ) {
        private val channel = Channel.from(6, E1_HZ)
        private val checks = NavigationChecks()
        private val fullBias = -(START_UTC_MS - 315964800000L + LEAP_SECONDS * 1000L) * 1000000L

        init { checks.recordReference(START_UTC_MS, base, REFERENCE_ERROR_MS) }

        val seconds: Int get() = case.seconds

        fun step(second: Int) {
            val offsetMs = second * 1000L
            val now = base + offsetMs
            val s = case.scenario
            val changed = offsetMs >= CHANGE_AT_MS

            // Sky: Galileo E1, one reading per satellite.
            val levels = SATELLITES.indices.map { s.signal + it - (if (changed) s.signalDrop else 0.0) }
            val sky: Sky = mutableMapOf()
            for ((i, satellite) in SATELLITES.withIndex()) sky.observe(channel, satellite, levels[i])
            val gain = s.gain?.let { it + (if (changed) s.gainChange else 0.0) }
            rx.gains = if (gain == null) emptyMap() else mapOf(channel to gain)
            rx.gainAt = now
            rx.statusAt = now
            pipeline.assess(rx, "status", now, sky, SATELLITES.size)
            out(mapOf("type" to "status", "satellites" to SATELLITES.indices.map { i ->
                mapOf(
                    "svid" to SATELLITES[i], "cn0DbHz" to levels[i],
                    "elevationDeg" to ELEVATION[i], "azimuthDeg" to AZIMUTH[i],
                    "usedInFix" to true, "carrierFrequencyHz" to E1_HZ,
                )
            }))
            out(mapOf("type" to "measurements", "timeNanos" to now * 1000000L,
                "measurements" to SATELLITES.indices.map { i ->
                    mapOf(
                        "svid" to SATELLITES[i], "cn0DbHz" to levels[i], "basebandCn0DbHz" to null,
                        "carrierFrequencyHz" to E1_HZ, "agcDb" to gain,
                        "pseudorangeRateMps" to null, "multipathIndicator" to 2,
                    )
                }))

            // Position: a satellite and a network fix every 5 s, as in the self-test.
            val latitude = LATITUDE + (if (changed) s.latitudeShift else 0.0)
            if (second % 5 == 0) {
                checks.location(fix(LocationManager.GPS_PROVIDER, latitude, GPS_ACCURACY_M, now), now)
                checks.location(fix(LocationManager.NETWORK_PROVIDER, LATITUDE, NETWORK_ACCURACY_M, now), now)
            }
            out(mapOf("type" to "fix", "at" to now, "lat" to latitude, "lon" to LONGITUDE,
                "accuracy" to GPS_ACCURACY_M.toDouble()))

            // Time: receiver clock against the online reference.
            val receiverMs = offsetMs + (if (changed) s.clockShiftMs else 0L)
            checks.clockReading(now, now, receiverMs * 1000000L, fullBias, 0.0,
                LEAP_SECONDS, 0, CLOCK_ERROR_MS)
            pipeline.updateIntegrity(rx, checks, now)
        }

        /** Result of the run, from the alert events it raised (untagged, in order). */
        fun outcome(alerts: List<Map<String, Any?>>): Map<String, Any?> {
            val first = alerts.firstOrNull()
            return mapOf(
                "id" to case.id,
                "observed" to alerts.joinToString { it["title"].toString() }.ifEmpty { "No alert" },
                "message" to first?.get("message"),
                "secondsAfterChange" to first?.let { ((it["at"] as Long) - base - CHANGE_AT_MS) / 1000.0 },
                "passed" to (alerts.map { it["alertType"] } == case.expectedTypes),
            )
        }

        fun close() = checks.stop()
    }

    /** Throws IllegalArgumentException for an unknown [id]. */
    fun playback(
        id: String, base: Long, pipeline: DetectorPipeline, rx: ReceiverState,
        out: (Map<String, Any?>) -> Unit,
    ) = Playback(find(id), base, pipeline, rx, out)

    /** Case list for the UI. */
    @JvmStatic fun cases(): List<Map<String, Any?>> = all.map {
        mapOf(
            "id" to it.id, "kind" to it.kind, "title" to it.title, "signal" to it.signal,
            "expected" to it.expected, "expectAlert" to it.expectedTypes.isNotEmpty(),
            "changeAtMs" to CHANGE_AT_MS, "durationMs" to it.seconds * 1000L,
        )
    }

    /** Instant replay of one case in its own receiver state, with no notifications. */
    @JvmStatic fun runCase(id: String): Map<String, Any?> {
        val alerts = mutableListOf<Map<String, Any?>>()
        val pipeline = DetectorPipeline(
            { _, event -> if (event["type"] == "alert") alerts.add(event) },
            { _, _ -> } // Device notifications are for the live service.
        )
        val playback = playback(id, 0L, pipeline, ReceiverState("phone", "Replay")) { }
        try {
            for (second in 0 until playback.seconds) playback.step(second)
        } finally {
            playback.close()
        }
        return playback.outcome(alerts)
    }

    /** Startup summary: "title\nobserved" -> passed. */
    @JvmStatic fun run(): Map<String, Boolean> {
        val results = linkedMapOf<String, Boolean>()
        for (case in all) {
            val r = runCase(case.id)
            results["${case.title}\n${r["observed"]}"] = r["passed"] as Boolean
        }
        return results
    }
}