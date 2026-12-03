package com.health.app.ui.signin

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Column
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
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.health.api.AuthConfig
import com.health.app.R
import com.health.app.net.ServerAddress
import com.health.app.net.ServerApi
import com.health.app.net.SignIn
import com.health.app.ui.components.AppCard
import com.health.app.ui.components.Backdrop
import com.health.app.ui.components.appContainer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** What signing in needs from the rest of the app (so it can be drawn on its own). */
class SignInActions(
    val checkServer: suspend (String) -> AuthConfig,
    /** Starts a browser sign-in and returns its pairing code, to show before the page opens. */
    val browserSignIn: (String) -> String,
    /** Opens the page for the sign-in just started. */
    val openBrowser: (String) -> Unit = {},
    /** Signs in with a password: done, or a code is needed (two-factor). */
    val passwordSignIn: suspend (server: String, username: String, password: String) -> SignIn.PasswordResult,
    /** The second step: the token the password gave, and the code (or a recovery code). */
    val codeSignIn: suspend (server: String, token: String, code: String, serverName: String) -> Unit = { _, _, _, _ -> },
    /** Signs in as whoever is signed in to SuperAwesomeMagicalOrchestrator on this phone. */
    val orchestratorSignIn: () -> Unit = {},
    /**
     * Signs in with one of the phone's passkeys (the username's, or any for the server): true when
     * done, false when cancelled. Null where the phone can't use them (Credential Manager), so none is offered.
     */
    val passkeySignIn: (suspend (server: String, username: String) -> Boolean)? = null,
)

@Composable
fun SignInRoute(finishing: Boolean, error: String?) {
    val c = appContainer()
    val settings by c.settings.collectAsState()
    val orchestrator by c.orchestratorSignIn.offer.collectAsState()
    // The phone's sheet for passkeys needs this screen's activity.
    val activity = androidx.compose.ui.platform.LocalContext.current
    // The orchestrator's page asking whether this app may sign in as them: yes, and the app asks again.
    val approval = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) c.orchestratorSignIn.approved(c.scope)
    }
    LaunchedEffect(Unit) {
        c.orchestratorSignIn.approvals.collect { page ->
            try {
                approval.launch(page)
            } catch (e: android.content.ActivityNotFoundException) {
                c.orchestratorSignIn.unavailable()
            }
        }
    }
    SignInScreen(
        initialServer = settings.server,
        finishing = finishing,
        error = error,
        actions = SignInActions(
            checkServer = { c.api.authConfig(it) },
            browserSignIn = { c.signIn.prepareBrowserSignIn(it) },
            openBrowser = { c.signIn.openBrowserSignIn(it) },
            passwordSignIn = { s, u, p -> c.signIn.signInWithPassword(s, u, p) },
            codeSignIn = { s, t, code, name -> c.signIn.signInWithCode(s, t, code, name) },
            orchestratorSignIn = { c.orchestratorSignIn.tapped(c.scope) },
            passkeySignIn = if (c.passkeys.available) { s, u -> c.signIn.signInWithPasskey(s, u.ifBlank { null }, c.passkeys, activity) } else null,
        ),
        orchestrator = orchestrator.label,
        orchestratorPlace = orchestrator.place,
    )
}

/** A password sign-in waiting for its code: the server, the step it gave, and the server's name. */
data class CodeStep(val server: String, val step: com.health.api.SecondStep, val serverName: String)

