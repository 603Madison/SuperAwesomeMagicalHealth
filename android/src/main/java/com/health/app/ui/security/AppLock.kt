package com.health.app.ui.security

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.view.WindowManager
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Fingerprint
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import com.health.api.IdleSignOut
import com.health.app.R
import com.health.app.attempt
import com.health.app.ui.components.AppCard
import com.health.app.ui.components.Backdrop
import com.health.app.ui.modules.photos.findActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/*
 * The app's lock: the phone's mirror of "Sign out automatically" (docs/API.md, "Security"). The
 * server signs browsers out after that long unused; the app stays signed in so its background sync
 * keeps going, and locks itself instead: after that long out of sight (or on a cold start once that
 * long has passed), it opens only with a fingerprint, face or the phone's screen lock. Off means no
 * lock. While it's locked, the window is kept out of screenshots and the recent-apps preview, and
 * nothing behind the lock is drawn for a screen reader.
 */

/** When the app locks, worked out without a phone so it's tested. */
object LockTiming {
    /**
     * Whether the app is locked when it comes back at [now], having gone out of sight at [leftAt],
     * with the lock at [minutes] (null: off). Never been out of sight here: not locked. A clock
     * that went back: locked, to be safe.
     */
    fun locksOnReturn(minutes: Int?, leftAt: Long?, now: Long): Boolean = when {
        minutes == null -> false
        leftAt == null -> false
        now < leftAt -> true
        else -> now - leftAt >= minutes * 60_000L
    }

    /**
     * What may unlock it: a strong fingerprint or face, or the screen lock. Android 9 and 10 can't
     * ask for that pair, so there any fingerprint or face the phone accepts, or the screen lock.
     */
    fun authenticators(sdk: Int): Int = if (sdk >= Build.VERSION_CODES.R) BIOMETRIC_STRONG or DEVICE_CREDENTIAL else BIOMETRIC_WEAK or DEVICE_CREDENTIAL

    /** The window is kept out of screenshots only while the lock is on and the app is locked. */
    fun secure(minutes: Int?, locked: Boolean): Boolean = minutes != null && locked

    /** The recent-apps preview is left blank whenever the lock is on (Android 13 and later), so what's left open doesn't show there. */
    fun hidePreview(minutes: Int?): Boolean = minutes != null

    /**
     * Notifications say only their discreet words (as on a locked screen) while the app is locked,
     * or would be the moment it opened.
     */
    fun discreet(minutes: Int?, locked: Boolean, leftAt: Long?, now: Long, inSight: Boolean): Boolean =
        minutes != null && (locked || (!inSight && locksOnReturn(minutes, leftAt, now)))
}

/** The lock as it stands on this phone: [minutes] from the server's choice, and whether it's [locked] now. */
class AppLock(private val context: Context) {
    private val prefs = context.getSharedPreferences("app-lock", Context.MODE_PRIVATE)

    private val _minutes = MutableStateFlow(readMinutes())

    /** After how long away it locks; null: off. The server's default (a week) until the server says. */
    val minutes: StateFlow<Int?> = _minutes.asStateFlow()

    private val _locked = MutableStateFlow(LockTiming.locksOnReturn(readMinutes(), leftAt(), System.currentTimeMillis()) && canAsk())

    /** Locked now: only the lock screen shows. On a cold start, locked when that long has passed. */
    val locked: StateFlow<Boolean> = _locked.asStateFlow()

    /** Whether the app is in sight (between its onStart and onStop). */
    @Volatile
    var inSight: Boolean = false
        private set

    private fun readMinutes(): Int? = if (!prefs.contains(MINUTES)) IdleSignOut.DEFAULT.minutes else prefs.getInt(MINUTES, -1).takeIf { it > 0 }

    private fun leftAt(): Long? = prefs.getLong(LEFT_AT, 0L).takeIf { it > 0 }

    /** Whether this phone can ask for a fingerprint, face or the screen lock (it has a screen lock). */
    fun canAsk(): Boolean = attempt {
        BiometricManager.from(context).canAuthenticate(LockTiming.authenticators(Build.VERSION.SDK_INT)) == BiometricManager.BIOMETRIC_SUCCESS
    }.getOrDefault(false)

    /** The server's word on how long ([com.health.api.IdleSettings.effectiveMinutes]; null: off). */
    fun setMinutes(minutes: Int?) {
        prefs.edit { putInt(MINUTES, minutes ?: -1) }
        _minutes.value = minutes
        if (minutes == null) _locked.value = false
    }

    /** The app went out of sight. */
    fun stopped(now: Long = System.currentTimeMillis()) {
        inSight = false
        prefs.edit { putLong(LEFT_AT, now) }
    }

    /**
     * The app's back in sight: locked if it was away long enough. A phone without a screen lock
     * can't unlock it, so it doesn't lock (You › Security says why).
     */
    fun started(now: Long = System.currentTimeMillis()) {
        inSight = true
        if (!_locked.value && LockTiming.locksOnReturn(_minutes.value, leftAt(), now)) _locked.value = true
        if (_locked.value && !canAsk()) _locked.value = false
    }

