package com.health.app.ui.you

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.health.api.DataMap
import com.health.api.RecentReadings
import com.health.app.BuildConfig
import com.health.app.attempt
import com.health.app.net.dataMap
import com.health.app.net.recent
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.components.AppCard
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.RowDivider
import com.health.app.ui.components.appContainer
import com.health.app.ui.modules.ArrangeAction
import com.health.app.ui.modules.FeatureScreens
import com.health.app.ui.modules.Sections
import com.health.app.ui.modules.arrangedIn
import com.health.app.ui.theme.reduceMotion

/*
 * You › About: the app's name and version, its licence, Privacy, Terms and the source, and whose
 * work it's made with (AboutText). Its two sections are arranged under android.about. Seven taps on
 * the version (a toast counts down from the fourth, as Android's developer options do) open a small
 * moment: a lilac heart beating with the person's latest heart rate. Nothing about it is saved or
 * sent; the heart rate is the one reading GET /api/recent already gives.
 */

data class AboutState(
    val appVersion: String = BuildConfig.VERSION_NAME,
    val serverVersion: String? = null,
    /** Where your data goes, for Open Food Facts' credit; null until known (or while viewing a share). */
    val privacy: DataMap? = null,
)

class AboutActions(
    val back: () -> Unit = {},
    val openUrl: (String) -> Unit = {},
    val tapVersion: () -> Unit = {},
)

@Composable
fun AboutRoute(onBack: () -> Unit) {
    val c = appContainer()
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val viewing by c.viewing.collectAsState()
    var privacy by remember { mutableStateOf<DataMap?>(null) }
    LaunchedEffect(viewing) { privacy = if (viewing == null) attempt { c.api.dataMap() }.getOrNull() else null }

    var taps by remember { mutableStateOf(AboutText.Taps()) }
    var toast by remember { mutableStateOf<Toast?>(null) }
    var heartOpen by rememberSaveable { mutableStateOf(false) }
    AboutScreen(
        AboutState(serverVersion = c.serverVersion.collectAsState().value, privacy = privacy),
        AboutActions(
            back = onBack,
            openUrl = { url -> attempt { uri.openUri(url) } },
            tapVersion = {
                val next = AboutText.tap(taps, System.currentTimeMillis())
                taps = next.taps
                // One toast at a time, the newest count replacing the last.
                toast?.cancel()
                toast = next.hint?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).apply { show() } }
                if (next.open) heartOpen = true
            },
        ),
    )
    if (heartOpen) {
        // The person's own latest heart rate (never a share's): a resting heart's until it's here, or without one.
        var recent by remember { mutableStateOf<RecentReadings?>(null) }
        var loaded by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            recent = if (viewing == null) attempt { c.api.recent(24) }.getOrNull() else null
            loaded = true
        }
        val heart = AboutText.latestHeart(recent)
        HeartMoment(
            line = if (loaded) AboutText.heartLine(heart, System.currentTimeMillis()) else null,
            beatMs = AboutText.beatInterval(heart?.bpm?.toDouble()),
            still = reduceMotion(),
            onClose = { heartOpen = false },
        )
    }
}

@Composable
fun AboutScreen(state: AboutState, actions: AboutActions) {
    val readOnly = LocalReadOnly.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(actions.back, AboutText.TITLE) {
            if (!readOnly) ArrangeAction(FeatureScreens.ABOUT, AboutText.TITLE, AboutText.SECTIONS)
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Hero(state, actions)
            Sections(arrangedIn(FeatureScreens.ABOUT, AboutText.SECTIONS)) { id ->
                when (id) {
                    AboutText.SECTION_LINKS -> LinkGroup(AboutText.SECTIONS[0].label, AboutText.LINKS, actions.openUrl)
                    AboutText.SECTION_CREDITS -> LinkGroup(AboutText.SECTIONS[1].label, AboutText.credits(state.privacy), actions.openUrl)
                }
            }
            Text(
                AboutText.BUILT_WITH,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp).semantics { contentDescription = AboutText.BUILT_WITH.replace("♥", "love") },
            )
        }
    }
}

/** The heart, the app's name, the version (seven taps open the moment) and the licence. */
@Composable
private fun Hero(state: AboutState, actions: AboutActions) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        HeartMark(96.dp)
        Spacer(Modifier.height(16.dp))
        Text(AboutText.APP_NAME, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, modifier = Modifier.semantics { heading() })
        Spacer(Modifier.height(4.dp))
        Text(
            AboutText.versionLine(state.appVersion, state.serverVersion),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = actions.tapVersion)
                .heightIn(min = 40.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        )
        Text(AboutText.LICENCE_LINE, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** A titled card of links that open in the browser. */
@Composable
private fun LinkGroup(title: String, links: List<AboutText.Link>, open: (String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp).semantics { heading() },
        )
        AppCard(padding = 0.dp) {
            links.forEachIndexed { i, link ->
                if (i > 0) RowDivider()
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(onClickLabel = "Open in the browser") { open(link.url) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                        Text(link.title, style = MaterialTheme.typography.titleSmall)
                        Text(link.sub, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
