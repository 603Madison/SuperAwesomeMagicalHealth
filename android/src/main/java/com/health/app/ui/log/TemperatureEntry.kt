package com.health.app.ui.log

import com.health.api.Module
import com.health.api.Units
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToLong

/**
 * A thermometer reading typed in (+ › Temperature, sent as body temperature in °C through
 * POST /api/measurements): what's typed in the person's units read back to °C, the other scale
 * pointed out (never guessed), when it was taken, and when + offers it. Plain Kotlin, tested
 * without a phone.
 */
object TemperatureEntry {
    /** What the server keeps, °C (its Ingest.BODY_TEMPERATURE_C). */
    const val MIN_C = 30.0
    const val MAX_C = 45.0

    /** What was typed, read. */
    sealed interface Typed {
        data object Empty : Typed
        data class Ok(val celsius: Double) : Typed
        data class Problem(val message: String) : Typed
    }

    /** The unit a reading is typed in: °F for imperial, °C otherwise. */
    fun unit(units: Units): String = if (units == Units.IMPERIAL) "°F" else "°C"

    /** °C in the person's units, one decimal: "100.4 °F", "38.0 °C". */
    fun shown(celsius: Double, units: Units): String =
        String.format(Locale.getDefault(), "%.1f %s", if (units == Units.IMPERIAL) celsius * 1.8 + 32 else celsius, unit(units))

    /** [text] in the person's units, as °C to two decimals (100.4 °F is 38 °C). */
    fun read(text: String, units: Units): Typed {
        val trimmed = text.trim().replace(',', '.')
        if (trimmed.isEmpty()) return Typed.Empty
        val v = trimmed.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: return Typed.Problem("Type a number, like ${if (units == Units.IMPERIAL) "98.6" else "37.0"}.")
        val imperial = units == Units.IMPERIAL
        val celsius = ((if (imperial) (v - 32) / 1.8 else v) * 100).roundToLong() / 100.0
        return when {
            celsius in MIN_C..MAX_C -> Typed.Ok(celsius)
            imperial && v in MIN_C..MAX_C -> Typed.Problem("That looks like °C. Your units are °F: ${one(v * 1.8 + 32)} °F is the same.")
            !imperial && v in 86.0..113.0 -> Typed.Problem("That looks like °F. Your units are °C: ${one((v - 32) / 1.8)} °C is the same.")
            imperial -> Typed.Problem("A body temperature is between 86 and 113 °F.")
            else -> Typed.Problem("A body temperature is between 30 and 45 °C.")
        }
    }

    /** When it was taken: [time] on [date] in [zone], never after [now] (a time later today was yesterday's). */
    fun at(date: LocalDate, time: LocalTime, zone: ZoneId, now: Long): Long {
        val at = date.atTime(time.withSecond(0).withNano(0)).atZone(zone).toInstant().toEpochMilli()
        return if (at > now) at - 24 * 3_600_000L else at
    }

    /** Whether + offers it: with Vitals on, or where the day feed says it helps (DayFeed.logTemperature). */
    fun offered(modules: Set<Module>, logTemperature: Boolean): Boolean = Module.VITALS in modules || logTemperature

    private fun one(v: Double) = String.format(Locale.US, "%.1f", v)
}
