package com.health.app.ui.meditation

import com.health.api.Meditation
import com.health.api.MeditationClip
import com.health.api.MeditationVoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/*
 * Playing a meditation: for each step, its words (its recording in the chosen voice played to its
 * end; else read by the phone's own voice; else shown for as long as reading them would take), then
 * its breathing pacer, then its quiet; a chime at the start and (unless it's to fade out) at the
 * end. Pausing holds everything where it is; words cut off by a pause are heard again from the
 * start of the step. Kept apart from Android (the recordings, the phone's voice and the chime come
 * in as [ClipPlayer], [Speaker] and [Chimes]) so it's tested with a virtual clock.
 */

/** Plays a step's recording. */
interface ClipPlayer {
    /** Plays [clip] in [voice] to its end: true once it has, false if it was stopped or couldn't be played. */
    suspend fun play(voice: String, clip: MeditationClip): Boolean

    /** Stops at once ([play] then answers false). */
    fun stop()
}

/** Reads words aloud: the phone's own voice, only for a step whose recording can't play. */
interface Speaker {
    /** Reads [text]; true once it's been read to the end, false if it was stopped or couldn't be. */
    suspend fun say(text: String): Boolean

    /** Stops reading at once ([say] then answers false). */
    fun stop()
}

/** The start and end chime. */
fun interface Chimes {
    suspend fun chime()
}

/** How the step on now is heard: its recording, the phone's voice (the recording couldn't play), or words only. */
enum class Heard { CLIP, DEVICE, WORDS }

enum class PlayerPhase { PLAYING, PAUSED, ENDED }

/** What the player shows. */
data class PlayerState(
    val meditationId: String,
    val title: String,
    val minutes: Int,
    val phase: PlayerPhase = PlayerPhase.PLAYING,
    /** The step on (0-based), and its words. */
    val step: Int = 0,
    val say: String = "",
    /** The pacer, while a step's breathing runs. */
    val breath: PacerPoint? = null,
    val secondsLeft: Double = 0.0,
    val startedAt: Long = 0L,
    /** How long it's gone on, pauses left out. */
    val activeMs: Long = 0L,
    /** Heard to the end (false when stopped). */
    val finished: Boolean = false,
    /** The voice chosen: a recorded voice's id, or [VoiceChoice.TEXT]. */
    val voice: String = VoiceChoice.WARM,
    /** The recorded voices it can be heard in, the default first. */
    val voices: List<MeditationVoice> = VoiceChoice.RECORDED,
    /** How the last words were heard; [Heard.WORDS] with a voice chosen means it couldn't be heard. */
    val heard: Heard = Heard.CLIP,
    /** A recording (or the phone's voice) is playing now: the background sound turns down a little. */
    val speaking: Boolean = false,
    val sound: BackgroundSound = BackgroundSound.OFF,
    val soundLevel: SoundLevel = SoundLevel.QUIET,
    val fadeOut: Boolean = false,
) {
    val minutesSpent: Double get() = activeMs / 60_000.0

    /** A voice was chosen but these words couldn't be heard: they're on screen instead. */
    val wordsOnly: Boolean get() = voice != VoiceChoice.TEXT && heard == Heard.WORDS
}

