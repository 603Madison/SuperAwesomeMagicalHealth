@file:OptIn(ExperimentalLayoutApi::class)

package com.health.app.ui.security

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.EnhancedEncryption
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.health.api.AccessHistory
import com.health.api.AccessEvent
import com.health.api.IdleSettings
import com.health.api.IdleSignOut
import com.health.api.SecurityOverview
import com.health.api.SignInSession
import com.health.app.Container
import com.health.app.attempt
import com.health.app.net.accessHistory
import com.health.app.net.idleSignOut
import com.health.app.net.addPasskey
import com.health.app.net.addPasskeyOptions
import com.health.app.net.confirmForPasskeys
import com.health.app.net.confirmPasskeyOptions
import com.health.app.net.confirmWithPasskey
import com.health.app.net.newRecoveryCodes
import com.health.app.net.passkeys
import com.health.app.net.removePasskey
import com.health.app.net.renamePasskey
import com.health.app.net.ownKey
import com.health.app.net.security
import com.health.app.net.setIdleSignOut
import com.health.app.net.signInSessions
import com.health.app.net.signOutOthers
import com.health.app.net.signOutSession
import com.health.app.net.turnOffTwoFactor
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.EmptyState
import com.health.app.ui.components.ErrorCard
import com.health.app.ui.components.Hint
import com.health.app.ui.components.InfoCard
import com.health.app.ui.components.Loading
import com.health.app.ui.components.Pill
import com.health.app.ui.components.appContainer
import com.health.app.ui.modules.ArrangeAction
import com.health.app.ui.modules.FeatureScreens
import com.health.app.ui.modules.Sections
import com.health.app.ui.modules.arrangedIn
import com.health.app.ui.theme.AppTheme
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

/*
 * You › Security: two-factor sign-in (set up, new recovery codes, turn off), who's signed in now
 * (sign one out, or everywhere else), the access history a day at a time with what's worth a look
 * highlighted, and signing out automatically, which on the phone is the app's own lock. Only ever
 * the person's own (never while viewing a share), arranged under android.security.
 */

data class SecurityState(
    val overview: SecurityOverview? = null,
    val sessions: List<SignInSession>? = null,
    val history: AccessHistory? = null,
    val idle: IdleSettings? = null,
    val loading: Boolean = true,
    val error: String? = null,
    /** What's being done now (a session's id, "codes", "off", "others", "idle"). */
    val busy: Set<String> = emptySet(),
    /** New recovery codes, shown this once. */
    val codes: List<String>? = null,
    /** Whether this phone has a screen lock, so the app can lock itself. */
    val canLock: Boolean = true,
    /** Your own key, where it stands (null until loaded, or where the server doesn't have it). */
    val ownKey: com.health.api.OwnKeyStatus? = null,
    /** This account's passkeys (null until loaded). */
    val passkeys: com.health.api.PasskeyList? = null,
    /** Whether this phone can make and use passkeys (Credential Manager); else the card is hidden. */
    val phonePasskeys: Boolean = false,
    /** Adding one: confirming it's you, then naming it (null: not adding). */
    val passkeyStep: PasskeyStep? = null,
)

enum class PasskeyStep { CONFIRM, NAME }

class SecurityActions(
    val back: () -> Unit = {},
    val retry: () -> Unit = {},
    val setUp: () -> Unit = {},
    val newCodes: (String) -> Unit = {},
    val turnOff: (password: String, code: String) -> Unit = { _, _ -> },
    val signOut: (SignInSession) -> Unit = {},
    val signOutOthers: () -> Unit = {},
    val moreHistory: () -> Unit = {},
    val setIdle: (IdleSignOut) -> Unit = {},
    val phoneSettings: () -> Unit = {},
    val codesDone: () -> Unit = {},
    /** Your own key's page. */
    val openKey: () -> Unit = {},
    val approveDevice: (String) -> Unit = {},
    val refuseDevice: (String) -> Unit = {},
    // Passkeys
    val addPasskey: () -> Unit = {},
    val confirmWithPassword: (password: String, code: String) -> Unit = { _, _ -> },
    val confirmWithPasskey: () -> Unit = {},
    val createPasskey: (name: String) -> Unit = {},
    val cancelPasskey: () -> Unit = {},
    val renamePasskey: (id: String, name: String) -> Unit = { _, _ -> },
    val removePasskey: (id: String) -> Unit = {},
)

