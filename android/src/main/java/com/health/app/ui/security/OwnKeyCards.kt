package com.health.app.ui.security

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.health.api.KeyDeviceRequest
import com.health.api.OwnKeyText
import com.health.app.R
import com.health.app.ui.components.AppCard
import com.health.app.ui.components.Backdrop
import com.health.app.ui.components.Hint
import com.health.app.ui.modules.photos.SecureWindow
import kotlinx.coroutines.flow.StateFlow

/*
 * The parts of Your own key that show outside its page: the locked card (in place of anything
 * sealed that answered 423, with the recovery key's entry), the banner a locked sign-in shows on
 * every page, a device asking for the key (Security, the key's page), and the one-time offer.
 */

/** Unlocking with the recovery key, as it stands: sending, or what went wrong. */
data class UnlockState(val busy: Boolean = false, val error: String? = null)

/** Unlocks this sign-in with the recovery key (the app's container; a stand-in in screenshots). */
interface Unlocker {
    val state: StateFlow<UnlockState>
    fun unlock(recoveryKey: String)
}

/** Where the locked card unlocks from: none (no entry offered) where there's no app, as in previews. */
val LocalUnlocker = staticCompositionLocalOf<Unlocker?> { null }

/**
 * What shows in place of something locked with someone's own key: for this sign-in ([KeyLock.Kind.SELF])
 * the locked words and the recovery key's entry; for a share whose owner locked theirs, why it's
 * hidden and what would let it show. Never an empty list as if it were real.
 */
@Composable
fun LockedCard(
    kind: KeyLock.Kind = KeyLock.Kind.SELF,
    modifier: Modifier = Modifier,
    title: String? = null,
    body: String = KeyLock.text(kind),
    /** The recovery key's entry already open (the key's own page, a screenshot). */
    entryOpen: Boolean = false,
) {
    val unlocker = if (kind == KeyLock.Kind.SELF) LocalUnlocker.current else null
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(24.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(Icons.Rounded.Lock, null, Modifier.padding(top = 2.dp).size(20.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                    title?.let { Text(it, style = MaterialTheme.typography.titleSmall) }
                    Text(body, style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (unlocker != null) {
                val state by unlocker.state.collectAsState()
                RecoveryKeyEntry(state, unlocker::unlock, startOpen = entryOpen)
            }
        }
    }
}

/** "Enter your recovery key", opened on a tap: the key, typed or pasted, and Unlock. */
@Composable
fun RecoveryKeyEntry(state: UnlockState, onUnlock: (String) -> Unit, startOpen: Boolean = false) {
    var open by rememberSaveable { mutableStateOf(startOpen) }
    var key by rememberSaveable { mutableStateOf("") }
    if (!open) {
        TextButton(onClick = { open = true }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Enter your recovery key") }
        return
    }
    // The key is a secret: kept out of screenshots and the recent-apps preview while it's typed.
    SecureWindow("recovery-key")
    val ready = OwnKeyWords.unlockReady(key) && !state.busy
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            key, { key = it.take(64) },
            label = { Text("Recovery key") },
            placeholder = { Text("XXXX-XXXX-XXXX-…") },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
            isError = state.error != null,
            supportingText = state.error?.let { e -> { Text(e) } },
            // No suggestions, so the keyboard doesn't learn it.
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { if (ready) onUnlock(key) }),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = { onUnlock(key) }, enabled = ready, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(if (state.busy) "Unlocking…" else "Unlock")
        }
    }
}

/** A locked sign-in, on every page: what's going on, and the way to the key's page. */
@Composable
fun KeyBanner(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer, modifier = modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Lock, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(KeyLock.WAITING_TITLE, style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            FilledTonalButton(onClick = onOpen) { Text("Unlock") }
        }
    }
}

/** A share's [com.health.api.Share.keyNote]: what's locked with an own key, and so not shared, in a line. */
@Composable
fun KeyNote(text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 4.dp).semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.Top) {
        Icon(Icons.Rounded.Lock, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp).size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
    }
}

/** A device asking for the key: what it is and where from, then Approve or Not me. */
@Composable
fun KeyRequestRow(d: KeyDeviceRequest, now: Long, busy: Boolean, onApprove: () -> Unit, onRefuse: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.semantics(mergeDescendants = true) {}) {
            Text(OwnKeyWords.deviceTitle(d), style = MaterialTheme.typography.titleSmall)
            Text(OwnKeyWords.deviceLine(d, now), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
            Button(onClick = onApprove, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("Approve") }
            TextButton(onClick = onRefuse, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Not me", color = if (busy) androidx.compose.ui.graphics.Color.Unspecified else MaterialTheme.colorScheme.error)
            }
        }
    }
}

/**
 * The one-time offer after the first-run notice ([com.health.api.Me.offerOwnKey]), on the sign-in's
 * backdrop: what it does and what it doesn't yet, then Set it up (Your own key's page) or Not now.
 */
@Composable
fun OwnKeyOfferScreen(onSetUp: () -> Unit, onNotNow: () -> Unit) {
    Backdrop {
        Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 460.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // The tile is the layers' middle two thirds (as a launcher shows it), its corners as the web icon's.
                Box(Modifier.size(84.dp).clip(RoundedCornerShape(19.dp))) {
                    Image(painterResource(R.drawable.ic_launcher_background), null, Modifier.fillMaxSize().scale(1.5f))
                    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.fillMaxSize().scale(1.5f))
                }
                AppCard(padding = 20.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Key, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                            Spacer(Modifier.width(10.dp))
                            Text(OwnKeyWords.OFFER_TITLE, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                        }
                        Text(OwnKeyWords.OFFER_BODY, style = MaterialTheme.typography.bodyLarge)
                        Hint(OwnKeyText.NOT_COVERED)
                        Button(onClick = onSetUp, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Set it up", textAlign = TextAlign.Center) }
                        TextButton(
                            onClick = onNotNow,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text("Not now") }
                    }
                }
            }
        }
    }
}
