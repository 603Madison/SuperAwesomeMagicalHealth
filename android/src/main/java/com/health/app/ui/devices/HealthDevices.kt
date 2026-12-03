package com.health.app.ui.devices

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.SignalCellularAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.health.api.GlucoseUnit
import com.health.api.Units
import com.health.app.devices.vitals.FoundMonitor
import com.health.app.devices.vitals.MonitorKind
import com.health.app.devices.vitals.MonitorScanner
import com.health.app.devices.vitals.MonitorText
import com.health.app.devices.vitals.PairedMonitor
import com.health.app.devices.vitals.ScaleUser
import com.health.app.devices.vitals.VitalsConduit
import com.health.app.sync.ConduitStatus
import com.health.app.ui.Format
import com.health.app.ui.components.AppCard
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.CardItem
import com.health.app.ui.components.EmptyState
import com.health.app.ui.components.ErrorCard
import com.health.app.ui.components.Hint
import com.health.app.ui.components.InfoCard
import com.health.app.ui.components.SectionTitle
import com.health.app.ui.components.appContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import kotlin.random.Random

/*
 * Standard Bluetooth health devices on the Devices page (under You): blood pressure monitors,
 * glucose meters, scales, thermometers and pulse oximeters, read by the app itself. One card lists
 * them; "Add a device" finds any of them nearby; each has a page of its own.
 */

fun monitorIcon(kind: MonitorKind): ImageVector = DeviceKinds.icon(kind.device)

/** What the Devices page shows of the standard health devices, and what it can do. */
class HealthDevicesUi(
    val devices: List<PairedMonitor> = emptyList(),
    val units: Units = Units.METRIC,
    val glucoseUnit: GlucoseUnit = GlucoseUnit.MMOL_L,
    val add: () -> Unit = {},
    val open: (String) -> Unit = {},
    val sync: () -> Unit = {},
)

/** How a device's last reading reads in a line: "128/82 mmHg, pulse 66 · 2 hours ago". */
internal fun lastLine(m: PairedMonitor, units: Units, glucoseUnit: GlucoseUnit, now: Long): String? =
    m.last?.let { last -> MonitorText.value(last.reading, units, glucoseUnit == GlucoseUnit.MG_DL) + " · " + Format.ago(last.reading.at, now) }

