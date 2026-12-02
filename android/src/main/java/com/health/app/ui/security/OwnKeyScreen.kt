@file:OptIn(ExperimentalLayoutApi::class)

package com.health.app.ui.security

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.HourglassEmpty
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.EnhancedEncryption
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.health.api.OwnKeySetup
import com.health.api.OwnKeyState
import com.health.api.OwnKeyStatus
import com.health.app.Container
import com.health.app.attempt
import com.health.app.net.ServerException
import com.health.app.net.confirmOwnKey
import com.health.app.net.ownKey
import com.health.app.net.startOwnKey
import com.health.app.net.turnOffOwnKey
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.components.AppCard
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.EmptyState
import com.health.app.ui.components.ErrorCard
import com.health.app.ui.components.Hint
import com.health.app.ui.components.InfoCard
import com.health.app.ui.components.Loading
import com.health.app.ui.components.appContainer
import com.health.app.ui.modules.ArrangeAction
import com.health.app.ui.modules.FeatureScreens
import com.health.app.ui.modules.Sections
import com.health.app.ui.modules.arrangedIn
import com.health.app.ui.modules.photos.SecureWindow
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.ZoneId

/*
 * You › Security › Your own key: where it stands (with how far re-sealing has got while it turns
 * on or off), devices waiting for it, background work waiting for a device, and what it covers.
 * Turning it on reads the trade-offs first, then shows the recovery key once (Copy, marked
 * sensitive; Save, through the share sheet; the window kept out of screenshots) and asks for two
 * of its groups back. Only ever the person's own, arranged under android.ownKey.
 */

data class KeyPageState(
    val status: OwnKeyStatus? = null,
    val loading: Boolean = true,
    val error: String? = null,
    /** What's being done now ("start", "confirm", "off", a device's id). */
    val busy: Set<String> = emptySet(),
    /** A new key or recovery key, not saved yet: shown this once. */
    val setup: OwnKeySetup? = null,
    /** Past "I've saved it": typing two groups back. */
    val confirming: Boolean = false,
    /** What's typed for each group asked for, in order. */
    val typed: List<String> = emptyList(),
    val confirmError: String? = null,
)

class KeyPageActions(
    val back: () -> Unit = {},
    val retry: () -> Unit = {},
    val start: () -> Unit = {},
    val saved: () -> Unit = {},
    val type: (Int, String) -> Unit = { _, _ -> },
    val confirm: () -> Unit = {},
    /** Back from showing the key: nothing was saved. */
    val cancel: () -> Unit = {},
    /** Back from typing the groups: the key again. */
    val showAgain: () -> Unit = {},
    val copy: () -> Unit = {},
    val save: () -> Unit = {},
    val turnOff: () -> Unit = {},
    val approve: (String) -> Unit = {},
    val refuse: (String) -> Unit = {},
)

class OwnKeyViewModel(private val c: Container) : ViewModel() {
    private val _state = MutableStateFlow(KeyPageState(status = c.ownKey.value, loading = c.ownKey.value == null))
    val state: StateFlow<KeyPageState> = _state.asStateFlow()
    private var polling: Job? = null

