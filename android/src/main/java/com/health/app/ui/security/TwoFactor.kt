@file:OptIn(ExperimentalLayoutApi::class)

package com.health.app.ui.security

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.health.api.TwoFactorSetup
import com.health.app.Container
import com.health.app.attempt
import com.health.app.net.ServerException
import com.health.app.net.confirmTwoFactor
import com.health.app.net.setUpTwoFactor
import com.health.app.ui.components.AppCard
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.Backdrop
import com.health.app.ui.components.ErrorCard
import com.health.app.ui.components.Hint
import com.health.app.ui.components.Loading
import com.health.app.ui.components.appContainer
import com.health.app.ui.modules.photos.SecureWindow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * Setting up two-factor sign-in, on a page of its own (You › Security, or before anything else when
 * the server asks for it): the new authenticator as a QR code drawn here (nothing leaves the phone
 * for it), its key to copy, or the authenticator app opened straight from its otpauth:// link; then
 * the app's first code, which turns it on; then the recovery codes, shown this once to copy or save.
 */

/** The QR code's squares, worked out here (zxing), so the secret never goes anywhere to be drawn. */
object Qr {
    /** Each row of [text]'s QR code, dark squares true, with no margin (the drawing adds one). */
    fun modules(text: String): List<BooleanArray> {
        val matrix = QRCodeWriter().encode(
            text, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
        )
        return (0 until matrix.height).map { y -> BooleanArray(matrix.width) { x -> matrix.get(x, y) } }
    }
}

object SetupText {
    const val TITLE = "Set up two-factor sign-in"
    const val REQUIRED = "Your server asks everyone who signs in with a password to use two-factor sign-in. Set it up to carry on: it takes a minute."
    const val STEP_ONE = "Add this server to an authenticator app, like Aegis, Google Authenticator or 1Password."
    const val OPEN = "Open in your authenticator app"
    const val SCAN = "Or scan this with the app on another device"
    const val KEY = "Or type this key into the app"
    const val STEP_TWO = "Then type the 6-digit code the app shows"
    const val NO_APP = "No authenticator app here opened it. Copy the key into yours, or scan the code from another device."
    const val ALREADY_ON = "Two-factor sign-in is already on."

    /** The key in groups of four, easier to type: "ABCD EFGH IJKL". */
    fun grouped(secret: String): String = secret.chunked(4).joinToString(" ")

    /** What a refused setup or code means here. */
    fun error(e: Throwable): String = when ((e as? ServerException)?.code) {
        409 -> ALREADY_ON
        else -> e.message ?: "Couldn't do that just now"
    }
}

/** Copies [text] to the clipboard, marked sensitive so the phone doesn't show it in its preview. */
fun copySensitive(context: Context, label: String, text: String) {
    val clip = ClipData.newPlainText(label, text).apply {
        description.extras = PersistableBundle().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            else putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
    attempt { context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip) }
}