/** The Devices page's card: the paired devices (each opens its page), how the last sync went, and Add a device. */
@Composable
internal fun HealthDevicesCard(
    devices: List<PairedMonitor>,
    status: ConduitStatus?,
    running: Boolean,
    units: Units,
    glucoseUnit: GlucoseUnit,
    now: Long,
    onAdd: () -> Unit,
    onOpen: (String) -> Unit,
    onSync: () -> Unit,
) {
    AppCard(padding = 0.dp) {
        Column(Modifier.padding(16.dp)) {
            SourceHeader(DeviceKinds.icon(com.health.api.DeviceKind.BP_MONITOR), "Health devices", "Blood pressure, glucose, scales, thermometers, pulse oximeters")
            if (devices.isEmpty()) {
                Spacer(Modifier.height(10.dp))
                Hint("Anything that uses Bluetooth's standard health profiles pairs straight with this phone: Omron and A&D cuffs, Contour, Accu-Chek and CareSens meters, and many scales, thermometers and fingertip oximeters. No other app or account.")
            }
        }
        devices.forEachIndexed { i, m ->
            if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = "Open ${m.name}") { onOpen(m.address) }.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(monitorIcon(m.kind), null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(m.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        lastLine(m, units, glucoseUnit, now)
                            ?: listOfNotNull(m.kind.label.takeIf { it != m.name }, "no readings yet", m.battery?.let { "$it% battery" }).joinToString(" · ").replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
                    )
                }
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Column(Modifier.padding(16.dp)) {
            if (devices.isNotEmpty() && (status != null || running)) {
                StatusLine(status, running, now)
                Spacer(Modifier.height(12.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onAdd) { Text("Add a device") }
                if (devices.isNotEmpty()) OutlinedButton(onClick = onSync, enabled = !running) { Text("Get readings") }
            }
            if (devices.isNotEmpty()) Hint("Readings come in by themselves when a device wakes after one. They wait in the device's memory if the phone is away.", Modifier.padding(top = 8.dp))
        }
    }
}

// ---- Add a device ----

/** A friendlier first name than a device's own ("BLESmart_0000021F" is a blood pressure monitor). */
internal fun suggestedName(found: FoundMonitor): String =
    if (Regex("""(?i).*([_-][0-9a-f]{4,}|^[0-9a-f:]{8,})$""").matches(found.name) || found.name.isBlank()) found.kind.label else found.name

/** Where pairing is: choosing ([found] picked), under way, or failed with [error]. */
data class Pairing(val found: FoundMonitor, val busy: Boolean = false, val error: String? = null)

@Composable
fun AddDeviceRoute(onBack: () -> Unit, onPaired: (String) -> Unit) {
    val c = appContainer()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var found by remember { mutableStateOf<List<FoundMonitor>>(emptyList()) }
    var searching by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var round by remember { mutableIntStateOf(0) }
    var pairing by remember { mutableStateOf<Pairing?>(null) }
    val paired by c.monitors.monitors.collectAsState()
    LaunchedEffect(round) {
        searching = true
        error = null
        try {
            withTimeoutOrNull(30_000) {
                MonitorScanner.scan(context).collect { m -> found = (found.filterNot { it.address == m.address } + m).sortedByDescending { it.rssi } }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "Couldn't look for devices"
        }
        searching = false
    }
    AddDeviceScreen(
        found.filter { f -> paired.none { it.address == f.address } }, searching, error, pairing,
        onBack = { if (pairing != null && pairing?.busy != true) pairing = null else onBack() },
        onSearchAgain = { round++ },
        onPick = { pairing = Pairing(it) },
        onCancel = { pairing = null },
        onPair = { name, scale ->
            val chosen = pairing?.found ?: return@AddDeviceScreen
            pairing = Pairing(chosen, busy = true)
            scope.launch {
                try {
                    val device = c.vitalsMonitors.pair(chosen, name, scale)
                    c.syncNow(VitalsConduit.ID)
                    c.tell("Paired ${device.name}")
                    onPaired(device.address)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    pairing = Pairing(chosen, error = e.message ?: "Couldn't pair it")
                }
            }
        },
    )
}

@Composable
fun AddDeviceScreen(
    found: List<FoundMonitor>,
    searching: Boolean,
    error: String?,
    pairing: Pairing?,
    onBack: () -> Unit,
    onSearchAgain: () -> Unit,
    onPick: (FoundMonitor) -> Unit,
    onCancel: () -> Unit = {},
    onPair: (String, ScaleUser?) -> Unit = { _, _ -> },
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(onBack, "Add a device")
        if (pairing != null) {
            PairStep(pairing, onCancel, onPair)
            return@Column
        }
        Hint(
            "Blood pressure monitors, glucose meters, scales, thermometers and pulse oximeters that use Bluetooth's standard health profiles. Most only show up for a minute after a reading: take a reading now to pair it.",
            Modifier.padding(horizontal = 20.dp),
        )
        error?.let { ErrorCard(it, Modifier.padding(16.dp)) }
        SectionTitle(if (searching) "Looking…" else "Found", trailing = { if (searching) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) })
        if (found.isEmpty() && !searching) {
            EmptyState(DeviceKinds.icon(com.health.api.DeviceKind.BP_MONITOR), "Nothing found yet", "Take a reading now (step on the scale, test, or put the oximeter on a finger), then look again.") {
                FilledTonalButton(onClick = onSearchAgain) { Text("Look again") }
            }
        }
        found.forEachIndexed { i, m ->
            CardItem(i, found.size) {
                Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Pair ${m.name}") { onPick(m) }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    KindBadge(m.kind)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(m.kind.label, style = MaterialTheme.typography.bodyLarge)
                        Text(m.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Icon(Icons.Rounded.SignalCellularAlt, "Signal ${m.rssi} dBm", tint = if (m.rssi > -70) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        if (found.isNotEmpty() && !searching) {
            Spacer(Modifier.height(12.dp))
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                FilledTonalButton(onClick = onSearchAgain) { Text("Look again") }
            }
        }
        SectionTitle("What works")
        AppCard(Modifier.padding(horizontal = 16.dp)) {
            MonitorKind.entries.forEach { k ->
                Row(Modifier.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(monitorIcon(k), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(k.label, style = MaterialTheme.typography.bodyMedium)
                        Text(k.wakeHint + " to pair it.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Hint("Devices that only talk to their own app and account (Withings' newer ones, Fitbit, some Garmin features) don't use these profiles. Bring those in through Health Connect.", Modifier.padding(top = 8.dp))
        }
    }
}

@Composable
private fun KindBadge(kind: MonitorKind) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(40.dp)) {
        Box(contentAlignment = Alignment.Center) { Icon(monitorIcon(kind), null, tint = MaterialTheme.colorScheme.onPrimaryContainer) }
    }
}

/** Naming the device (and, for a scale, which person on it this is), then pairing. */
@Composable
private fun PairStep(pairing: Pairing, onCancel: () -> Unit, onPair: (String, ScaleUser?) -> Unit) {
    val found = pairing.found
    var name by remember(found.address) { mutableStateOf(suggestedName(found)) }
    var newPlace by remember(found.address) { mutableStateOf(true) }
    var place by remember(found.address) { mutableStateOf("1") }
    var code by remember(found.address) { mutableStateOf("") }
    val newCode = remember(found.address) { Random.nextInt(0, 10_000) }
    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                KindBadge(found.kind)
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(found.kind.label, style = MaterialTheme.typography.titleMedium)
                    Text(found.name, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") }, modifier = Modifier.fillMaxWidth(), enabled = !pairing.busy)
            if (found.kind == MonitorKind.SCALE) {
                Spacer(Modifier.height(12.dp))
                Text("If several people share the scale", style = MaterialTheme.typography.titleSmall)
                Hint("Scales that keep people apart ask who's stepping on. Scales that don't just send each weighing here.")
                Choice("Give me a place on it", newPlace, !pairing.busy) { newPlace = true }
                Choice("I have a place on it already", !newPlace, !pairing.busy) { newPlace = false }
                if (!newPlace) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(place, { place = it.filter(Char::isDigit).take(3) }, singleLine = true, label = { Text("Your number") }, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                        OutlinedTextField(code, { code = it.filter(Char::isDigit).take(4) }, singleLine = true, label = { Text("Your code") }, modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                    }
                }
            }
        }
        pairing.error?.let { ErrorCard("$it", actionLabel = null) }
        if (pairing.busy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text("Pairing… If your phone asks to pair, say yes; some devices show a PIN to type in.", style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            Hint("${found.kind.wakeHint}: it has to be awake to pair.")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val scale = when {
                    found.kind != MonitorKind.SCALE -> null
                    newPlace -> ScaleUser(null, newCode)
                    else -> place.toIntOrNull()?.let { ScaleUser(it, code.toIntOrNull() ?: 0) }
                }
                FilledTonalButton(onClick = { onPair(name, scale) }, enabled = name.isNotBlank() && (found.kind != MonitorKind.SCALE || newPlace || (scale != null && code.length == 4))) { Text("Pair") }
                TextButton(onClick = onCancel) { Text("Back to the list") }
            }
        }
    }
}

@Composable
private fun Choice(text: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick).padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

// ---- A device's page ----

class HealthDeviceActions(
    val sync: () -> Unit = {},
    val rename: (String) -> Unit = {},
    val forget: () -> Unit = {},
)

@Composable
fun HealthDeviceRoute(address: String, onBack: () -> Unit) {
    val c = appContainer()
    val monitors by c.monitors.monitors.collectAsState()
    val statuses by c.syncStore.statuses.collectAsState()
    val running by c.sync.running.collectAsState()
    val profile by c.profile.collectAsState()
    val monitor = monitors.firstOrNull { it.address == address }
    LaunchedEffect(monitor == null) { if (monitor == null) onBack() }
    monitor ?: return
    HealthDeviceScreen(
        monitor, statuses[VitalsConduit.ID], running == VitalsConduit.ID, profile?.units ?: Units.METRIC,
        profile?.vitalsTargets?.glucoseUnit ?: GlucoseUnit.MMOL_L, System.currentTimeMillis(), c.zone(),
        onBack,
        HealthDeviceActions(
            sync = {
                c.vitalsMonitors.askAll()
                c.syncNow(VitalsConduit.ID)
            },
            rename = { c.monitors.rename(address, it) },
            forget = {
                c.vitalsMonitors.forget(address)
                c.tell("Forgot ${monitor.name}")
            },
        ),
    )
}

@Composable
fun HealthDeviceScreen(
    monitor: PairedMonitor,
    status: ConduitStatus?,
    running: Boolean,
    units: Units,
    glucoseUnit: GlucoseUnit,
    now: Long,
    zone: ZoneId,
    onBack: () -> Unit,
    actions: HealthDeviceActions,
) {
    var renaming by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(onBack, monitor.name, monitor.kind.label)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            InfoCard("Last reading", icon = monitorIcon(monitor.kind)) {
                val last = monitor.last
                if (last == null) {
                    Hint("Nothing yet. ${monitor.kind.wakeHint}: it comes in here, and goes to your server.")
                } else {
                    Text(MonitorText.value(last.reading, units, glucoseUnit == GlucoseUnit.MG_DL), style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "${Format.ago(last.reading.at, now).replaceFirstChar { it.uppercase() }}, at ${Format.timeOfDay(last.reading.at, zone)}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (last.reading.notes.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text("The ${monitor.kind.noun} noticed: ${last.reading.notes.joinToString(", ")}.", style = MaterialTheme.typography.bodyMedium)
                    }
                    if (last.reading.bloodPressure?.irregularPulse == true) {
                        Hint("An irregular pulse now and then is common. If it keeps showing, mention it to your clinician.", Modifier.padding(top = 4.dp))
                    }
                }
            }
            InfoCard("This ${monitor.kind.noun}", icon = monitorIcon(monitor.kind)) {
                val rows = listOfNotNull(
                    monitor.battery?.let { "Battery" to "$it%" },
                    monitor.model?.let { "Model" to it },
                    monitor.userIndex?.let { "Your number on it" to "$it" },
                    monitor.lastContactAt?.let { "Last reached" to Format.ago(it, now) },
                    "Bluetooth address" to monitor.address,
                )
                rows.forEach { (k, v) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(k, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                        Text(v, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                if (status != null || running) {
                    Spacer(Modifier.height(8.dp))
                    StatusLine(status, running, now)
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = actions.sync, enabled = !running) { Text("Get readings") }
                    OutlinedButton(onClick = { renaming = true }) { Text("Rename") }
                    TextButton(onClick = { forgetting = true }) { Text("Forget", color = MaterialTheme.colorScheme.error) }
                }
                Hint("${monitor.kind.wakeHint}, then tap Get readings, or leave it: readings come in by themselves when it wakes nearby.", Modifier.padding(top = 8.dp))
            }
        }
    }
    if (renaming) {
        var name by remember { mutableStateOf(monitor.name) }
        AlertDialog(
            onDismissRequest = { renaming = false },
            title = { Text("Rename") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") }) },
            confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { actions.rename(name); renaming = false }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { renaming = false }) { Text("Cancel") } },
        )
    }
    if (forgetting) {
        AlertDialog(
            onDismissRequest = { forgetting = false },
            title = { Text("Forget ${monitor.name}?") },
            text = { Text("This phone stops listening for it. Its readings already sent stay on your server (Devices › On your server can delete them). To unpair it completely, remove it in your phone's Bluetooth settings too.") },
            confirmButton = { TextButton(onClick = { forgetting = false; actions.forget() }) { Text("Forget", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { forgetting = false }) { Text("Cancel") } },
        )
    }
}