class SecurityViewModel(private val c: Container) : ViewModel() {
    private val _state = MutableStateFlow(SecurityState())
    val state: StateFlow<SecurityState> = _state.asStateFlow()

    fun load(days: Int = _state.value.history?.days ?: 30) {
        if (c.viewing.value != null) return _state.update { it.copy(loading = false) }
        _state.update { it.copy(loading = it.overview == null, error = null, canLock = c.appLock.canAsk(), phonePasskeys = c.passkeys.available) }
        viewModelScope.launch {
            val overview = async { attempt { c.api.security() } }
            val passkeys = async { if (c.passkeys.available) attempt { c.api.passkeys() }.getOrNull() else null }
            val sessions = async { attempt { c.api.signInSessions() }.getOrNull() }
            val history = async { attempt { c.api.accessHistory(days) }.getOrNull() }
            val idle = async { attempt { c.api.idleSignOut() }.getOrNull() }
            val key = async { attempt { c.api.ownKey() }.getOrNull() }
            val o = overview.await()
            _state.update {
                it.copy(
                    overview = o.getOrNull() ?: it.overview,
                    sessions = sessions.await() ?: it.sessions,
                    history = history.await() ?: it.history,
                    idle = idle.await() ?: o.getOrNull()?.idle ?: it.idle,
                    passkeys = passkeys.await() ?: it.passkeys,
                    loading = false,
                    error = o.exceptionOrNull()?.message?.takeIf { _ -> it.overview == null },
                )
            }
            _state.value.idle?.let(c::idleChanged)
            key.await()?.let { s -> _state.update { it.copy(ownKey = s) }; c.ownKeyLoaded(s) }
        }
    }

    /** The key's status, changed elsewhere (its page, Today, a sync): this card follows. */
    fun followKey(status: com.health.api.OwnKeyStatus?) {
        if (status != null) _state.update { it.copy(ownKey = status) }
    }

    fun approveDevice(id: String) = act(id, "Approved") { _state.update { it.copy(ownKey = c.approveKeyDevice(id)) } }

    fun refuseDevice(id: String) = act(id, "Signed it out") { _state.update { it.copy(ownKey = c.refuseKeyDevice(id)) } }

    fun moreHistory() {
        val h = _state.value.history ?: return
        val next = SecurityText.moreDays(h.days, h.keptDays) ?: return
        act("history", null) { _state.update { s -> s.copy(history = c.api.accessHistory(next)) } }
    }

    fun newCodes(code: String) = act("codes", null) {
        val r = c.api.newRecoveryCodes(code.filter(Char::isDigit))
        _state.update { it.copy(codes = r.codes, overview = it.overview?.copy(twoFactor = r.status)) }
    }

    fun codesDone() = _state.update { it.copy(codes = null) }

    fun turnOff(password: String, code: String) = act("off", "Two-factor sign-in is off") {
        val status = c.api.turnOffTwoFactor(password, code.filter(Char::isDigit))
        _state.update { it.copy(overview = it.overview?.copy(twoFactor = status)) }
        c.twoFactorChanged(status)
    }

    fun signOut(s: SignInSession) = act(s.id, "Signed out ${s.device}") {
        c.api.signOutSession(s.id)
        _state.update { st -> st.copy(sessions = st.sessions?.filterNot { it.id == s.id }) }
    }

    fun signOutOthers() = act("others", null) {
        val n = c.api.signOutOthers().count
        c.tell(SecurityText.signedOutOthers(n))
        _state.update { st -> st.copy(sessions = st.sessions?.filter { it.current }) }
    }

    fun setIdle(choice: IdleSignOut) = act("idle", null) {
        val idle = c.api.setIdleSignOut(choice)
        _state.update { it.copy(idle = idle) }
        c.idleChanged(idle)
    }

    // ---- Passkeys

