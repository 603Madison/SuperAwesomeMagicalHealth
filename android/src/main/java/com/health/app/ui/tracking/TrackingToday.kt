package com.health.app.ui.tracking

import com.health.api.BloodPressure
import com.health.api.Drink
import com.health.api.DrinkKind
import com.health.api.GlucoseReading
import com.health.api.GlucoseUnit
import com.health.api.HabitStatus
import com.health.api.HabitTick
import com.health.api.SymptomEntry
import com.health.app.Container
import com.health.app.attempt
import com.health.app.net.deleteDrink
import com.health.app.net.tickHabit
import com.health.app.net.updateDrink
import kotlinx.coroutines.launch
import com.health.app.ui.log.Queued

/** What Today's tracking cards can do, as callbacks (so they can be drawn with sample data). */
class TrackingTodayActions(
    /** The person's glucose unit (from their targets), for showing and logging readings. */
    val glucoseUnit: GlucoseUnit = GlucoseUnit.MMOL_L,
    val logBloodPressure: (BloodPressure) -> Unit = {},
    val logGlucose: (GlucoseReading) -> Unit = {},
    val tickHabit: (HabitStatus, Int) -> Unit = { _, _ -> },
    val logSymptom: (SymptomEntry) -> Unit = {},
    val quickDrink: (DrinkKind) -> Unit = {},
    val saveDrink: (Drink) -> Unit = {},
    val deleteDrink: (String) -> Unit = {},
) {
    companion object {
        /** The real thing: each call goes to the server, then Today (and the rest) reload. */
        fun of(c: Container, glucoseUnit: GlucoseUnit = GlucoseUnit.MMOL_L): TrackingTodayActions {
            fun act(message: String?, block: suspend () -> Unit) {
                c.scope.launch {
                    attempt { block() }
                        .onSuccess { message?.let(c::tell); c.dataChanged() }
                        .onFailure { c.tell(it.message ?: "That didn't work") }
                }
            }
            return TrackingTodayActions(
                glucoseUnit = glucoseUnit,
                // Logging new things waits on the phone with no connection (Container.queue); changing one already sent goes straight.
                logBloodPressure = { bp -> c.queue(Queued.bloodPressure(bp, c.zone()), "Blood pressure saved") },
                logGlucose = { g -> c.queue(Queued.glucose(g, glucoseUnit, c.zone()), "Glucose saved") },
                tickHabit = { s, n ->
                    c.queue(Queued.habit(s.habit.id!!, s.habit.name, HabitTick(s.date, n.coerceAtLeast(0)), c.zone()), if (n >= s.habit.perDay && !s.done) "Nice: ${s.habit.name} done" else null)
                },
                logSymptom = { e -> c.queue(Queued.symptom(e, c.zone()), "${e.symptom.replaceFirstChar { it.uppercase() }} logged") },
                quickDrink = { kind -> c.queue(Queued.drink(quickDrink(kind), c.settings.value.units, c.zone()), "${kind.label} logged") },
                saveDrink = { d -> if (d.id == null) c.queue(Queued.drink(d, c.settings.value.units, c.zone()), "Saved") else act("Saved") { c.ui.updateDrink(d) } },
                deleteDrink = { id -> act(null) { c.ui.deleteDrink(id) } },
            )
        }
    }
}
