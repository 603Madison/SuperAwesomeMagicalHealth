package com.health.app.ui.security

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.health.api.Passkey
import com.health.api.PasskeyText
import com.health.app.ui.components.Hint
import com.health.app.ui.components.InfoCard
import java.time.ZoneId

/**
 * You › Security › Passkeys, as on the web: each passkey (rename, remove), and adding one with the
 * phone's Credential Manager after confirming it's you. Shown only where the phone can use them.
 */
@Composable
fun PasskeysCard(state: SecurityState, actions: SecurityActions, now: Long, zone: ZoneId) {
    val list = state.passkeys
    var renaming by remember { mutableStateOf<Passkey?>(null) }
    var removing by remember { mutableStateOf<Passkey?>(null) }
    InfoCard(PasskeyWords.TITLE, icon = Icons.Rounded.Fingerprint, status = list?.passkeys?.size?.takeIf { it > 0 }?.toString()) {
        when {
            list == null -> Hint("Couldn't load your passkeys just now.")
            !list.available -> Hint(list.why ?: PasskeyText.SSO)
            else -> {
                Text(PasskeyWords.ABOUT, style = MaterialTheme.typography.bodyMedium)
                list.passkeys.forEachIndexed { i, p ->
                    if (i > 0) HorizontalDivider(Modifier.padding(vertical = 2.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                            Text(p.name, style = MaterialTheme.typography.titleSmall)
                            Text(PasskeyWords.line(p, now, zone), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { renaming = p }, enabled = p.id !in state.busy) { Icon(Icons.Rounded.Edit, "Rename ${p.name}") }
                        IconButton(onClick = { removing = p }, enabled = p.id !in state.busy) { Icon(Icons.Rounded.Delete, "Remove ${p.name}") }
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (list.passkeys.isEmpty()) {
                    Button(onClick = actions.addPasskey, enabled = "passkey" !in state.busy) { Text("Add a passkey") }
                } else {
                    FilledTonalButton(onClick = actions.addPasskey, enabled = "passkey" !in state.busy) { Text("Add a passkey") }
                    Spacer(Modifier.height(6.dp))
                    Hint(PasskeyWords.PASSWORD_STILL)
                }
            }
        }
    }
    when (state.passkeyStep) {
        PasskeyStep.CONFIRM -> ConfirmDialog(state, actions)
        PasskeyStep.NAME -> NameDialog(state, actions)
        null -> Unit
    }
    renaming?.let { p ->
        var name by remember(p.id) { mutableStateOf(p.name) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename passkey") },
            text = { OutlinedTextField(name, { name = it.take(PasskeyText.MAX_NAME) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = { renaming = null; actions.renamePasskey(p.id, name) }, enabled = name.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel") } },
        )
    }
    removing?.let { p ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove \"${p.name}\"?") },
            text = { Text("It won't sign in here any more. To tidy up, delete it from the phone or password manager that keeps it too.") },
            confirmButton = {
                TextButton(onClick = { removing = null; actions.removePasskey(p.id) }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Keep it") } },
        )
    }
}

/** "It's you": the password (and a code where two-factor is on), or a passkey already on the account. */
@Composable
private fun ConfirmDialog(state: SecurityState, actions: SecurityActions) {
    val list = state.passkeys ?: return
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    val busy = "passkey" in state.busy
    val ready = password.isNotEmpty() && (!list.confirmNeedsCode || code.count(Char::isLetterOrDigit) >= 6) && !busy
    AlertDialog(
        onDismissRequest = actions.cancelPasskey,
        title = { Text("Add a passkey") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(PasskeyWords.CONFIRM)
                OutlinedTextField(
                    password, { password = it }, label = { Text("Your password") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (list.confirmNeedsCode) {
                    OutlinedTextField(
                        code, { code = it.take(24) }, label = { Text("A code from your app") }, singleLine = true,
                        supportingText = { Text("Or one of your recovery codes.") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (list.passkeys.isNotEmpty()) {
                    TextButton(onClick = actions.confirmWithPasskey, enabled = !busy) {
                        Icon(Icons.Rounded.Fingerprint, null)
                        Text("Use a passkey instead", modifier = Modifier.padding(start = 6.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { actions.confirmWithPassword(password, code) }, enabled = ready) { Text("Continue") } },
        dismissButton = { TextButton(onClick = actions.cancelPasskey) { Text("Cancel") } },
    )
}

/** Naming the new passkey, then the phone's sheet makes it. */
@Composable
private fun NameDialog(state: SecurityState, actions: SecurityActions) {
    var name by remember { mutableStateOf(PasskeyWords.suggestedName(android.os.Build.MANUFACTURER, android.os.Build.MODEL)) }
    val busy = "passkey" in state.busy
    AlertDialog(
        onDismissRequest = actions.cancelPasskey,
        title = { Text("Add a passkey") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(PasskeyWords.NAME_HINT)
                OutlinedTextField(name, { name = it.take(PasskeyText.MAX_NAME) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = { actions.createPasskey(name) }, enabled = !busy && name.isNotBlank()) { Text("Create the passkey") } },
        dismissButton = { TextButton(onClick = actions.cancelPasskey) { Text("Cancel") } },
    )
}
