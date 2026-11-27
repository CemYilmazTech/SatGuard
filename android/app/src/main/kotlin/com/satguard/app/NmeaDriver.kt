// Place at: android/app/src/main/kotlin/com/satguard/app/NmeaDriver.kt
package com.satguard.app

/**
 * Baseline driver: works with any receiver that outputs NMEA 0183.
 * Provides per-signal C/N0 + elevation/azimuth (GSV). No AGC, so RfGuard can show
 * "Reception degraded" for this receiver but will not raise an interference alert on its own.
 *
 * GSV sentences arrive in groups (one group per talker and, with NMEA 4.10, per signal ID).
 * A group is only used once its last sentence has arrived; otherwise a half-received epoch
 * would look like satellites disappearing and trigger false "degraded" states.
 */
internal class NmeaDriver(private val listener: FrameListener) : ReceiverDriver {
    override val name = "NMEA 0183"
    override val capabilities = setOf(Capability.CN0, Capability.ELEV_AZ)

    /** Sentences with a valid checksum seen so far (used to detect the baud rate). */
    var validSentences = 0
        private set

    private class Pending(var next: Int, val sats: MutableList<SatObservation>)
    private class Group(val at: Long, val sats: List<SatObservation>)

    private val line = StringBuilder()
    private val pending = HashMap<String, Pending>()
    private val complete = HashMap<String, Group>()
    private var dirty = false
    private var lastEmit = -10_000L

    override fun feed(bytes: ByteArray, length: Int, nowMs: Long) {
        for (i in 0 until length) {
            val c = (bytes[i].toInt() and 0xFF).toChar()
            when {
                c == '$' -> { line.setLength(0); line.append(c) }
                c == '\r' || c == '\n' -> if (line.isNotEmpty()) { handle(line.toString(), nowMs); line.setLength(0) }
                line.isNotEmpty() -> if (line.length < 120) line.append(c) else line.setLength(0)
            }
        }
        // Normally a frame is flushed by idle() once the epoch burst ends. This covers slow,
        // continuous streams (e.g. 9600 baud) that never go quiet.
        if (dirty && nowMs - lastEmit >= 1500) emit(nowMs)
    }

    override fun idle(nowMs: Long) {
        if (dirty) emit(nowMs)
    }

    private fun handle(s: String, nowMs: Long) {
        val star = s.lastIndexOf('*')
        if (star < 6 || s.length < star + 3) return
        val given = s.substring(star + 1, star + 3).toIntOrNull(16) ?: return
        var x = 0
        for (i in 1 until star) x = x xor s[i].code
        if (x != given) return
        validSentences++
        val f = s.substring(1, star).split(',')
        val type = f[0]
        if (type.length == 5 && type.endsWith("GSV")) gsv(type.substring(0, 2), f, nowMs)
    }

    // $--GSV,total,num,inView,{svid,elev,az,snr}x1..4[,signalId]
    private fun gsv(talker: String, f: List<String>, nowMs: Long) {
        val total = f.getOrNull(1)?.toIntOrNull() ?: return
        val num = f.getOrNull(2)?.toIntOrNull() ?: return
        if (f.size < 4) return
        val hasSig = (f.size - 4) % 4 == 1
        val sigId = if (hasSig) f.last().toIntOrNull() else null
        val key = "$talker/${sigId ?: 0}"

        val p = if (num == 1) Pending(1, mutableListOf()).also { pending[key] = it } else pending[key]
        if (p == null || p.next != num) { pending.remove(key); return }
        p.next = num + 1

        val n = (f.size - 4 - (if (hasSig) 1 else 0)) / 4
        for (k in 0 until n) {
            val base = 4 + 4 * k
            val id = f[base].toIntOrNull() ?: continue
            val snr = f[base + 3].toIntOrNull() ?: continue // empty SNR = in view but not tracked
            if (snr <= 0) continue
            val (constellation, svid) = mapId(talker, id) ?: continue
            val hz = signalHz(constellation, sigId)
            p.sats.add(
                SatObservation(
                    channel = Channel.from(constellation, hz),
                    svid = svid,
                    cn0 = snr.toDouble(),
                    carrierHz = hz,
                    elevationDeg = f[base + 1].toIntOrNull()?.toDouble(),
                    azimuthDeg = f[base + 2].toIntOrNull()?.toDouble(),
                )
            )
        }
        if (num == total) {
            pending.remove(key)
            complete[key] = Group(nowMs, p.sats.toList()) // an empty group is valid: "0 satellites"
            dirty = true
        }
    }

    private fun emit(nowMs: Long) {
        dirty = false
        lastEmit = nowMs
        // A talker/signal that stopped reporting drops out of the sky after 2.5 s.
        complete.values.removeAll { nowMs - it.at > 2500 }
        listener.onFrame(SkyFrame(nowMs, complete.values.flatMap { it.sats }))
    }

    /** NMEA talker + id -> (Android constellation number, svid). */
    private fun mapId(talker: String, id: Int): Pair<Int, Int>? = when (talker) {
        "GP" -> if (id in 33..64) 2 to id + 87 else 1 to id // 33..64 = SBAS
        "GL" -> 3 to (if (id > 64) id - 64 else id)          // 65..96 = GLONASS slots
        "GA" -> 6 to id
        "GB", "BD" -> 5 to id
        "GQ" -> 4 to id
        "GI" -> 7 to id
        else -> null
    }

    /**
     * NMEA 4.10 signal ID -> nominal carrier frequency in Hz (null = unknown / not reported).
     * Rounded to MHz by Channel.from, which gives the same channel as Android's own callbacks.
     * VERIFY against the NMEA signal table in your module's datasheet; unknown IDs degrade
     * gracefully to a "frequency unavailable" channel.
     */
    private fun signalHz(constellation: Int, sig: Int?): Double? {
        if (sig == null) return null
        val mhz: Double? = when (constellation) {
            1 -> when (sig) { 1, 2, 3 -> 1575.42; 4, 5, 6 -> 1227.60; 7, 8 -> 1176.45; else -> null }
            2 -> if (sig == 1) 1575.42 else null
            3 -> when (sig) { 1, 2 -> 1602.0; 3, 4 -> 1246.0; else -> null }
            4 -> when (sig) { 1, 2, 3, 4 -> 1575.42; 5, 6 -> 1227.60; 7, 8 -> 1176.45; 9, 10 -> 1278.75; else -> null }
            5 -> when (sig) { 1, 2 -> 1561.098; 3, 4 -> 1575.42; 5 -> 1176.45; 6, 7 -> 1207.14; 8 -> 1268.52; else -> null }
            6 -> when (sig) { 1 -> 1176.45; 2 -> 1207.14; 3 -> 1191.795; 4, 5 -> 1278.75; 6, 7 -> 1575.42; else -> null }
            7 -> if (sig == 1) 1176.45 else null
            else -> null
        }
        return mhz?.times(1e6)
    }
}