/** Offers [text] to save somewhere (a password manager, notes, a file), through the share sheet. */
fun shareText(context: Context, title: String, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).putExtra(Intent.EXTRA_SUBJECT, title)
    attempt { context.startActivity(Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** The QR code, dark on white whatever the theme (as scanners expect), with a quiet margin. */
@Composable
fun QrCode(text: String, modifier: Modifier = Modifier) {
    val rows = remember(text) { attempt { Qr.modules(text) }.getOrDefault(emptyList()) }
    Box(modifier.aspectRatio(1f).background(Color.White, RoundedCornerShape(16.dp)).padding(14.dp).semantics { contentDescription = "QR code for your authenticator app" }) {
        Canvas(Modifier.fillMaxSize()) {
            val n = rows.size.takeIf { it > 0 } ?: return@Canvas
            val cell = size.minDimension / n
            rows.forEachIndexed { y, row ->
                row.forEachIndexed { x, dark ->
                    if (dark) drawRect(Color.Black, Offset(x * cell, y * cell), Size(cell + 0.5f, cell + 0.5f))
                }
            }
        }
    }
}

/** Where setting up stands. */
data class SetupState(
    val setup: TwoFactorSetup? = null,
    val loading: Boolean = true,
    val error: String? = null,
    val code: String = "",
    val busy: Boolean = false,
    /** What went wrong with the code last. */
    val codeError: String? = null,
    /** On now: the recovery codes, shown this once. */
    val codes: List<String>? = null,
    /** Where two-factor stands once it is on: the rest of the app hears of it when the codes are put away. */
    val status: com.health.api.TwoFactorStatus? = null,
)

class SetupActions(
    val retry: () -> Unit = {},
    val code: (String) -> Unit = {},
    val confirm: () -> Unit = {},
    val openApp: () -> Unit = {},
    val copyKey: () -> Unit = {},
    val copyCodes: () -> Unit = {},
    val saveCodes: () -> Unit = {},
    val done: () -> Unit = {},
)

class TwoFactorSetupViewModel(private val c: Container) : ViewModel() {
    private val _state = MutableStateFlow(SetupState())
    val state: StateFlow<SetupState> = _state.asStateFlow()

    init {
        start()
    }

    fun start() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            attempt { c.api.setUpTwoFactor() }
                .onSuccess { s -> _state.update { it.copy(setup = s, loading = false, code = "", codeError = null) } }
                .onFailure { e -> _state.update { it.copy(loading = false, error = SetupText.error(e)) } }
        }
    }

    fun code(code: String) = _state.update { it.copy(code = code.filter(Char::isDigit).take(6), codeError = null) }

    fun confirm() {
        val s = _state.value
        if (s.busy || s.code.length != 6) return
        // Past its 15 minutes: a new key, and the person starts again.
        if (s.setup != null && System.currentTimeMillis() >= s.setup.expiresAt) {
            _state.update { it.copy(codeError = "That took a while, so here's a new key. Add it again, then type its code.") }
            return start()
        }
        _state.update { it.copy(busy = true, codeError = null) }
        viewModelScope.launch {
            attempt { c.api.confirmTwoFactor(s.code) }
                .onSuccess { r ->
                    _state.update { it.copy(busy = false, codes = r.codes, status = r.status) }
                }
                .onFailure { e -> _state.update { it.copy(busy = false, code = "", codeError = SetupText.error(e)) } }
        }
    }
}

/**
 * The setup as a page: with [required], before anything else (no back arrow, and Sign out instead);
 * else from You › Security. [onDone] once the recovery codes are put away.
 */
@Composable
fun TwoFactorSetupRoute(onBack: (() -> Unit)?, onDone: () -> Unit, required: Boolean = false) {
    val c = appContainer()
    val context = LocalContext.current
    val vm = viewModel { TwoFactorSetupViewModel(c) }
    val state by vm.state.collectAsState()
    val settings by c.settings.collectAsState()
    val actions = SetupActions(
        retry = vm::start,
        code = vm::code,
        confirm = vm::confirm,
        openApp = {
            val uri = state.setup?.otpauthUri ?: return@SetupActions
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: ActivityNotFoundException) {
                c.tell(SetupText.NO_APP)
            }
        },
        copyKey = { state.setup?.let { copySensitive(context, "Two-factor key", it.secret); c.tell("Key copied") } },
        copyCodes = { state.codes?.let { copySensitive(context, "Recovery codes", SecurityText.codesNote(it, settings.server, settings.serverName)); c.tell("Recovery codes copied") } },
        saveCodes = { state.codes?.let { shareText(context, "Save your recovery codes", SecurityText.codesNote(it, settings.server, settings.serverName)) } },
        done = {
            state.status?.let(c::twoFactorChanged)
            onDone()
        },
    )
    if (required) {
        val scope = androidx.compose.runtime.rememberCoroutineScope()
        RequiredFrame(onSignOut = { scope.launch { c.signOut() } }) { TwoFactorSetupContent(state, actions, required = true) }
    } else {
        TwoFactorSetupScreen(state, actions, onBack)
    }
}

/** Setting up from You › Security: a page with its back arrow. */
@Composable
fun TwoFactorSetupScreen(state: SetupState, actions: SetupActions, onBack: (() -> Unit)?) {
    // With the codes showing, back is "I've saved them".
    androidx.activity.compose.BackHandler(enabled = state.codes != null, onBack = actions.done)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(bottom = 24.dp)) {
        BackBar(if (state.codes != null) actions.done else onBack, if (state.codes != null) SecurityText.CODES_TITLE else SetupText.TITLE)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TwoFactorSetupContent(state, actions)
        }
    }
}