    /** Adding one: confirm it's you first, unless this sign-in did lately. */
    fun addPasskey() = _state.update {
        it.copy(passkeyStep = if (PasskeyWords.stillConfirmed(it.passkeys, System.currentTimeMillis())) PasskeyStep.NAME else PasskeyStep.CONFIRM)
    }

    fun cancelPasskey() = _state.update { it.copy(passkeyStep = null) }

    fun confirmWithPassword(password: String, code: String) = act("passkey", null) {
        val until = c.api.confirmForPasskeys(password, code.trim().ifBlank { null }).until
        _state.update { it.copy(passkeyStep = PasskeyStep.NAME, passkeys = it.passkeys?.copy(confirmedUntil = until)) }
    }

    fun confirmWithPasskey(activity: android.content.Context) = act("passkey", null) {
        val options = c.api.confirmPasskeyOptions()
        when (val answer = c.passkeys.get(activity, options.publicKey.toString())) {
            is com.health.app.net.PasskeyResult.Answer -> {
                val until = c.api.confirmWithPasskey(options.token, answer.json).until
                _state.update { it.copy(passkeyStep = PasskeyStep.NAME, passkeys = it.passkeys?.copy(confirmedUntil = until)) }
            }
            com.health.app.net.PasskeyResult.Cancelled -> Unit
            is com.health.app.net.PasskeyResult.Failed -> c.tell(answer.message)
        }
    }

    fun createPasskey(activity: android.content.Context, name: String) = act("passkey", null) {
        val options = try {
            c.api.addPasskeyOptions()
        } catch (e: com.health.app.net.ServerException) {
            // "It's you" ran out meanwhile: ask again.
            if (PasskeyWords.confirmFirst(e)) return@act _state.update { it.copy(passkeyStep = PasskeyStep.CONFIRM) }
            throw e
        }
        when (val answer = c.passkeys.create(activity, options.publicKey.toString())) {
            is com.health.app.net.PasskeyResult.Answer -> {
                val added = c.api.addPasskey(options.token, answer.json, name)
                _state.update { it.copy(passkeyStep = null, passkeys = c.api.passkeys()) }
                c.tell("Added \"${added.name}\"")
            }
            com.health.app.net.PasskeyResult.Cancelled -> Unit
            is com.health.app.net.PasskeyResult.Failed -> c.tell(answer.message)
        }
    }

    fun renamePasskey(id: String, name: String) = act(id, null) {
        val renamed = c.api.renamePasskey(id, name)
        _state.update { s -> s.copy(passkeys = s.passkeys?.copy(passkeys = s.passkeys.passkeys.map { if (it.id == id) renamed else it })) }
    }

    fun removePasskey(id: String) = act(id, PasskeyWords.REMOVED) {
        val list = c.api.removePasskey(id)
        _state.update { it.copy(passkeys = list) }
    }

    private fun act(key: String, done: String?, block: suspend () -> Unit) {
        if (key in _state.value.busy) return
        _state.update { it.copy(busy = it.busy + key) }
        viewModelScope.launch {
            attempt { block() }
                .onSuccess { done?.let(c::tell) }
                .onFailure { e -> c.tell(e.message ?: "Couldn't do that just now") }
            _state.update { it.copy(busy = it.busy - key) }
        }
    }
}

@Composable
fun SecurityRoute(onBack: () -> Unit, onOpen: (String) -> Unit) {
    val c = appContainer()
    val context = LocalContext.current
    val vm = viewModel { SecurityViewModel(c) }
    val state by vm.state.collectAsState()
    val revision by c.revision.collectAsState()
    // Two-factor turned on from its own page, or the lock's time changed: this page follows.
    val overview by c.security.collectAsState()
    LaunchedEffect(revision, overview?.twoFactor) { vm.load() }
    val ownKey by c.ownKey.collectAsState()
    LaunchedEffect(ownKey) { vm.followKey(ownKey) }
    val codes = state.codes
    if (codes != null) return RecoveryCodesPage(codes, onDone = vm::codesDone)
    SecurityScreen(
        state,
        SecurityActions(
            back = onBack, retry = { vm.load() }, setUp = { onOpen(SecurityText.SETUP_ROUTE) }, newCodes = vm::newCodes, turnOff = vm::turnOff,
            signOut = vm::signOut, signOutOthers = vm::signOutOthers, moreHistory = vm::moreHistory, setIdle = vm::setIdle,
            phoneSettings = { openSecuritySettings(context) }, codesDone = vm::codesDone,
            openKey = { onOpen(OwnKeyWords.ROUTE) }, approveDevice = vm::approveDevice, refuseDevice = vm::refuseDevice,
            addPasskey = vm::addPasskey, confirmWithPassword = vm::confirmWithPassword, confirmWithPasskey = { vm.confirmWithPasskey(context) },
            createPasskey = { vm.createPasskey(context, it) }, cancelPasskey = vm::cancelPasskey, renamePasskey = vm::renamePasskey, removePasskey = vm::removePasskey,
        ),
        zone = c.zone(),
    )
}

