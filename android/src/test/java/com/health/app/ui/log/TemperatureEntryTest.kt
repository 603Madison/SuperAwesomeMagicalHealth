package com.health.app.ui.log

import com.health.api.ApiJson
import com.health.api.Layouts
import com.health.api.MeasurementInput
import com.health.api.Metric
import com.health.api.Module
import com.health.api.QuickAction
import com.health.api.ScreenLayout
import com.health.api.TimelineKind
import com.health.api.Units
import com.health.app.ui.today.QuickActions
import com.health.app.ui.today.TodayLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

/**
 * + › Temperature: what's typed read back to °C in either unit, the other scale pointed out, when
 * it was taken, when + offers it, and what waits in the outbox.
 */
class TemperatureEntryTest {
    init {
        Locale.setDefault(Locale.US)
    }

    private val zone = ZoneId.of("America/New_York")

    @Test
    fun `typed in the person's units, kept in Celsius`() {
        assertEquals(TemperatureEntry.Typed.Ok(38.0), TemperatureEntry.read("100.4", Units.IMPERIAL))
        assertEquals(TemperatureEntry.Typed.Ok(37.0), TemperatureEntry.read("98,6", Units.IMPERIAL))
        assertEquals(TemperatureEntry.Typed.Ok(37.2), TemperatureEntry.read(" 37.2 ", Units.METRIC))
        assertEquals(TemperatureEntry.Typed.Empty, TemperatureEntry.read("  ", Units.METRIC))
        assertEquals("°F", TemperatureEntry.unit(Units.IMPERIAL))
        assertEquals("°C", TemperatureEntry.unit(Units.METRIC))
        assertEquals("100.4 °F", TemperatureEntry.shown(38.0, Units.IMPERIAL))
        assertEquals("38.0 °C", TemperatureEntry.shown(38.0, Units.METRIC))
    }

    @Test
    fun `the other scale is pointed out, never guessed`() {
        val f = TemperatureEntry.read("98.6", Units.METRIC) as TemperatureEntry.Typed.Problem
        assertEquals("That looks like °F. Your units are °C: 37.0 °C is the same.", f.message)
        val c = TemperatureEntry.read("37", Units.IMPERIAL) as TemperatureEntry.Typed.Problem
        assertEquals("That looks like °C. Your units are °F: 98.6 °F is the same.", c.message)
        assertTrue((TemperatureEntry.read("20", Units.METRIC) as TemperatureEntry.Typed.Problem).message.contains("between 30 and 45 °C"))
        assertTrue((TemperatureEntry.read("120", Units.IMPERIAL) as TemperatureEntry.Typed.Problem).message.contains("between 86 and 113 °F"))
        assertTrue(TemperatureEntry.read("warm", Units.METRIC) is TemperatureEntry.Typed.Problem)
        // The edges the server keeps.
        assertEquals(TemperatureEntry.Typed.Ok(30.0), TemperatureEntry.read("30", Units.METRIC))
        assertEquals(TemperatureEntry.Typed.Ok(45.0), TemperatureEntry.read("45", Units.METRIC))
    }

    @Test
    fun `taken now unless changed, and a time later than now was yesterday`() {
        val today = LocalDate.of(2026, 12, 4)
        val now = today.atTime(9, 41, 30).atZone(zone).toInstant().toEpochMilli()
        assertEquals(today.atTime(9, 41).atZone(zone).toInstant().toEpochMilli(), TemperatureEntry.at(today, LocalTime.of(9, 41, 30), zone, now))
        assertEquals(today.atTime(7, 15).atZone(zone).toInstant().toEpochMilli(), TemperatureEntry.at(today, LocalTime.of(7, 15), zone, now))
        assertEquals(today.minusDays(1).atTime(23, 0).atZone(zone).toInstant().toEpochMilli(), TemperatureEntry.at(today, LocalTime.of(23, 0), zone, now))
    }

    @Test
    fun `plus offers it with Vitals, or where the day feed says it helps`() {
        assertTrue(QuickAction.TEMPERATURE in TodayLayout.quickActions(setOf(Module.VITALS)))
        assertFalse(QuickAction.TEMPERATURE in TodayLayout.quickActions(Module.DEFAULT))
        assertTrue(QuickAction.TEMPERATURE in TodayLayout.quickActions(Module.DEFAULT, temperature = true))
        // Nothing else changes: with none on, still check in and meditate only.
        assertEquals(listOf(QuickAction.CHECK_IN, QuickAction.MEDITATE), TodayLayout.quickActions(emptySet()))
        // A new id at the end: saved arrangements keep theirs, and it goes after the one before it.
        assertEquals(QuickAction.TEMPERATURE, QuickAction.entries.last())
        assertEquals("TEMPERATURE", QuickAction.TEMPERATURE.name)
        val saved = ScreenLayout(order = listOf("ILL", "FOOD", "WEIGHT"))
        val grid = TodayLayout.grid(TodayLayout.quickActions(Module.DEFAULT + Module.SYMPTOMS, temperature = true), saved)
        assertEquals(listOf(QuickAction.ILL, QuickAction.TEMPERATURE, QuickAction.FOOD), grid.take(3))
        assertEquals(Layouts.QUICK, "today.quick")
        assertEquals("Temperature", QuickActions.short(QuickAction.TEMPERATURE, Units.IMPERIAL))
        assertEquals("Log a temperature", QuickActions.spoken(QuickAction.TEMPERATURE, Units.IMPERIAL))
    }

    @Test
    fun `waits in the outbox as body temperature in Celsius, shown in the person's units`() {
        val at = LocalDate.of(2026, 12, 4).atTime(9, 41).atZone(zone).toInstant().toEpochMilli()
        val queued = Queued.measurement(MeasurementInput(Metric.BODY_TEMPERATURE, 38.0, at), Units.IMPERIAL, zone)
        assertEquals("POST" to "/api/measurements", queued.method to queued.path)
        assertEquals(MeasurementInput(Metric.BODY_TEMPERATURE, 38.0, at), ApiJson.decodeFromString(MeasurementInput.serializer(), queued.body!!))
        assertEquals(TimelineKind.MEASUREMENT, queued.kind)
        assertEquals("Body temperature" to "100.4 °F", queued.title to queued.detail)
        assertEquals("2026-12-04", queued.date)
    }
}
