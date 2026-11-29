package com.health.app.ui.meditation

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.health.api.Fields
import com.health.api.MeditationVoice
import com.health.app.attempt
import com.health.app.container
import com.health.app.net.meditations
import com.health.app.net.updateMeditationSession
import com.health.app.ui.modules.fieldShown
import com.health.app.ui.theme.HealthTheme
import com.health.app.ui.theme.reduceMotion
import kotlinx.coroutines.launch

/*
 * The player, full screen and made for bedtime: always dark and very dim, whatever the theme, with
 * the words large and calm. A breathing step's pacer is a circle growing and shrinking slowly with
 * "Breathe in" and "Breathe out" (just the words where the phone asks for less motion). Pause,
 * Stop and the time left; under Sound, the voice (or text only), the background sound and, if
 * chosen, a fade to black at the end with nothing more said (all remembered here). The playing
 * itself is MeditationService's, so it goes on with the screen off and this page can come and go.
 */

/** The player's colours: near black, the words in a dim slate, a muted violet for the pacer and buttons. */
object Night {
    val background = Color(0xFF040507)
    val text = Color(0xFF8C95A8)
    val quiet = Color(0xFF6F788B)
    val accent = Color(0xFF7C77AE)

    val colors: ColorScheme = darkColorScheme(
        primary = accent,
        onPrimary = Color(0xFF0B0B14),
        primaryContainer = Color(0xFF1A1928),
        onPrimaryContainer = Color(0xFFA6A1D2),
        secondaryContainer = Color(0xFF1A1928),
        onSecondaryContainer = Color(0xFFA6A1D2),
        background = background,
        onBackground = text,
        surface = background,
        onSurface = text,
        surfaceVariant = Color(0xFF12141A),
        onSurfaceVariant = quiet,
        surfaceContainerHighest = Color(0xFF1A1D24),
        outline = Color(0xFF353A47),
        outlineVariant = Color(0xFF1C2028),
    )
}

class MeditationActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dark = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = dark, navigationBarStyle = dark)
        if (savedInstanceState == null) intent.getStringExtra(EXTRA_ID)?.let(::begin)
        val c = container
        setContent {
            val settings by c.settings.collectAsState()
            HealthTheme(com.health.app.data.ThemeMode.DARK, bold = settings.boldText, palette = settings.palette) {
                MaterialTheme(colorScheme = Night.colors, typography = MaterialTheme.typography, shapes = MaterialTheme.shapes) {
                    PlayerRoute(onClose = ::finish)
                }
            }
        }
    }

    /** Starts [id], unless one's playing already (that one shows). Fetched first if the phone hasn't kept it yet. */
    private fun begin(id: String) {
        if (MeditationPlayback.playing) return
        MeditationPlayback.forget()
        val store = MeditationStore(this)
        lifecycleScope.launch {
            if (store.meditation(id) == null) attempt { container.api.meditations() }.onSuccess(store::saveMeditations)
            val meditation = store.meditation(id)
            if (meditation == null || !MeditationService.start(this@MeditationActivity, id, VoiceChoice.valid(store.voice, meditation.voices), store.fadeOut)) {
                Toast.makeText(this@MeditationActivity, "Couldn't open that meditation. Check the connection and try again.", Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing) MeditationPlayback.forget()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ID = "id"

        fun open(context: Context, id: String) {
            context.startActivity(Intent(context, MeditationActivity::class.java).putExtra(EXTRA_ID, id))
        }
    }
}

/** What the player can do, as callbacks (so it can be drawn with sample data). */
class PlayerActions(
    val back: () -> Unit = {},
    val pause: () -> Unit = {},
    val resume: () -> Unit = {},
    val stop: () -> Unit = {},
    val voice: (String) -> Unit = {},
    val sound: (BackgroundSound) -> Unit = {},
    val level: (SoundLevel) -> Unit = {},
    val fadeOut: (Boolean) -> Unit = {},
    val felt: (Int) -> Unit = {},
    val close: () -> Unit = {},
)

@Composable
private fun PlayerRoute(onClose: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val c = context.container
    val state by MeditationPlayback.state.collectAsState()
    val saved by MeditationPlayback.saved.collectAsState()
    val store = remember { MeditationStore(context) }
    val askFelt = fieldShown(Fields.MEDITATION_FELT_AFTER) && saved?.id != null
    val ended = state?.phase == PlayerPhase.ENDED
    // Stopped within the first minute: nothing's kept, so there's nothing more to show.
    LaunchedEffect(state?.phase, state?.finished) {
        val s = state ?: return@LaunchedEffect
        if (s.phase == PlayerPhase.ENDED && !MeditationPlayback.keeps(s)) onClose()
    }
    val back = {
        if (!ended) MeditationPlayback.stop()
        onClose()
    }
    BackHandler(onBack = back)
    MeditationPlayerScreen(
        state, still = reduceMotion(), askFelt = askFelt,
        actions = PlayerActions(
            back = back,
            pause = { MeditationPlayback.pause() },
            resume = { MeditationPlayback.resume() },
            stop = { MeditationPlayback.stop() },
            voice = { v -> store.voice = v; MeditationPlayback.setVoice(v) },
            sound = { s -> store.sound = s; MeditationPlayback.setSound(s, store.soundLevel) },
            level = { l -> store.soundLevel = l; MeditationPlayback.setSound(store.sound, l) },
            fadeOut = { on -> store.fadeOut = on; MeditationPlayback.setFadeOut(on) },
            felt = { value ->
                saved?.let { session ->
                    val id = session.id ?: return@let
                    c.scope.launch {
                        attempt { c.api.updateMeditationSession(id, session.copy(feltAfter = value)) }
                            .onSuccess { c.dataChanged() }
                            .onFailure { c.tell("Couldn't save how you feel") }
                    }
                }
                onClose()
            },
            close = onClose,
        ),
    )
}

/**
 * The player from [state] (null while it gets ready: the recordings are fetched first, unless
 * they're on the phone already): drawn the same in the app and in screenshots. [soundOpen]: the
 * voice and sound choices open to start with.
 */
@Composable
fun MeditationPlayerScreen(state: PlayerState?, still: Boolean, askFelt: Boolean, actions: PlayerActions, soundOpen: Boolean = false) {
    Box(Modifier.fillMaxSize().background(Night.background)) {
        when {
            state == null -> GettingReady(actions.back)
            state.phase == PlayerPhase.ENDED && state.finished && state.fadeOut -> FadedOut(actions.close)
            state.phase == PlayerPhase.ENDED -> Ended(askFelt, actions)
            else -> Playing(state, still, actions, soundOpen)
        }
    }
}

/** A moment while the recordings come (they're kept, so next time it's quicker). */
@Composable
private fun GettingReady(onBack: () -> Unit) {
    Box(Modifier.fillMaxSize().systemBarsPadding()) {
        IconButton(onClick = onBack, modifier = Modifier.padding(start = 16.dp, top = 4.dp)) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Stop and go back", tint = Night.quiet)
        }
        Text(
            "Getting ready…", style = MaterialTheme.typography.bodyLarge, color = Night.quiet,
            modifier = Modifier.align(Alignment.Center).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** Faded out: black, and nothing more. A tap (or back) closes it. */
@Composable
private fun FadedOut(onClose: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose)
            .semantics { contentDescription = "Meditation ended. Tap to close." },
    )
}

@Composable
private fun Playing(state: PlayerState, still: Boolean, actions: PlayerActions, soundOpen: Boolean) {
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = actions.back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Stop and go back", tint = Night.quiet) }
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(state.title, style = MaterialTheme.typography.titleMedium, color = Night.text, modifier = Modifier.semantics { heading() })
                Text("${state.minutes} min", style = MaterialTheme.typography.bodySmall, color = Night.quiet)
            }
            Text(
                if (state.phase == PlayerPhase.PAUSED) "Paused" else MeditationPlan.clockText(state.secondsLeft),
                style = MaterialTheme.typography.bodyMedium, color = Night.quiet, modifier = Modifier.padding(end = 8.dp),
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val breath = state.breath
            if (breath != null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(28.dp)) {
                    Text(
                        state.say, style = MaterialTheme.typography.bodyLarge, color = Night.quiet, textAlign = TextAlign.Center,
                        modifier = Modifier.widthIn(max = 420.dp),
                    )
                    BreathCircle(breath, still)
                }
            } else {
                Text(
                    state.say,
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Light, fontSize = 26.sp, lineHeight = 38.sp),
                    color = Night.text, textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 460.dp).padding(horizontal = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        if (state.wordsOnly) {
            Text(
                "The voice couldn't play just here, so it's words for now.",
                style = MaterialTheme.typography.bodySmall, color = Night.quiet, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            )
        }
        Controls(state, actions, soundOpen)
    }
}