/** The page: its four parts in the person's order ([FeatureScreens.SECURITY]). */
@Composable
fun SecurityScreen(state: SecurityState, actions: SecurityActions, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()) {
    val readOnly = LocalReadOnly.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(actions.back, SecurityText.TITLE) {
            if (!readOnly && state.overview != null) ArrangeAction(FeatureScreens.SECURITY, SecurityText.TITLE, SecurityText.sections(state.ownKey, PasskeyWords.shown(state.phonePasskeys)))
        }
        if (readOnly) {
            EmptyState(Icons.Rounded.Lock, "Only for your own account", "Go back to your own data to see your security settings.")
            return@Column
        }
        val overview = state.overview
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                state.loading && overview == null -> Loading()
                overview == null -> ErrorCard(state.error ?: "Couldn't reach your server", actionLabel = "Try again", onAction = actions.retry)
                else -> Sections(arrangedIn(FeatureScreens.SECURITY, SecurityText.sections(state.ownKey, PasskeyWords.shown(state.phonePasskeys)))) { id ->
                    when (id) {
                        SecurityText.SECTION_TWO_FACTOR -> TwoFactorCard(overview, state, actions, now, zone)
                        SecurityText.SECTION_PASSKEYS -> PasskeysCard(state, actions, now, zone)
                        SecurityText.SECTION_OWN_KEY -> state.ownKey?.let { OwnKeyCard(it, state, actions, now, zone) }
                        SecurityText.SECTION_SESSIONS -> SessionsCard(state, actions, now, zone)
                        SecurityText.SECTION_HISTORY -> HistoryCard(state, actions, now, zone)
                        SecurityText.SECTION_IDLE -> IdleCard(state.idle ?: overview.idle, state, actions)
                    }
                }
            }
        }
    }
}

@Composable
private fun TwoFactorCard(overview: SecurityOverview, state: SecurityState, actions: SecurityActions, now: Long, zone: ZoneId) {
    val s = overview.twoFactor
    var newCodes by remember { mutableStateOf(false) }
    var turningOff by remember { mutableStateOf(false) }
    InfoCard(SecurityText.TWO_FACTOR, icon = Icons.Rounded.Key, status = if (s.enabled) "On" else if (s.available) "Off" else null) {
        Text(SecurityText.twoFactorLine(s, zone), style = MaterialTheme.typography.bodyMedium)
        listOfNotNull(
            SecurityText.resetPending(overview.resetPending, zone),
            SecurityText.passwordReset(overview.passwordResetAt, now, zone),
            SecurityText.clearedByAdmin(s, now, zone),
            SecurityText.passwordSetByAdmin(overview.passwordSetByAdminAt, now, zone),
        ).forEach {
            Spacer(Modifier.height(8.dp))
            Note(it)
        }
        if (SecurityText.fewCodes(s)) {
            Spacer(Modifier.height(6.dp))
            Hint("Running low: make new recovery codes so you're never locked out.")
        }
        if (s.available) {
            Spacer(Modifier.height(10.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!s.enabled) {
                    Button(onClick = actions.setUp) { Text("Set up") }
                } else {
                    FilledTonalButton(onClick = { newCodes = true }, enabled = "codes" !in state.busy) { Text("New recovery codes") }
                    if (!s.required) TextButton(onClick = { turningOff = true }, enabled = "off" !in state.busy) { Text("Turn off") }
                }
            }
            if (s.enabled && s.required) Hint("Your server asks for it, so it stays on.")
        }
    }
    if (newCodes) {
        CodeDialog(
            title = "New recovery codes",
            body = "Type the code your authenticator app shows now. Ten new codes replace the old ones.",
            confirm = "Make new codes",
            onDismiss = { newCodes = false },
        ) { code, _ -> newCodes = false; actions.newCodes(code) }
    }
    if (turningOff) {
        CodeDialog(
            title = "Turn off two-factor?",
            body = "Signing in will take only your password again. Type your password and a code from your app.",
            confirm = "Turn off",
            askPassword = true,
            danger = true,
            onDismiss = { turningOff = false },
        ) { code, password -> turningOff = false; actions.turnOff(password, code) }
    }
}