/** A calm note that a plain http address out on the internet isn't encrypted; signing in still works. */
@Composable
private fun UnencryptedNotice() {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.Top) {
            Icon(Icons.Rounded.LockOpen, null, Modifier.padding(top = 1.dp).size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(ServerAddress.WARNING, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** Sign-in: the server's address, then single sign-on in a browser tab, or a password. */
@Composable
fun SignInScreen(
    initialServer: String,
    finishing: Boolean,
    error: String?,
    actions: SignInActions,
    initialConfig: Pair<String, AuthConfig>? = null,
    /** "Continue as Maddie", when someone is signed in to SuperAwesomeMagicalOrchestrator on this phone. */
    orchestrator: String? = null,
    /** "at health.example.com": the server that button signs in to, when the person is being asked to agree to it. */
    orchestratorPlace: String? = null,
    /** The code step already asked for (screenshots). */
    initialCode: CodeStep? = null,
) {
    val scope = rememberCoroutineScope()
    var address by rememberSaveable { mutableStateOf(initialServer.removePrefix("https://")) }
    var config by remember { mutableStateOf(initialConfig) }
    var busy by remember { mutableStateOf(false) }
    var message by remember(error) { mutableStateOf(error) }
    var username by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    // The server asked for the passkey instead of the password (two-factor required, a passkey as the second factor).
    var passkeyNeeded by remember { mutableStateOf(false) }
    // The password was right and two-factor is on: the code step, until it's done, expires or is left.
    var codeStep by remember { mutableStateOf(initialCode) }
    var code by remember { mutableStateOf("") }
    var recovery by remember { mutableStateOf(false) }
    // A browser sign-in just started: its server and the pairing code to check on the page.
    var pairing by remember { mutableStateOf<Pair<String, String>?>(null) }
    pairing?.let { (server, code) ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pairing = null },
            title = { Text("Your code: $code") },
            text = { Text("The sign-in page will show the same code. Only allow it there if they match.") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    pairing = null
                    actions.openBrowser(server)
                }) { Text("Open the sign-in page") }
            },
            dismissButton = { androidx.compose.material3.TextButton(onClick = { pairing = null }) { Text("Cancel") } },
        )
    }

    fun check() {
        val server = ServerApi.normalize(address)
        if (server == null) {
            message = "That isn't a web address"
            return
        }
        busy = true
        message = null
        scope.launch {
            try {
                config = server to actions.checkServer(server)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                message = "Couldn't reach a SuperAwesomeMagicalHealth server there (${e.message ?: e.javaClass.simpleName})"
            }
            busy = false
        }
    }

    fun signInWithPassword(server: String) {
        busy = true
        message = null
        scope.launch {
            try {
                val result = actions.passwordSignIn(server, username.trim(), password)
                if (result is SignIn.PasswordResult.CodeNeeded) {
                    codeStep = CodeStep(server, result.step, result.serverName)
                    code = ""
                    recovery = false
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                passkeyNeeded = com.health.app.ui.security.PasskeyWords.passkeyNeeded(e)
                message = e.message ?: "Couldn't sign in"
            }
            busy = false
        }
    }

    fun signInWithPasskey(server: String) {
        val go = actions.passkeySignIn ?: return
        busy = true
        message = null
        scope.launch {
            try {
                go(server, username.trim())
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                message = e.message ?: com.health.app.ui.security.PasskeyWords.DIDNT_WORK
            }
            busy = false
        }
    }

    fun backToPassword(why: String?) {
        codeStep = null
        code = ""
        password = ""
        message = why
    }

    fun signInWithCode(step: CodeStep) {
        if (SecondStepLogic.expired(step.step, System.currentTimeMillis())) return backToPassword(SecondStepLogic.EXPIRED)
        busy = true
        message = null
        scope.launch {
            try {
                actions.codeSignIn(step.server, step.step.token, SecondStepLogic.clean(code, recovery), step.serverName)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                when (SecondStepLogic.outcome(e)) {
                    SecondStepLogic.Outcome.START_AGAIN -> backToPassword(SecondStepLogic.message(e))
                    else -> {
                        code = ""
                        message = SecondStepLogic.message(e)
                    }
                }
            }
            busy = false
        }
    }

    Backdrop {
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 460.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // The launcher icon is adaptive (painterResource can't draw those): its parts, drawn here.
                // The tile is the layers' middle two thirds (as a launcher shows it), its corners as the web icon's.
                Box(Modifier.size(84.dp).clip(RoundedCornerShape(19.dp))) {
                    Image(painterResource(R.drawable.ic_launcher_background), null, Modifier.fillMaxSize().scale(1.5f))
                    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.fillMaxSize().scale(1.5f))
                }
                Text(
                    config?.second?.serverName ?: "SuperAwesomeMagicalHealth",
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Text(
                    if (config == null) "Sign in to your server to see your sleep, activity and food, and to bring in your ring and watch."
                    else "Sign in to keep going",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                AppCard(padding = 20.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        val step = codeStep
                        message?.takeIf { step == null }?.let {
                            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                        }
                        val current = config
                        // Above the usual ways: one tap, as whoever is signed in to the orchestrator here.
                        if (orchestrator != null && !finishing && step == null) {
                            Button(onClick = actions.orchestratorSignIn, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(18.dp))
                                Column(Modifier.padding(start = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(orchestrator, textAlign = TextAlign.Center)
                                    orchestratorPlace?.let { Text(it, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center) }
                                }
                            }
                            Text("or", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        when {
                            step != null && !finishing -> CodeForm(
                                code = code, onCode = { code = it }, recovery = recovery, onRecovery = { recovery = it; code = "" },
                                canRecover = SecondStepLogic.takesRecovery(step.step), busy = busy, message = message,
                                onSubmit = { signInWithCode(step) }, onBack = { backToPassword(null) },
                            )
                            finishing -> {
                                CircularProgressIndicator()
                                Text("Finishing signing in…")
                            }
                            current == null -> {
                                OutlinedTextField(
                                    address, { address = it },
                                    label = { Text("Server address") },
                                    placeholder = { Text("health.example.com") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                                    keyboardActions = KeyboardActions(onGo = { if (!busy && address.isNotBlank()) check() }),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Button(enabled = !busy && address.isNotBlank(), onClick = ::check, modifier = Modifier.fillMaxWidth()) {
                                    Text(if (busy) "Checking…" else "Continue")
                                }
                            }
                            else -> {
                                val (server, auth) = current
                                if (ServerAddress.unencrypted(server)) UnencryptedNotice()
                                auth.oidc?.let { oidc ->
                                    Button(onClick = { pairing = server to actions.browserSignIn(server) }, modifier = Modifier.fillMaxWidth()) {
                                        Icon(Icons.AutoMirrored.Rounded.Login, null, Modifier.size(18.dp))
                                        Text(oidc.label, modifier = Modifier.padding(start = 8.dp))
                                    }
                                }
                                if (auth.localLogin || showPassword || auth.oidc == null) {
                                    OutlinedTextField(
                                        username, { username = it },
                                        label = { Text("Username") },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    OutlinedTextField(
                                        password, { password = it },
                                        label = { Text("Password") },
                                        singleLine = true,
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                                        keyboardActions = KeyboardActions(onDone = { if (!busy && username.isNotBlank() && password.isNotEmpty()) signInWithPassword(server) }),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    val enabled = !busy && username.isNotBlank() && password.isNotEmpty()
                                    if (auth.oidc != null) {
                                        FilledTonalButton(enabled = enabled, onClick = { signInWithPassword(server) }, modifier = Modifier.fillMaxWidth()) {
                                            Text(if (busy) "Signing in…" else "Sign in with password")
                                        }
                                    } else if (passkeyNeeded) {
                                        FilledTonalButton(enabled = enabled, onClick = { signInWithPassword(server) }, modifier = Modifier.fillMaxWidth()) {
                                            Text(if (busy) "Signing in…" else "Sign in")
                                        }
                                    } else {
                                        Button(enabled = enabled, onClick = { signInWithPassword(server) }, modifier = Modifier.fillMaxWidth()) {
                                            Text(if (busy) "Signing in…" else "Sign in")
                                        }
                                    }
                                    // A passkey in place of the password and the code, where the server and this phone both can.
                                    if (actions.passkeySignIn != null && com.health.app.ui.security.PasskeyWords.offered(auth, phoneCan = true)) {
                                        val passkeyColors = if (passkeyNeeded) ButtonDefaults.buttonColors() else ButtonDefaults.textButtonColors()
                                        Button(
                                            enabled = !busy, onClick = { signInWithPasskey(server) }, colors = passkeyColors,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Icon(Icons.Rounded.Fingerprint, null, Modifier.size(18.dp))
                                            Text(com.health.app.ui.security.PasskeyWords.SIGN_IN, modifier = Modifier.padding(start = 8.dp))
                                        }
                                    }
                                } else {
                                    TextButton(onClick = { showPassword = true }) {
                                        Icon(Icons.Rounded.Key, null, Modifier.size(16.dp))
                                        Text("Sign in with a password (admins)", modifier = Modifier.padding(start = 6.dp))
                                    }
                                }
                                TextButton(
                                    onClick = { config = null },
                                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                                ) { Text("Use another server") }
                            }
                        }
                    }
                }
                config?.second?.let {
                    Text("Server ${it.version}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