class MeditationEngine(
    private val meditation: Meditation,
    private val clips: ClipPlayer?,
    private val speaker: Speaker?,
    private val chimes: Chimes,
    private val clock: () -> Long,
    voice: String,
    fadeOut: Boolean,
    sound: BackgroundSound = BackgroundSound.OFF,
    soundLevel: SoundLevel = SoundLevel.QUIET,
    /** Told once, when it ends or is stopped. */
    private val onEnd: (PlayerState) -> Unit = {},
) {
    private val voices = meditation.voices.ifEmpty { VoiceChoice.RECORDED }
    private var timeline = MeditationPlan.timeline(meditation.steps, VoiceChoice.valid(voice, voices))
    private val _state = MutableStateFlow(
        PlayerState(
            meditation.id, meditation.title, meditation.minutes,
            say = MeditationPlan.sayAt(meditation.steps, 0),
            secondsLeft = MeditationPlan.total(timeline),
            voice = VoiceChoice.valid(voice, voices),
            voices = voices,
            heard = if (VoiceChoice.valid(voice, voices) == VoiceChoice.TEXT) Heard.WORDS else Heard.CLIP,
            sound = sound,
            soundLevel = soundLevel,
            fadeOut = fadeOut,
        ),
    )
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    private val paused = MutableStateFlow(false)

    /** Counts changes of voice, so words being heard in the old one stop and start again in the new. */
    private val voiceChanges = MutableStateFlow(0)
    private var startedAt = 0L
    private var pausedTotal = 0L
    private var pausedSince = 0L
    private var index = 0
    private var segmentStart = 0L
    private var job: Job? = null
    private var ended = false

    /** The phone's voice failed once: words only from then on, when a recording can't play. */
    private var deviceFailed = false

    /** Time gone on, pauses left out. */
    private fun active(): Long {
        val now = clock()
        return now - startedAt - pausedTotal - if (paused.value) now - pausedSince else 0L
    }

    /** Starts it in [scope]. */
    fun start(scope: CoroutineScope): Job {
        startedAt = clock()
        _state.update { it.copy(startedAt = startedAt) }
        return scope.launch {
            val ticker = launch { tick() }
            chimes.chime()
            while (index < timeline.size) {
                segmentStart = active()
                show()
                when (val segment = timeline[index]) {
                    is Segment.Speak -> speak()
                    is Segment.Breathe, is Segment.Pause -> wait((segment.seconds * 1000).toLong())
                }
                index++
            }
            ticker.cancel()
            _state.update { it.copy(breath = null, secondsLeft = 0.0, speaking = false) }
            if (!_state.value.fadeOut) chimes.chime()
            end(finished = true)
        }.also { job = it }
    }

    fun pause() {
        if (paused.value || ended) return
        pausedSince = clock()
        paused.value = true
        hush()
        _state.update { it.copy(phase = PlayerPhase.PAUSED, activeMs = active(), speaking = false) }
    }

    fun resume() {
        if (!paused.value || ended) return
        pausedTotal += clock() - pausedSince
        paused.value = false
        _state.update { it.copy(phase = PlayerPhase.PLAYING) }
    }

    /** Stops it where it is. */
    fun stop() {
        if (ended) return
        if (paused.value) resume()
        hush()
        val running = job
        end(finished = false)
        running?.cancel()
    }

    /** A recorded voice's id, or [VoiceChoice.TEXT]: from the words on now, which start again in the new voice. */
    fun setVoice(voice: String) {
        val chosen = VoiceChoice.valid(voice, voices)
        if (chosen == _state.value.voice) return
        timeline = MeditationPlan.timeline(meditation.steps, chosen)
        _state.update { it.copy(voice = chosen, heard = if (chosen == VoiceChoice.TEXT) Heard.WORDS else it.heard) }
        voiceChanges.value++
        hush()
        // Words being heard start again, in the new voice.
        if (timeline.getOrNull(index) is Segment.Speak) segmentStart = active()
        if (!paused.value) show()
    }

    fun setFadeOut(on: Boolean) = _state.update { it.copy(fadeOut = on) }

    /** The background sound (the service plays it; this only keeps the choice with the rest). */
    fun setSound(sound: BackgroundSound, level: SoundLevel = _state.value.soundLevel) = _state.update { it.copy(sound = sound, soundLevel = level) }

    private fun hush() {
        clips?.stop()
        speaker?.stop()
    }

    private fun end(finished: Boolean) {
        if (ended) return
        ended = true
        _state.update { it.copy(phase = PlayerPhase.ENDED, finished = finished, activeMs = active(), breath = null, speaking = false) }
        onEnd(_state.value)
    }

    /** Seconds into the segment on. */
    private fun into(): Double = (active() - segmentStart) / 1000.0

    private fun show() {
        val segment = timeline.getOrNull(index) ?: return
        val into = into()
        _state.update {
            it.copy(
                step = segment.step,
                say = MeditationPlan.sayAt(meditation.steps, segment.step),
                breath = (segment as? Segment.Breathe)?.let { b -> Pacer.at(b.pacing, into) },
                secondsLeft = MeditationPlan.secondsLeft(timeline, index, into),
                activeMs = active(),
            )
        }
    }

    /** Keeps the time left (and the pacer) current: often while the pacer's moving, else once a second. */
    private suspend fun tick() {
        while (true) {
            if (!paused.value) show()
            delay(if (timeline.getOrNull(index) is Segment.Breathe) BREATH_TICK_MS else TICK_MS)
        }
    }

    /** Waits [ms] of time that isn't paused. */
    private suspend fun wait(ms: Long) {
        val until = active() + ms
        while (true) {
            if (paused.value) paused.first { !it }
            val left = until - active()
            if (left <= 0) return
            delay(left.coerceAtMost(WAIT_STEP_MS))
        }
    }

    /**
     * Something heard that may never say it's done (a recording that stalls, a phone voice that
     * takes the words and never reads them): stopped on pausing or a change of voice, and given up
     * on past twice the time it should take (and a little). Null when it was given up on.
     */
    private suspend fun heard(seconds: Double, stop: () -> Unit, play: suspend () -> Boolean): Boolean? = coroutineScope {
        val changes = voiceChanges.value
        val watch = launch {
            launch { paused.first { it }; stop() }
            voiceChanges.first { it != changes }
            stop()
        }
        _state.update { it.copy(speaking = true) }
        val done = withTimeoutOrNull((seconds * 2_000).toLong() + GRACE_MS) { play() }
        _state.update { it.copy(speaking = false) }
        watch.cancel()
        if (done == null) stop()
        done
    }

    /** Whether it was interrupted (paused, or the voice changed) rather than failing: the step's words start again. */
    private fun interrupted(changes: Int) = paused.value || voiceChanges.value != changes

    /** A step's words: its recording, else the phone's voice, else shown for as long as they'd take to read. */
    private suspend fun speak() {
        while (true) {
            if (paused.value) paused.first { !it }
            val segment = timeline.getOrNull(index) as? Segment.Speak ?: return
            val voice = _state.value.voice
            val changes = voiceChanges.value
            if (voice == VoiceChoice.TEXT) {
                _state.update { it.copy(heard = Heard.WORDS) }
                return wait(((segment.seconds * 1000).toLong() - (active() - segmentStart)).coerceAtLeast(0))
            }
            val clip = segment.clip
            if (clip != null && clips != null) {
                if (heard(clip.seconds, clips::stop) { clips.play(voice, clip) } == true) {
                    _state.update { it.copy(heard = Heard.CLIP) }
                    return
                }
                if (interrupted(changes)) {
                    segmentStart = active()
                    continue
                }
            }
            // The recording couldn't play (or there's none in this voice): the phone's own voice, quietly instead.
            val device = speaker
            if (device != null && !deviceFailed) {
                val reading = MeditationPlan.speakSeconds(segment.text)
                if (heard(reading, device::stop) { device.say(segment.text) } == true) {
                    _state.update { it.copy(heard = Heard.DEVICE) }
                    return
                }
                if (interrupted(changes)) {
                    segmentStart = active()
                    continue
                }
                deviceFailed = true
            }
            // Words only, for as long as the recording would have taken.
            _state.update { it.copy(heard = Heard.WORDS) }
            return wait(((segment.seconds * 1000).toLong() - (active() - segmentStart)).coerceAtLeast(0))
        }
    }

    private companion object {
        const val TICK_MS = 1_000L
        const val BREATH_TICK_MS = 100L
        const val WAIT_STEP_MS = 250L
        const val GRACE_MS = 8_000L
    }
}