/** Asks for a code from the authenticator app (and the password, with [askPassword]). */
@Composable
private fun CodeDialog(
    title: String,
    body: String,
    confirm: String,
    askPassword: Boolean = false,
    danger: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: (code: String, password: String) -> Unit,
) {
    var code by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val ready = code.count(Char::isDigit) == 6 && (!askPassword || password.isNotEmpty())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(body)
                if (askPassword) {
                    OutlinedTextField(
                        password, { password = it }, label = { Text("Password") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    code, { code = it.filter(Char::isDigit).take(6) }, label = { Text("6-digit code") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(code, password) }, enabled = ready) {
                Text(confirm, color = if (danger && ready) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Your own key, in short: where it stands, devices asking for it (Approve or Not me), and its page. */
@Composable
private fun OwnKeyCard(status: com.health.api.OwnKeyStatus, state: SecurityState, actions: SecurityActions, now: Long, zone: ZoneId) {
    // Not for this account (a password account, the break-glass admin): only why, briefly.
    if (!status.available && status.state == com.health.api.OwnKeyState.OFF) {
        InfoCard(OwnKeyWords.TITLE, icon = Icons.Rounded.EnhancedEncryption) { Hint(status.unavailableReason ?: "Only for accounts that sign in through single sign-on.") }
        return
    }
    InfoCard(
        OwnKeyWords.TITLE, icon = Icons.Rounded.EnhancedEncryption, status = OwnKeyWords.pill(status),
        onOpen = actions.openKey, openLabel = OwnKeyWords.TITLE,
    ) {
        if (!status.unlocked) {
            Text(KeyLock.WAITING_TITLE, style = MaterialTheme.typography.titleSmall)
            Text(KeyLock.WAITING, style = MaterialTheme.typography.bodyMedium)
        } else {
            Text(OwnKeyWords.stateLine(status, zone), style = MaterialTheme.typography.bodyMedium)
        }
        if (status.devices.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(OwnKeyWords.DEVICES, style = MaterialTheme.typography.titleSmall)
            Hint(OwnKeyWords.APPROVE_HINT)
            status.devices.forEach { d ->
                KeyRequestRow(d, now, busy = d.id in state.busy, onApprove = { actions.approveDevice(d.id) }, onRefuse = { actions.refuseDevice(d.id) })
            }
        }
        if (status.state == com.health.api.OwnKeyState.OFF) {
            Spacer(Modifier.height(10.dp))
            FilledTonalButton(onClick = actions.openKey) { Text("Find out more") }
        }
    }
}

@Composable
private fun SessionsCard(state: SecurityState, actions: SecurityActions, now: Long, zone: ZoneId) {
    var confirming by remember { mutableStateOf(false) }
    val sessions = state.sessions?.let(SecurityText::sorted)
    InfoCard(SecurityText.SESSIONS, icon = Icons.Rounded.Devices, status = sessions?.size?.toString()) {
        if (sessions == null) {
            Hint("Couldn't load who's signed in just now.")
            return@InfoCard
        }
        sessions.forEachIndexed { i, s ->
            if (i > 0) HorizontalDivider(Modifier.padding(vertical = 2.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                    Text(SecurityText.sessionTitle(s), style = MaterialTheme.typography.titleSmall)
                    Text(SecurityText.sessionLine(s, now, zone), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (!s.current) {
                    TextButton(onClick = { actions.signOut(s) }, enabled = s.id !in state.busy) { Text("Sign out") }
                }
            }
        }
        if (sessions.count { !it.current } > 0) {
            Spacer(Modifier.height(6.dp))
            FilledTonalButton(onClick = { confirming = true }, enabled = "others" !in state.busy) { Text("Sign out everywhere else") }
        }
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Sign out everywhere else?") },
            text = { Text("Every other browser and app signed in as you is signed out. This phone stays signed in, and keys and links keep working.") },
            confirmButton = { TextButton(onClick = { confirming = false; actions.signOutOthers() }) { Text("Sign out") } },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun HistoryCard(state: SecurityState, actions: SecurityActions, now: Long, zone: ZoneId) {
    val history = state.history
    InfoCard(SecurityText.HISTORY, icon = Icons.Rounded.History) {
        if (history == null) {
            Hint("Couldn't load your history just now.")
            return@InfoCard
        }
        Hint(SecurityText.historyNote(history.events, history.days))
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val days = SecurityText.byDay(history.events, zone, today)
        if (days.isEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text("Nothing in the last ${history.days} days.", style = MaterialTheme.typography.bodyMedium)
        }
        days.forEach { day ->
            Spacer(Modifier.height(12.dp))
            Text(day.label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            day.events.forEach { e -> HistoryRow(e, zone, actions) }
        }
        SecurityText.moreDays(history.days, history.keptDays)?.let { next ->
            TextButton(onClick = actions.moreHistory, enabled = "history" !in state.busy, contentPadding = PaddingValues(horizontal = 0.dp)) {
                Text(if (next >= history.keptDays) "Show all ${history.keptDays} days" else "Show the last $next days")
            }
        }
    }
}

@Composable
private fun HistoryRow(e: AccessEvent, zone: ZoneId, actions: SecurityActions) {
    if (!e.attention) {
        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).semantics(mergeDescendants = true) {}) {
            Text(e.what, style = MaterialTheme.typography.bodyMedium)
            Text(SecurityText.eventLine(e, zone), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    // Worth a look: highlighted, in words as well as colour.
    Surface(color = AppTheme.status.warn.copy(alpha = 0.14f), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(Icons.Rounded.WarningAmber, null, tint = AppTheme.status.warn, modifier = Modifier.padding(top = 2.dp).size(18.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                    Text(e.what, style = MaterialTheme.typography.titleSmall)
                    Text(SecurityText.eventLine(e, zone), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(8.dp))
            Pill(SecurityText.WAS_IT_YOU, AppTheme.status.warn)
            Spacer(Modifier.height(4.dp))
            Text(SecurityText.IF_NOT, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun IdleCard(idle: IdleSettings, state: SecurityState, actions: SecurityActions) {
    InfoCard(SecurityText.IDLE, icon = Icons.Rounded.Timer) {
        Text(SecurityText.idleExplained(idle), style = MaterialTheme.typography.bodyMedium)
        SecurityText.adminNote(idle)?.let {
            Spacer(Modifier.height(6.dp))
            Hint(it)
        }
        if (!state.canLock && idle.effectiveMinutes != null) {
            Spacer(Modifier.height(8.dp))
            Note(SecurityText.NO_SCREEN_LOCK)
            TextButton(onClick = actions.phoneSettings, contentPadding = PaddingValues(horizontal = 0.dp)) { Text("Open security settings") }
        }
        Spacer(Modifier.height(6.dp))
        Column(Modifier.selectableGroup()) {
            idle.choices.forEach { choice ->
                Row(
                    Modifier.fillMaxWidth().selectable(selected = idle.choice == choice, enabled = "idle" !in state.busy, role = Role.RadioButton) { actions.setIdle(choice) }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = idle.choice == choice, onClick = null, modifier = Modifier.padding(end = 10.dp))
                    Text(choice.label, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}

/** A note worth noticing: an admin's change, or the phone without a screen lock. */
@Composable
private fun Note(text: String) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
    }
}
