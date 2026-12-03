package com.health.app.ui.body

import com.health.api.LikelyTemperature
import com.health.api.Metric
import com.health.api.Units
import com.health.app.ui.recent.Recent
import java.util.Locale

/*
 * Likely body temperature (GET /api/temperature/likely): the ring's skin temperature adjusted by the
 * person's own thermometer readings. An estimate, said as one everywhere, never a reading and never
 * an alert's. What Body's temperature tile and its details say about it, worked out here so it can
 * be tested; BodyScreen.kt and BodyDetail.kt draw it.
 */
object Likely {
    const val NAME = "Likely body temperature"

    /** What the switch says. */
    const val SWITCH = "Show likely body temperature"

    /** What the switch's help says before it's on. */
    const val OFFER = "Your ring reads the skin of your finger, which runs cooler than the rest of you. " +
        "Your thermometer readings show by how much, so it can show an estimate beside the ring's."

    /** Shown (with a number), offered (ready, not turned on), pending (needs readings), or nothing to say. */
    enum class State { SHOWN, OFFERED, PENDING, NONE }

    /** Where it stands; while viewing a share ([readOnly]), only what the person chose to show. */
    fun state(l: LikelyTemperature?, readOnly: Boolean = false): State = when {
        l == null || l.deviceId == null -> State.NONE
        l.ready && l.show -> if (l.latest != null) State.SHOWN else State.NONE
        readOnly -> State.NONE
        l.ready -> State.OFFERED
        else -> State.PENDING
    }

    /** "98.1 °F" (or "36.7 °C"). */
    fun value(l: LikelyTemperature, units: Units): String? = l.latest?.let { Recent.value(Metric.SKIN_TEMPERATURE, it.value, units) }

    /** "Likely body temperature: 98.1 °F". */
    fun line(l: LikelyTemperature, units: Units): String? = value(l, units)?.let { "$NAME: $it" }

    /** "±0.4 °F": about how far off it can be. */
    fun spread(celsius: Double, units: Units): String =
        "±" + String.format(Locale.US, "%.1f", Recent.temperatureChange(celsius, units)) + " " + Recent.unit(Metric.SKIN_TEMPERATURE, units)

    /** "Estimated from your ring, using 6 of your thermometer readings (±0.4 °F)." */
    fun used(l: LikelyTemperature, units: Units): String {
        val spread = l.spread?.let { " (${spread(it, units)})" }.orEmpty()
        val kept = l.keptFrom?.let { ", with $it's adjustment" }.orEmpty()
        return "Estimated from your ring, using ${l.used} of your thermometer readings$spread$kept."
    }

    /** "Take 3 more thermometer readings, on different days, to see your likely body temperature." */
    fun needed(l: LikelyTemperature): String {
        val n = maxOf(1, l.needed)
        return if (n == 1) "Take 1 more thermometer reading, on a different day, to see your likely body temperature."
        else "Take $n more thermometer readings, on different days, to see your likely body temperature."
    }

    /** A new ring, with an earlier one's adjustment ready to keep. */
    fun keep(l: LikelyTemperature): String? =
        l.previous?.takeIf { !l.ready }?.let { "A new ring starts over. You can keep $it's adjustment for it instead." }

    /** The window's estimates, in the person's units, for a dashed line beside the ring's. */
    fun points(l: LikelyTemperature?, units: Units): List<com.health.api.Point> =
        if (state(l) != State.SHOWN) emptyList() else l!!.points.map { com.health.api.Point(it.at, Recent.temperature(it.value, units)) }
}
