package com.satguard.app


internal data class Channel(val constellation: Int, val mhz: Int) {
    val label: String get() {
        val system = when (constellation) {
            1 -> "GPS"; 3 -> "GLONASS"; 5 -> "BeiDou"; 6 -> "Galileo"
            4 -> "QZSS"; 7 -> "NavIC"; 2 -> "SBAS"; else -> "GNSS"
        }
        return if (mhz == 0) "$system (frequency unavailable)" else "$system $mhz MHz"
    }
    companion object {
        fun from(system: Int, hz: Double?): Channel {
            val mhz = hz?.takeIf { it.isFinite() && it > 0 }?.let { Math.round(it / 1e6).toInt() } ?: 0
            return Channel(system, mhz)
        }
    }
}

internal typealias Sky = MutableMap<Channel, MutableMap<Int, Double>>

internal fun Sky.observe(channel: Channel, svid: Int, cn0: Double) {
    if (svid <= 0 || !cn0.isFinite() || cn0 <= 0 || cn0 > 63) return
    val signals = getOrPut(channel) { mutableMapOf() }
    signals[svid] = maxOf(signals[svid] ?: 0.0, cn0)
}

internal class AnomalyDetector {
    private val guards = mutableMapOf<Channel, RfGuard>()
    fun process(now: Long, sky: Sky, gain: Map<Channel, Double>): Map<Channel, RfGuard.Result> {
        val channels = guards.keys.toSet() + sky.keys + gain.keys
        return channels.associateWith { channel ->
            guards.getOrPut(channel) { RfGuard() }.update(now, sky[channel].orEmpty(), gain[channel])
        }
    }
}
