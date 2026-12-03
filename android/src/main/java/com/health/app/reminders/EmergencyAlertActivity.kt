package com.health.app.reminders

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.telephony.TelephonyManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.health.api.HealthAlert
import com.health.app.HealthApp
import com.health.app.attempt
import com.health.app.ui.theme.HealthTheme
import java.util.Locale

/** What the full-screen page shows. */
data class EmergencyPage(
    /** "Test the alarm": nothing was found, and it says so. */
    val test: Boolean,
    /** Over a locked screen: nothing about what was found until the phone is unlocked. */
    val discreet: Boolean,
    val title: String,
    val body: String,
    /** What to do now: the advice's sentence about emergency services. */
    val now: String,
    val advice: String,
    val number: String,
) {
    companion object {
        /** The page for an alert ([alert] null: the test). */
        fun of(alert: HealthAlert?, discreet: Boolean, number: String): EmergencyPage = when {
            alert == null -> EmergencyPage(
                test = true, discreet = false, title = "This is a test of the emergency alarm",
                body = "Nothing was found. This is how an alert that could need care now would look and sound.",
                now = EmergencyLogic.GENERIC_NOW, advice = "", number = number,
            )
            discreet -> EmergencyPage(false, true, "Urgent health alert", "Unlock your phone to see what was found.", EmergencyLogic.GENERIC_NOW, "", number)
            else -> EmergencyPage(false, false, alert.title, alert.body, EmergencyLogic.emergencySentence(alert.advice), alert.advice, number)
        }
    }
}

/** What the page's buttons do. */
class EmergencyPageActions(val call: () -> Unit = {}, val seen: () -> Unit = {}, val ok: () -> Unit = {}, val unlock: () -> Unit = {})

/**
 * The emergency alarm's full-screen page, over a locked screen too: calm, what to do now first,
 * a big button that opens the dialler with the local emergency number (never dialling by
 * itself), and "I've seen this" / "I'm OK", either of which stops the alarm.
 */
class EmergencyAlertActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        render()
    }

    private fun render() {
        val test = intent.getBooleanExtra(EXTRA_TEST, false)
        val alertId = intent.getStringExtra(EmergencyAlarm.EXTRA_ALERT)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val locked = keyguard?.isKeyguardLocked == true
        val alert = if (test || alertId == null) null else HealthAlert(
            alertId, com.health.api.AlertKind.HIGH_HEART_RATE, com.health.api.AlertLevel.URGENT,
            intent.getStringExtra(EXTRA_TITLE).orEmpty(), intent.getStringExtra(EXTRA_BODY).orEmpty(), intent.getStringExtra(EXTRA_ADVICE).orEmpty(),
            start = 0, createdAt = 0,
        )
        val discreet = !test && (locked || intent.getBooleanExtra(EXTRA_DISCREET, false))
        val page = EmergencyPage.of(alert, discreet, number(this))
        val alarm = (applicationContext as? HealthApp)?.container?.emergencyAlarm
        val done = { ok: Boolean ->
            if (test) alarm?.stopTest()
            if (alertId != null && !test) {
                alarm?.acknowledge(alertId) ?: EmergencyAlarm(this).acknowledge(alertId)
                if (ok) attempt { (applicationContext as? HealthApp)?.container?.alertsSeen(alertId) }
            }
            finish()
        }
        val settings = attempt { (applicationContext as? HealthApp)?.container?.settings?.value }.getOrNull()
        setContent {
            HealthTheme(settings?.themeMode ?: com.health.app.data.ThemeMode.SYSTEM, settings?.wallpaperColors ?: false, settings?.boldText ?: false, settings?.palette ?: com.health.app.data.Palette.AURORA) {
                EmergencyAlertPage(
                    page,
                    EmergencyPageActions(
                        call = { attempt { startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${page.number}"))) } },
                        seen = { done(false) },
                        ok = { done(true) },
                        unlock = { keyguard?.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                            override fun onDismissSucceeded() { render() }
                        }) },
                    ),
                )
            }
        }
    }

    companion object {
        const val EXTRA_TEST = "test"
        const val EXTRA_TITLE = "title"
        const val EXTRA_BODY = "body"
        const val EXTRA_ADVICE = "advice"
        const val EXTRA_DISCREET = "discreet"

        fun intent(context: Context, alert: HealthAlert, discreet: Boolean): Intent = Intent(context, EmergencyAlertActivity::class.java)
            .putExtra(EmergencyAlarm.EXTRA_ALERT, alert.id)
            .putExtra(EXTRA_DISCREET, discreet)
            .apply {
                // The app is locked: the page doesn't carry what was found.
                if (!discreet) putExtra(EXTRA_TITLE, alert.title).putExtra(EXTRA_BODY, alert.body).putExtra(EXTRA_ADVICE, alert.advice)
            }

        fun testIntent(context: Context): Intent = Intent(context, EmergencyAlertActivity::class.java).putExtra(EXTRA_TEST, true)

        /** The local emergency number, from the mobile network's country (or the SIM's, or the phone's language). */
        fun number(context: Context): String {
            val phone = context.getSystemService(TelephonyManager::class.java)
            val country = attempt { phone?.networkCountryIso?.ifBlank { null } ?: phone?.simCountryIso?.ifBlank { null } }.getOrNull() ?: Locale.getDefault().country
            return EmergencyLogic.emergencyNumber(country)
        }
    }
}

@Composable
fun EmergencyAlertPage(page: EmergencyPage, actions: EmergencyPageActions) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (page.test) {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer, shape = RoundedCornerShape(50)) {
                    Text("Test", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                }
            }
            Icon(Icons.Rounded.MonitorHeart, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(48.dp))
            Text(page.title, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
            Text(page.body, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Surface(
                color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("What to do now", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                    Spacer(Modifier.height(4.dp))
                    Text(page.now, style = MaterialTheme.typography.bodyLarge)
                }
            }
            Button(
                onClick = actions.call, enabled = !page.test,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            ) {
                Icon(Icons.Rounded.Call, null, Modifier.size(24.dp))
                Spacer(Modifier.width(10.dp))
                Text(if (page.test) "Call emergency services (not in a test)" else "Call emergency services (${page.number})", style = MaterialTheme.typography.titleMedium)
            }
            if (page.discreet) {
                OutlinedButton(onClick = actions.unlock, modifier = Modifier.fillMaxWidth()) { Text("Unlock to see what was found") }
            }
            if (page.advice.isNotBlank() && page.advice != page.now) {
                Text(page.advice.removePrefix(page.now).trim(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = actions.seen, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text(if (page.test) "Stop the test" else "I've seen this") }
                OutlinedButton(onClick = actions.ok, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text("I'm OK") }
            }
        }
    }
}

/** "I've seen this" on the notification, swiping it away, and the two-minute cap. */
class EmergencyAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val alertId = intent.getStringExtra(EmergencyAlarm.EXTRA_ALERT) ?: return
        val alarm = (context.applicationContext as? HealthApp)?.container?.emergencyAlarm ?: EmergencyAlarm(context)
        when (intent.action) {
            EmergencyAlarm.ACTION_ACK -> alarm.acknowledge(alertId)
            EmergencyAlarm.ACTION_SWIPED -> alarm.acknowledge(alertId, keep = false)
            EmergencyAlarm.ACTION_CAP -> alarm.capReached(alertId)
        }
    }
}