    fun load() {
        if (c.viewing.value != null) return _state.update { it.copy(loading = false) }
        _state.update { it.copy(loading = it.status == null, error = null) }
        viewModelScope.launch {
            attempt { c.api.ownKey() }
                .onSuccess { s -> loaded(s) }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message.takeIf { _ -> it.status == null }) } }
        }
    }

    /** The key's status, from here or elsewhere (approved from Today, after a sync): the page follows. */
    fun follow(status: OwnKeyStatus?) {
        if (status != null && status != _state.value.status) _state.update { it.copy(status = status, loading = false) }
        poll()
    }

    private fun loaded(s: OwnKeyStatus) {
        _state.update { it.copy(status = s, loading = false, error = null) }
        c.ownKeyLoaded(s)
        poll()
    }

    /** While it turns on or off, how far it's got, every few seconds. */
    private fun poll() {
        val moving = _state.value.status?.state.let { it == OwnKeyState.TURNING_ON || it == OwnKeyState.TURNING_OFF }
        if (!moving) {
            polling?.cancel()
            polling = null
            return
        }
        if (polling?.isActive == true) return
        polling = viewModelScope.launch {
            delay(POLL_MS)
            polling = null
            attempt { c.api.ownKey() }.onSuccess(::loaded)
        }
    }

    fun start() = act("start") {
        val setup = c.api.startOwnKey()
        _state.update { it.copy(setup = setup, confirming = false, typed = List(setup.confirmGroups.size) { "" }, confirmError = null) }
    }

    fun saved() = _state.update { it.copy(confirming = true, confirmError = null) }

    fun showAgain() = _state.update { it.copy(confirming = false, confirmError = null) }

    fun cancel() = _state.update { it.copy(setup = null, confirming = false, typed = emptyList(), confirmError = null) }

    fun type(i: Int, text: String) = _state.update { s ->
        s.copy(typed = s.typed.mapIndexed { j, t -> if (j == i) text.filter { it.isLetterOrDigit() }.take(4).uppercase() else t }, confirmError = null)
    }

    fun confirm() {
        val s = _state.value
        val setup = s.setup ?: return
        if ("confirm" in s.busy || !OwnKeyWords.confirmReady(s.typed, setup.confirmGroups.size)) return
        // Past its 15 minutes: a new one, and the person saves that instead.
        if (System.currentTimeMillis() >= setup.expiresAt) {
            act("start") {
                val fresh = c.api.startOwnKey()
                _state.update { it.copy(setup = fresh, confirming = false, typed = List(fresh.confirmGroups.size) { "" }, confirmError = OwnKeyWords.EXPIRED) }
            }
            return
        }
        // A slip is caught here, before anything's sent.
        if (!OwnKeyWords.matches(setup.recoveryKey, setup.confirmGroups, s.typed)) {
            _state.update { it.copy(confirmError = OwnKeyWords.WRONG_GROUPS) }
            return
        }
        _state.update { it.copy(busy = it.busy + "confirm", confirmError = null) }
        viewModelScope.launch {
            attempt { c.api.confirmOwnKey(setup.setupId, s.typed.map(OwnKeyWords::typedGroup)) }
                .onSuccess { status ->
                    _state.update { it.copy(setup = null, confirming = false, typed = emptyList(), busy = it.busy - "confirm") }
                    loaded(status)
                    c.tell(if (setup.newRecoveryKey) "Your new recovery key is saved" else "Your own key is turning on")
                }
                .onFailure { e ->
                    val wrong = (e as? ServerException)?.code == 400
                    _state.update { it.copy(busy = it.busy - "confirm", confirmError = if (wrong) OwnKeyWords.WRONG_GROUPS else e.message ?: "Couldn't do that just now") }
                }
        }
    }

    fun turnOff() = act("off") {
        loaded(c.api.turnOffOwnKey())
        c.tell("Your own key is turning off")
    }

    fun approve(id: String) = act(id) { loaded(c.approveKeyDevice(id)); c.tell("Approved") }

    fun refuse(id: String) = act(id) { loaded(c.refuseKeyDevice(id)); c.tell("Signed it out") }

    private fun act(key: String, block: suspend () -> Unit) {
        if (key in _state.value.busy) return
        _state.update { it.copy(busy = it.busy + key) }
        viewModelScope.launch {
            attempt { block() }.onFailure { e -> c.tell(e.message ?: "Couldn't do that just now") }
            _state.update { it.copy(busy = it.busy - key) }
        }
    }

    companion object {
        const val POLL_MS = 3_000L
    }
}

@Composable
fun OwnKeyRoute(onBack: () -> Unit) {
    val c = appContainer()
    val context = LocalContext.current
    val vm = viewModel { OwnKeyViewModel(c) }
    val state by vm.state.collectAsState()
    val settings by c.settings.collectAsState()
    val shared by c.ownKey.collectAsState()
    LaunchedEffect(Unit) { vm.load() }
    LaunchedEffect(shared) { vm.follow(shared) }
    val note = { state.setup?.let { OwnKeyWords.recoveryNote(it.recoveryKey, settings.server, settings.serverName) } }
    CompositionLocalProvider(LocalUnlocker provides c.unlocker) {
        OwnKeyScreen(
            state,
            KeyPageActions(
                back = onBack, retry = vm::load, start = vm::start, saved = vm::saved, type = vm::type, confirm = vm::confirm,
                cancel = vm::cancel, showAgain = vm::showAgain,
                copy = { note()?.let { copySensitive(context, "Recovery key", it); c.tell("Recovery key copied") } },
                save = { note()?.let { shareText(context, "Save your recovery key", it) } },
                turnOff = vm::turnOff, approve = vm::approve, refuse = vm::refuse,
            ),
            zone = c.zone(),
        )
    }
}

