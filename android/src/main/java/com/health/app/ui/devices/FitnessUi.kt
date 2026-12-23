package com.health.app.ui.devices

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DirectionsBike
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.health.api.WorkoutType
import com.health.app.devices.fitness.FitnessLive
import com.health.app.devices.fitness.FitnessRecording
import com.health.app.devices.fitness.FitnessScanner
import com.health.app.devices.fitness.FitnessText
import com.health.app.devices.fitness.FoundSensor
import com.health.app.devices.fitness.PairedSensor
import com.health.app.devices.fitness.SensorKind
import com.health.app.ui.Format
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.CardItem
import com.health.app.ui.components.EmptyState
import com.health.app.ui.components.ErrorCard
import com.health.app.ui.components.Hint
import com.health.app.ui.components.InfoCard
import com.health.app.ui.components.SectionTitle
import com.health.app.ui.components.appContainer
import com.health.app.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId

/** The workouts each kind of sensor can record, its usual one first. */
internal fun workoutsFor(kind: SensorKind): List<WorkoutType> = when (kind) {
    SensorKind.CYCLING -> listOf(WorkoutType.CYCLE)
    SensorKind.RUNNING -> listOf(WorkoutType.RUN, WorkoutType.WALK, WorkoutType.HIKE)
    SensorKind.MACHINE -> listOf(WorkoutType.CYCLE, WorkoutType.RUN, WorkoutType.WALK, WorkoutType.ROW, WorkoutType.ELLIPTICAL)
}

/**
 * Bike speed and cadence sensors, running sensors and fitness machines (any using Bluetooth's
 * standard profiles), read by the app itself: pick the workout, press Record, and it's added to
 * Activity with its distance when you stop.
 */
@Composable
internal fun FitnessCard(
    sensors: List<PairedSensor>,
    recording: FitnessRecording?,
    live: FitnessLive,
    imperial: Boolean,
    zone: ZoneId,
    onFind: () -> Unit,
    onRecord: (PairedSensor, WorkoutType) -> Unit,
    onStop: () -> Unit,
    onForget: (PairedSensor) -> Unit,
) {
    InfoCard(null) {
        SourceHeader(Icons.AutoMirrored.Rounded.DirectionsBike, "Bike, running and gym sensors", "Speed and cadence sensors, foot pods, smart trainers, treadmills and rowers")
        Spacer(Modifier.height(10.dp))
        if (sensors.isEmpty()) {
            Hint("Record rides, runs and gym sessions with their distance, speed and cadence. The app reads the sensor directly: no other app or account.")
            Spacer(Modifier.height(12.dp))
            FilledTonalButton(onClick = onFind) { Text("Add a sensor") }
            return@InfoCard
        }
        if (recording != null) {
            val s = recording.session
            val sensor = sensors.firstOrNull { it.address == recording.address }
            Text("${s.type.label} · ${FitnessText.distance(s.distanceM, imperial)}", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!live.connected) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("Looking for ${sensor?.name ?: "your sensor"}…" + (live.problem?.let { " ($it)" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(FitnessText.live(s, imperial), style = MaterialTheme.typography.bodyMedium)
                }
            }
            Spacer(Modifier.height(4.dp))
            Text("Recording since ${Format.timeOfDay(s.since, zone)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(12.dp))
            FilledTonalButton(onClick = onStop) {
                Icon(Icons.Rounded.Stop, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Stop and save")
            }
            return@InfoCard
        }
        sensors.forEachIndexed { i, sensor ->
            if (i > 0) HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            var type by remember(sensor.address) { mutableStateOf(sensor.kind.workout) }
            Text(sensor.name, style = MaterialTheme.typography.titleSmall)
            Text(
                listOfNotNull(sensor.kind.label, sensor.battery?.let { "$it% battery" }).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val choices = workoutsFor(sensor.kind)
            if (choices.size > 1) {
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    choices.forEach { t -> FilterChip(selected = type == t, onClick = { type = t }, label = { Text(t.label) }) }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { onRecord(sensor, type) }) {
                    Icon(Icons.Rounded.FiberManualRecord, null, tint = AppTheme.data.heart, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Record")
                }
                OutlinedButton(onClick = { onForget(sensor) }) { Text("Forget") }
            }
        }
        Spacer(Modifier.height(4.dp))
        TextButton(onClick = onFind) { Text("Add another sensor") }
    }
}

/** Looking for a fitness sensor nearby: tap it to add it, then Record on the Devices page. */
@Composable
fun FitnessPairRoute(onDone: () -> Unit) {
    val c = appContainer()
    val context = LocalContext.current
    var found by remember { mutableStateOf<List<FoundSensor>>(emptyList()) }
    var searching by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var round by remember { mutableIntStateOf(0) }
    LaunchedEffect(round) {
        searching = true
        error = null
        try {
            withTimeoutOrNull(20_000) {
                FitnessScanner.scan(context).collect { s -> found = (found.filterNot { it.address == s.address } + s).sortedByDescending { it.rssi } }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Couldn't look for sensors"
        }
        searching = false
    }
    FitnessPairScreen(found, searching, error, onBack = onDone, onSearchAgain = { round++ }) { s ->
        c.fitnessStore.pair(PairedSensor(s.address, s.name, s.kind))
        c.tell("Added ${s.name}. Press Record when you start.")
        onDone()
    }
}

@Composable
fun FitnessPairScreen(found: List<FoundSensor>, searching: Boolean, error: String?, onBack: () -> Unit, onSearchAgain: () -> Unit, onPick: (FoundSensor) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(onBack, "Add a sensor")
        Hint(
            "Wake it first: spin the wheel or pedals, take a few steps with a foot pod, or start the machine. If its own app is open, close it: a sensor often talks to one app at a time.",
            Modifier.padding(horizontal = 20.dp),
        )
        error?.let { ErrorCard(it, Modifier.padding(16.dp)) }
        SectionTitle(if (searching) "Looking…" else "Found", trailing = { if (searching) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) })
        if (found.isEmpty() && !searching) {
            EmptyState(Icons.AutoMirrored.Rounded.DirectionsBike, "No sensors found", "Check that Bluetooth is on and the sensor is awake, then look again.") {
                FilledTonalButton(onClick = onSearchAgain) { Text("Look again") }
            }
        }
        found.forEachIndexed { i, s ->
            CardItem(i, found.size) {
                Row(Modifier.fillMaxWidth().clickable { onPick(s) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(DeviceKinds.icon(if (s.kind == SensorKind.MACHINE) com.health.api.DeviceKind.FITNESS_MACHINE else com.health.api.DeviceKind.FITNESS_SENSOR), null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(s.name, style = MaterialTheme.typography.bodyLarge)
                        Text(s.kind.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Rounded.SignalCellularAlt, "Signal ${s.rssi} dBm", tint = if (s.rssi > -70) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (found.isNotEmpty() && !searching) {
            Spacer(Modifier.height(12.dp))
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                FilledTonalButton(onClick = onSearchAgain) { Text("Look again") }
            }
        }
    }
}
