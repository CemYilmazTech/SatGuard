package com.satguard.app

import android.location.GnssStatus

internal class DetectorPipeline(
    private val emit: (ReceiverState, Map<String, Any?>) -> Unit,
    private val notifyAlert: (String, String) -> Unit,
    /** Optional map reporting: receiver id, time, tracked, used, mean C/N0, gain present, degraded. */
    private val report: ((String, Long, Int, Int?, Double?, Boolean, Boolean) -> Unit)? = null
) {
    fun assess(rx: ReceiverState, source: String, now: Long, sky: Sky, used: Int? = null) {
        if (now - rx.lastTrend >= 900) {
            rx.lastTrend = now
            val galileo = sky.filterKeys { it.constellation == GnssStatus.CONSTELLATION_GALILEO }
            val levels = galileo.mapValues { (_, signals) ->
                val values = signals.values.sorted()
                (values[(values.size - 1) / 2] + values[values.size / 2]) / 2
            }.mapKeys { it.key.mhz.toString() }
            emit(rx, mapOf("type" to "trend", "at" to now, "levels" to levels,
                "tracked" to galileo.values.flatMap { it.keys }.distinct().size, "used" to used))
        }
        val guard = rx.guards.getValue(source)
        rx.lastObservation = now
        val results = guard.process(now, sky, if (now - rx.gainAt <= 2000) rx.gains else emptyMap())
        val galileoResults = results.filterKeys { it.constellation == GnssStatus.CONSTELLATION_GALILEO }
        val newEvents = galileoResults.filterValues { it.notifyUser }
        if (source == rx.incidentSource) rx.ownerLastSeen = now
        val open = galileoResults.any { (_, result) -> result.incidentActive }
        val summary = when {
            open -> galileoResults.filterValues { it.incidentActive }.entries.joinToString { "${it.key.label}: ${it.value.state}" }
            galileoResults.any { it.value.state == "Reception degraded" } -> "Reception weakened. Buildings or blocked sky can reduce signal strength."
            sky.keys.none { it.constellation == GnssStatus.CONSTELLATION_GALILEO } -> "No usable Galileo signals. Monitoring resumes automatically when reception returns."
            galileoResults.any { it.value.state == "Receiver gain changed" } -> "Receiver gain changed"
            else -> "Monitoring satellite reception"
        }
        emit(rx, mapOf("type" to "guard", "summary" to summary,
            "rf" to (now - rx.gainAt <= 2000 && rx.gains.keys.any { it.constellation == GnssStatus.CONSTELLATION_GALILEO && it in sky })))
        if (report != null) {
            val galileoSky = sky.filterKeys { it.constellation == GnssStatus.CONSTELLATION_GALILEO }
            val strengths = galileoSky.values.flatMap { it.values }
            val hasGain = now - rx.gainAt <= 2000 &&
                rx.gains.keys.any { it.constellation == GnssStatus.CONSTELLATION_GALILEO && it in sky }
            val degraded = galileoResults.values.any { it.state == "Reception degraded" || it.incidentActive }
            report.invoke(rx.id, now, galileoSky.values.flatMap { it.keys }.distinct().size, used,
                if (strengths.isEmpty()) null else strengths.average(), hasGain, degraded)
        }
        if (newEvents.isNotEmpty() && !rx.incidentOpen) {
            rx.incidentSource = source
            val message = newEvents.entries.joinToString { (band, r) ->
                "${band.label}: gain fell and ${r.affected} of ${r.total} previous satellites weakened or disappeared."
            }
            val title = "Suspected Galileo interference (${rx.label})"
            notifyAlert(title, message + " Cross-check your position if navigation is important.")
            emit(rx, mapOf("type" to "alert", "alertType" to "interference", "title" to title,
                "message" to (message + " Cross-check your position."), "at" to now, "timeMs" to System.currentTimeMillis()))
        }
        if (open) {
            rx.incidentOpen = true
            rx.incidentSource = source
            rx.ownerLastSeen = now
        } else if (source == rx.incidentSource) {
            rx.incidentOpen = false
        } else if (rx.incidentOpen && now - rx.ownerLastSeen > 60000 && newEvents.isEmpty()
            && galileoResults.values.any { it.state == "Monitoring" } && rx.gains.isNotEmpty() && now - rx.gainAt <= 2000) {
            // Another input path has been tracking for a minute. Release only the notification latch.
            rx.incidentOpen = false
        }
    }

    fun updateIntegrity(phone: ReceiverState, checks: NavigationChecks, now: Long) {
        emit(phone, checks.status(now))
        val warning = checks.warning(now) ?: return
        val title = "Possible navigation spoofing"
        notifyAlert(title, warning)
        emit(phone, mapOf("type" to "alert", "alertType" to "spoofing", "title" to title,
            "message" to warning, "at" to now, "timeMs" to System.currentTimeMillis()))
    }

}