/** The page: showing the recovery key or typing it back while there's a setup, else its parts in the person's order. */
@Composable
fun OwnKeyScreen(state: KeyPageState, actions: KeyPageActions, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()) {
    val setup = state.setup
    if (setup != null) return RecoverySteps(setup, state, actions)
    val readOnly = LocalReadOnly.current
    val status = state.status
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(actions.back, OwnKeyWords.TITLE) {
            if (!readOnly && status != null) ArrangeAction(FeatureScreens.OWN_KEY, OwnKeyWords.TITLE, OwnKeyWords.sections(status))
        }
        if (readOnly) {
            EmptyState(Icons.Rounded.Lock, "Only for your own account", "Go back to your own data to see your key.")
            return@Column
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                state.loading && status == null -> Loading()
                status == null -> ErrorCard(state.error ?: "Couldn't reach your server", actionLabel = "Try again", onAction = actions.retry)
                else -> {
                    // This sign-in waits for the key: that first, with the recovery key's entry.
                    if (!status.unlocked) LockedCard(KeyLock.Kind.SELF, title = KeyLock.WAITING_TITLE, body = KeyLock.WAITING, entryOpen = true)
                    Sections(arrangedIn(FeatureScreens.OWN_KEY, OwnKeyWords.sections(status))) { id ->
                        when (id) {
                            OwnKeyWords.SECTION_STATUS -> StatusCard(status, state, actions, zone)
                            OwnKeyWords.SECTION_DEVICES -> DevicesCard(status, state, actions, now)
                            OwnKeyWords.SECTION_WAITING -> WaitingCard(status, now, zone)
                            OwnKeyWords.SECTION_COVERS -> CoversCard(status)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusCard(status: OwnKeyStatus, state: KeyPageState, actions: KeyPageActions, zone: ZoneId) {
    var turningOff by remember { mutableStateOf(false) }
    InfoCard(OwnKeyWords.TITLE, icon = Icons.Rounded.EnhancedEncryption, status = OwnKeyWords.pill(status)) {
        Text(OwnKeyWords.stateLine(status, zone), style = MaterialTheme.typography.bodyMedium)
        if (status.state == OwnKeyState.TURNING_ON || status.state == OwnKeyState.TURNING_OFF) {
            Spacer(Modifier.height(10.dp))
            val fraction = OwnKeyWords.fraction(status.progress)
            if (fraction != null) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.height(6.dp))
            Hint(OwnKeyWords.progressLine(status.progress) + ". You can keep using the app meanwhile.")
        }
        OwnKeyWords.recoveryKeyLine(status, zone)?.let {
            Spacer(Modifier.height(6.dp))
            Hint(it)
        }
        if (status.state == OwnKeyState.OFF && status.available) {
            Spacer(Modifier.height(12.dp))
            Text("Before you turn it on", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            OwnKeyWords.tradeOffs(null).forEach { Bullet(it) }
            Spacer(Modifier.height(10.dp))
            Button(onClick = actions.start, enabled = "start" !in state.busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if ("start" in state.busy) "Starting…" else "Turn it on")
            }
        }
        if (status.state == OwnKeyState.ON && status.unlocked) {
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FilledTonalButton(onClick = actions.start, enabled = "start" !in state.busy) { Text("New recovery key") }
                TextButton(onClick = { turningOff = true }, enabled = "off" !in state.busy) { Text("Turn off") }
            }
        }
    }
    if (turningOff) {
        AlertDialog(
            onDismissRequest = { turningOff = false },
            title = { Text(OwnKeyWords.OFF_TITLE) },
            text = { Text(OwnKeyWords.OFF_BODY) },
            confirmButton = { TextButton(onClick = { turningOff = false; actions.turnOff() }) { Text("Turn off", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { turningOff = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Bullet(text: String) {
    Row(Modifier.padding(vertical = 3.dp)) {
        Text("•", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(16.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun DevicesCard(status: OwnKeyStatus, state: KeyPageState, actions: KeyPageActions, now: Long) {
    InfoCard(OwnKeyWords.DEVICES, icon = Icons.Rounded.Devices, status = status.devices.size.toString()) {
        Hint(OwnKeyWords.APPROVE_HINT)
        status.devices.forEach { d ->
            KeyRequestRow(d, now, busy = d.id in state.busy, onApprove = { actions.approve(d.id) }, onRefuse = { actions.refuse(d.id) })
        }
    }
}

@Composable
private fun WaitingCard(status: OwnKeyStatus, now: Long, zone: ZoneId) {
    InfoCard(OwnKeyWords.WAITING_WORK, icon = Icons.Rounded.HourglassEmpty) {
        OwnKeyWords.waitingLine(status, now, zone)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
        Spacer(Modifier.height(4.dp))
        Hint(OwnKeyWords.waitingNote(status.cacheHours))
    }
}

@Composable
private fun CoversCard(status: OwnKeyStatus) {
    InfoCard(OwnKeyWords.COVERS, icon = Icons.Rounded.Shield) {
        Text(status.covers, style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(8.dp))
        Hint(status.notCovered)
    }
}

/** The recovery key, shown once, then two of its groups typed back. */
@Composable
private fun RecoverySteps(setup: OwnKeySetup, state: KeyPageState, actions: KeyPageActions) {
    val back = if (state.confirming) actions.showAgain else actions.cancel
    androidx.activity.compose.BackHandler(onBack = back)
    // The key is a secret: kept out of screenshots and the recent-apps preview while it shows.
    SecureWindow("own-key")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(bottom = 24.dp)) {
        BackBar(back, if (state.confirming) OwnKeyWords.CONFIRM_TITLE else OwnKeyWords.RECOVERY_TITLE)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (state.confirming) ConfirmGroups(setup, state, actions)
            else RecoveryKeyView(setup, state.confirmError, actions.copy, actions.save, actions.saved)
        }
    }
}

/** The recovery key in its eight numbered groups: Copy, Save, then "I've saved it". */
@Composable
fun RecoveryKeyView(setup: OwnKeySetup, note: String?, onCopy: () -> Unit, onSave: () -> Unit, onSaved: () -> Unit) {
    AppCard(padding = 20.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(if (setup.newRecoveryKey) "Your new recovery key" else "Save your recovery key", style = MaterialTheme.typography.titleMedium)
            Text(
                if (setup.newRecoveryKey) OwnKeyWords.NEW_RECOVERY_WHY else OwnKeyWords.RECOVERY_WHY,
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            note?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                FlowRow(
                    Modifier.padding(14.dp), maxItemsInEachRow = 2,
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OwnKeyWords.groups(setup.recoveryKey).forEachIndexed { i, g ->
                        Row(Modifier.weight(1f).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(18.dp))
                            Text(g, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = onCopy, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.ContentCopy, null, Modifier.size(16.dp))
                    Text("Copy", modifier = Modifier.padding(start = 6.dp))
                }
                FilledTonalButton(onClick = onSave, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.IosShare, null, Modifier.size(16.dp))
                    Text("Save", modifier = Modifier.padding(start = 6.dp))
                }
            }
            Button(onClick = onSaved, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("I've saved it") }
        }
    }
}

/** Two groups typed back, to show the key was kept, then it's saved. */
@Composable
private fun ConfirmGroups(setup: OwnKeySetup, state: KeyPageState, actions: KeyPageActions) {
    val ready = OwnKeyWords.confirmReady(state.typed, setup.confirmGroups.size) && "confirm" !in state.busy
    AppCard(padding = 20.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(OwnKeyWords.confirmAsk(setup.confirmGroups), style = MaterialTheme.typography.bodyMedium)
            setup.confirmGroups.forEachIndexed { i, n ->
                OutlinedTextField(
                    state.typed.getOrElse(i) { "" }, { actions.type(i, it) },
                    label = { Text(OwnKeyWords.groupLabel(n)) },
                    singleLine = true,
                    isError = state.confirmError != null,
                    textStyle = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            state.confirmError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            Button(onClick = actions.confirm, enabled = ready, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(
                    when {
                        "confirm" in state.busy -> "Checking…"
                        setup.newRecoveryKey -> "Use this recovery key"
                        else -> "Turn it on"
                    },
                )
            }
            TextButton(onClick = actions.showAgain, modifier = Modifier.heightIn(min = 48.dp)) { Text("Show the key again") }
        }
    }
}