    fun unlock(now: Long = System.currentTimeMillis()) {
        prefs.edit { putLong(LEFT_AT, now) }
        _locked.value = false
    }

    /** Notifications say only their discreet words now. */
    fun discreet(now: Long = System.currentTimeMillis()): Boolean = LockTiming.discreet(_minutes.value, _locked.value, leftAt(), now, inSight)

    /** Signing in or out: unlocked, the clock started again (and, signing out, the server's choice forgotten). */
    fun reset(signedOut: Boolean = false) {
        prefs.edit {
            remove(LEFT_AT)
            if (signedOut) remove(MINUTES)
        }
        if (signedOut) _minutes.value = readMinutes()
        _locked.value = false
    }

    /** Asks for a fingerprint, face or the screen lock; [onDone] hears whether it worked. */
    fun ask(activity: Activity?, onDone: (Boolean) -> Unit) {
        val fragments = activity as? FragmentActivity ?: return onDone(false)
        val result = attempt {
            BiometricPrompt(
                fragments, ContextCompat.getMainExecutor(fragments),
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        unlock()
                        onDone(true)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onDone(false)
                },
            ).authenticate(
                BiometricPrompt.PromptInfo.Builder()
                    .setTitle("Unlock SuperAwesomeMagicalHealth")
                    .setSubtitle("With your fingerprint, face or screen lock")
                    .setAllowedAuthenticators(LockTiming.authenticators(Build.VERSION.SDK_INT))
                    .build(),
            )
        }
        if (result.isFailure) onDone(false)
    }

    private companion object {
        const val MINUTES = "minutes"
        const val LEFT_AT = "left-at"
    }
}

/**
 * Keeps the window out of screenshots, screen recordings and the recent-apps preview while any
 * reason asks (the app's lock, progress photos, a two-factor secret), and lets it go once none do.
 */
object WindowPrivacy {
    private val reasons = mutableSetOf<String>()

    fun set(activity: Activity, reason: String, on: Boolean) {
        if (on) reasons += reason else reasons -= reason
        if (reasons.isEmpty()) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    /** The recent-apps preview (Android 13 and later) shows nothing while [hide]. */
    fun preview(activity: Activity, hide: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) attempt { activity.setRecentsScreenshotEnabled(!hide) }
    }
}

/** Opens the phone's own security settings, to set a screen lock. */
fun openSecuritySettings(context: Context) {
    attempt {
        context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure {
        attempt { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}

object LockText {
    const val TITLE = "SuperAwesomeMagicalHealth is locked"
    const val WHY = "Unlock with your fingerprint, face or screen lock. Your devices keep syncing in the background."
    const val UNLOCK = "Unlock"
    const val NO_LOCK = "This phone has no screen lock any more, so the app can't check it's you. Set one up to keep the lock on."
}

/**
 * The lock screen: what's locked, and Unlock ([onUnlock]). Nothing else is done from here (signing
 * out would drop what's waiting to be sent). [canAsk] false: the phone
 * has no screen lock, said plainly, with its settings a tap away.
 */
@Composable
fun AppLockScreen(canAsk: Boolean, onUnlock: () -> Unit, onSettings: () -> Unit) {
    Backdrop {
        Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.widthIn(max = 460.dp).fillMaxWidth().padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // The tile is the layers' middle two thirds (as a launcher shows it), its corners as the web icon's.
                Box(Modifier.size(84.dp).clip(RoundedCornerShape(19.dp))) {
                    Image(painterResource(R.drawable.ic_launcher_background), null, Modifier.fillMaxSize().scale(1.5f))
                    Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.fillMaxSize().scale(1.5f))
                }
                AppCard(padding = 20.dp) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(LockText.TITLE, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                        Text(
                            if (canAsk) LockText.WHY else LockText.NO_LOCK,
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                        )
                        if (canAsk) {
                            Button(onClick = onUnlock, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Rounded.Fingerprint, null, Modifier.size(18.dp))
                                Text(LockText.UNLOCK, modifier = Modifier.padding(start = 8.dp))
                            }
                        } else {
                            FilledTonalButton(onClick = onSettings, modifier = Modifier.fillMaxWidth()) { Text("Open security settings") }
                        }
                    }
                }
            }
        }
    }
}

/** The lock screen in the app: asks once as it shows, and again on Unlock. */
@Composable
fun AppLockRoute(lock: AppLock) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val activity = context.findActivity()
    val canAsk = androidx.compose.runtime.remember { lock.canAsk() }
    androidx.compose.runtime.LaunchedEffect(Unit) { if (canAsk) lock.ask(activity) {} }
    AppLockScreen(canAsk, onUnlock = { lock.ask(activity) {} }, onSettings = { openSecuritySettings(context) })
}
