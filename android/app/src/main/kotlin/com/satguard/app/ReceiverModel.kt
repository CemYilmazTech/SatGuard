// Place at: android/app/src/main/kotlin/com/satguard/app/ReceiverModel.kt
package com.satguard.app

/** What a receiver can report. The "detection level" shown in the UI is derived from this. */
enum class Capability { CN0, ELEV_AZ, USED_IN_FIX, AGC, RAW, NAV_PAGES }

/** One satellite signal, normalized to Android's constellation numbering (see [Channel]). */
internal data class SatObservation(
    val channel: Channel,
    val svid: Int,
    val cn0: Double,
    val carrierHz: Double?,
    val elevationDeg: Double?,
    val azimuthDeg: Double?,
)

/**
 * One normalized view of the sky from one receiver.
 * [gains] == null means this receiver reports no AGC data (RfGuard then cannot raise alerts).
 */
internal class SkyFrame(
    val atMs: Long, // SystemClock.elapsedRealtime() when the epoch was complete
    val observations: List<SatObservation>,
    val gains: Map<Channel, Double>? = null,
)

internal fun interface FrameListener {
    fun onFrame(frame: SkyFrame)
}

/** A protocol parser. Runs on the USB reader thread; output goes through a [FrameListener]. */
internal interface ReceiverDriver {
    val name: String
    val capabilities: Set<Capability>

    /** [nowMs] is SystemClock.elapsedRealtime() at arrival of these bytes. */
    fun feed(bytes: ByteArray, length: Int, nowMs: Long)

    /** Called when the port was quiet for a moment, so a finished epoch can be flushed. */
    fun idle(nowMs: Long)
}

internal data class ReceiverInfo(
    val state: String, // "searching" | "connected" | "disconnected"
    val label: String,
    val protocol: String? = null,
    val baud: Int? = null,
    val capabilities: Set<Capability> = emptySet(),
) {
    val detectionLevel: String
        get() = if (Capability.AGC in capabilities && Capability.CN0 in capabilities) "Full" else "Reduced"
}

/** Everything the service used to keep in globals, now per receiver. */
internal class ReceiverState(val id: String, val label: String) {
    var lastTrend = -1000L
    var ownerLastSeen = -1L
    var active = false
    var gainAt = -10000L
    var gains: Map<Channel, Double> = emptyMap()
    var statusAt = -10000L
    var lastObservation = -1L
    var inputSource = ""
    var incidentOpen = false
    var incidentSource = ""
    var guards: Map<String, AnomalyDetector> = newGuards()

    /** Fresh start, e.g. when a USB receiver is (re)connected. */
    fun reset() {
        lastTrend = -1000L
        ownerLastSeen = -1L
        gainAt = -10000L
        gains = emptyMap()
        statusAt = -10000L
        lastObservation = -1L
        inputSource = ""
        incidentOpen = false
        incidentSource = ""
        guards = newGuards()
    }

    private fun newGuards() = mapOf("status" to AnomalyDetector(), "raw" to AnomalyDetector())
}