/** Before anything else, when the server asks for two-factor: the setup on the sign-in's backdrop, with Sign out. */
@Composable
fun RequiredFrame(onSignOut: () -> Unit, content: @Composable () -> Unit) {
    Backdrop {
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(SetupText.TITLE, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
                content()
                TextButton(
                    onClick = onSignOut,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) { Text("Sign out") }
            }
        }
    }
}

/** The steps themselves: the new authenticator and its first code, then the recovery codes. */
@Composable
fun TwoFactorSetupContent(state: SetupState, actions: SetupActions, required: Boolean = false) {
    val setup = state.setup
    when {
        state.codes != null -> RecoveryCodesView(state.codes, actions.copyCodes, actions.saveCodes, actions.done)
        state.loading && setup == null -> Loading()
        setup == null -> ErrorCard(state.error ?: "Couldn't start setting it up", actionLabel = "Try again", onAction = actions.retry)
        else -> {
            // The key is a secret: kept out of screenshots and the recent-apps preview while it shows.
            SecureWindow("two-factor")
            if (required) AppCard { Text(SetupText.REQUIRED, style = MaterialTheme.typography.bodyMedium) }
            AppCard(padding = 20.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    StepLabel("1", SetupText.STEP_ONE)
                    Button(onClick = actions.openApp, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(18.dp))
                        Text(SetupText.OPEN, modifier = Modifier.padding(start = 8.dp))
                    }
                    Hint(SetupText.SCAN)
                    QrCode(setup.otpauthUri, Modifier.widthIn(max = 220.dp).fillMaxWidth())
                    Hint(SetupText.KEY)
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(SetupText.grouped(setup.secret), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                            TextButton(onClick = actions.copyKey) {
                                Icon(Icons.Rounded.ContentCopy, null, Modifier.size(16.dp))
                                Text("Copy", modifier = Modifier.padding(start = 6.dp))
                            }
                        }
                    }
                    Hint("${setup.issuer} · ${setup.accountName}")
                }
            }
            AppCard(padding = 20.dp) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    StepLabel("2", SetupText.STEP_TWO)
                    state.codeError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                    OutlinedTextField(
                        state.code, actions.code,
                        label = { Text("6-digit code") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { actions.confirm() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(onClick = actions.confirm, enabled = !state.busy && state.code.length == 6, modifier = Modifier.fillMaxWidth()) {
                        Text(if (state.busy) "Checking…" else "Turn it on")
                    }
                }
            }
        }
    }
}

@Composable
private fun StepLabel(n: String, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Surface(color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer, shape = RoundedCornerShape(50), modifier = Modifier.size(28.dp)) {
            Box(contentAlignment = Alignment.Center) { Text(n, style = MaterialTheme.typography.labelLarge) }
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 12.dp).weight(1f))
    }
}

/** The recovery codes, this once: copy them, save them through the share sheet, then Done. */
@Composable
fun RecoveryCodesView(codes: List<String>, onCopy: () -> Unit, onSave: () -> Unit, onDone: () -> Unit, heading: String = "Two-factor sign-in is on") {
    SecureWindow("recovery-codes")
    AppCard(padding = 20.dp) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(heading, style = MaterialTheme.typography.titleMedium)
            Text(SecurityText.CODES_WHY, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                FlowRow(
                    Modifier.padding(14.dp), maxItemsInEachRow = 2,
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    codes.forEach { code ->
                        Text(code, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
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
            Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text("I've saved them") }
        }
    }
}

/** Shows [codes] as a page of their own (new ones made from You › Security), back meaning done. */
@Composable
fun RecoveryCodesPage(codes: List<String>, onDone: () -> Unit) {
    val c = appContainer()
    val context = LocalContext.current
    val settings by c.settings.collectAsState()
    androidx.activity.compose.BackHandler(onBack = onDone)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(onDone, SecurityText.CODES_TITLE)
        Column(Modifier.padding(horizontal = 16.dp)) {
            RecoveryCodesView(
                codes,
                onCopy = { copySensitive(context, "Recovery codes", SecurityText.codesNote(codes, settings.server, settings.serverName)); c.tell("Recovery codes copied") },
                onSave = { shareText(context, "Save your recovery codes", SecurityText.codesNote(codes, settings.server, settings.serverName)) },
                onDone = onDone,
                heading = "New codes: the old ones no longer work",
            )
        }
    }
}