/** The pacer: a circle breathing with the person, the words inside. Still where the phone asks for less motion. */
@Composable
private fun BreathCircle(point: PacerPoint, still: Boolean) {
    val target = if (still) 0.8f else Pacer.scale(point)
    val scale by animateFloatAsState(target, tween(if (still) 0 else 180, easing = LinearEasing), label = "breath")
    val fill = Night.accent.copy(alpha = 0.16f)
    val ring = Night.accent.copy(alpha = 0.42f)
    Box(Modifier.size(260.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.minDimension / 2 * scale
            drawCircle(fill, r)
            drawCircle(ring, r, style = Stroke(1.5.dp.toPx()))
        }
        Text(
            point.phase.words, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Light), color = Night.text,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
}

/** Stop, Pause (or Resume) and Sound; Sound opens the voice, the background sound and fading out, below. */
@Composable
private fun Controls(state: PlayerState, actions: PlayerActions, soundOpen: Boolean) {
    val paused = state.phase == PlayerPhase.PAUSED
    var open by rememberSaveable { mutableStateOf(soundOpen) }
    Column(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (open) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MeditationSoundChoices(
                    state.voice, state.voices, state.sound, state.soundLevel,
                    actions.voice, actions.sound, actions.level,
                    text = Night.text, quiet = Night.quiet,
                )
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { actions.fadeOut(!state.fadeOut) },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Then fade out", style = MaterialTheme.typography.bodyLarge, color = Night.text)
                        Text("At the end, the screen stays dark", style = MaterialTheme.typography.bodySmall, color = Night.quiet)
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = state.fadeOut, onCheckedChange = actions.fadeOut)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                TextButton(onClick = actions.stop, modifier = Modifier.heightIn(min = 48.dp)) { Text("Stop", color = Night.quiet) }
            }
            FilledTonalIconButton(
                onClick = if (paused) actions.resume else actions.pause,
                modifier = Modifier.size(72.dp),
                shape = CircleShape,
                colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Night.colors.primaryContainer, contentColor = Night.colors.onPrimaryContainer),
            ) {
                Icon(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, if (paused) "Resume" else "Pause", Modifier.size(32.dp))
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                TextButton(
                    onClick = { open = !open },
                    modifier = Modifier.heightIn(min = 48.dp).semantics { stateDescription = if (open) "Open" else "Closed" },
                ) {
                    Icon(Icons.Rounded.Tune, null, Modifier.size(18.dp), tint = Night.quiet)
                    Spacer(Modifier.width(6.dp))
                    Text("Sound", color = Night.quiet)
                }
            }
        }
    }
}

/**
 * The voice ("Warm", "Soft, almost a whisper" or "Text only") and the background sound (off, soft
 * rain or a low hum, and how loud): on the player, and on the Meditation page.
 */
@Composable
fun MeditationSoundChoices(
    voice: String,
    voices: List<MeditationVoice>,
    sound: BackgroundSound,
    level: SoundLevel,
    onVoice: (String) -> Unit,
    onSound: (BackgroundSound) -> Unit,
    onLevel: (SoundLevel) -> Unit,
    text: Color = MaterialTheme.colorScheme.onSurface,
    quiet: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Voice", style = MaterialTheme.typography.titleSmall, color = text, modifier = Modifier.semantics { heading() })
        Chips(VoiceChoice.options(voices), { it.id == voice }, { it.label }, { onVoice(it.id) })
        Text("Background sound", style = MaterialTheme.typography.titleSmall, color = text, modifier = Modifier.padding(top = 4.dp).semantics { heading() })
        Chips(BackgroundSound.entries, { it == sound }, { it.label }, onSound)
        if (sound != BackgroundSound.OFF) {
            Chips(SoundLevel.entries, { it == level }, { it.label }, onLevel)
            Text("Made on your phone, very low under the voice", style = MaterialTheme.typography.bodySmall, color = quiet)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Chips(options: List<T>, selected: (T) -> Boolean, label: (T) -> String, onSelect: (T) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { option ->
            val on = selected(option)
            FilterChip(
                selected = on,
                onClick = { onSelect(option) },
                label = { Text(label(option)) },
                leadingIcon = if (on) ({ Icon(Icons.Rounded.Check, null, Modifier.size(18.dp)) }) else null,
            )
        }
    }
}

/** The end: a quiet word, then (if the person keeps track of it) how they feel, in words. */
@Composable
private fun Ended(askFelt: Boolean, actions: PlayerActions) {
    Box(Modifier.fillMaxSize().systemBarsPadding()) {
        IconButton(onClick = actions.close, modifier = Modifier.padding(start = 16.dp, top = 4.dp)) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Night.quiet)
        }
        EndWords(askFelt, actions)
    }
}

@Composable
private fun EndWords(askFelt: Boolean, actions: PlayerActions) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Rest well.", style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Light), color = Night.text, modifier = Modifier.semantics { heading() })
        Spacer(Modifier.height(32.dp))
        if (askFelt) {
            Text("How do you feel?", style = MaterialTheme.typography.titleMedium, color = Night.text)
            Spacer(Modifier.height(16.dp))
            Column(Modifier.widthIn(max = 360.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MeditationWords.FELT.forEachIndexed { i, words ->
                    OutlinedButton(onClick = { actions.felt(i + 1) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(words, color = Night.text) }
                }
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = actions.close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Skip", color = Night.quiet) }
        } else {
            TextButton(onClick = actions.close, modifier = Modifier.heightIn(min = 48.dp)) { Text("Close", color = Night.quiet) }
        }
    }
}
