package com.health.app.ui.meditation

import com.health.api.BreathPacing
import com.health.api.Meditation
import com.health.api.MeditationClip
import com.health.api.MeditationKind
import com.health.api.MeditationStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Playing a meditation, on a virtual clock: each step's recording to its end, then its pacer, then
 * its quiet; the phone's voice, then words only, where a recording can't play; pausing, stopping,
 * changing the voice, and the time left.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MeditationEngineTest {
    private fun clip(name: String, seconds: Double) = MeditationClip("${name.padEnd(16, '0')}.mp3", seconds)

    private val meditation = Meditation(
        "breathing-5", "Slow breathing", "Easy breaths.", 5, MeditationKind.BREATHING,
        listOf(
            // 5 words: 2 seconds to read at the calm pace.
            MeditationStep("We'll breathe slowly together now.", pauseSeconds = 4, audio = mapOf("warm" to clip("a1", 3.0), "soft" to clip("b1", 4.0))),
            // 6 words: 2.4 seconds.
            MeditationStep("In for four, out for six.", pauseSeconds = 2, breath = BreathPacing(4, 0, 6, 2), audio = mapOf("warm" to clip("a2", 2.5), "soft" to clip("b2", 3.0))),
            // Not recorded softly: a second's reading.
            MeditationStep("Rest here.", pauseSeconds = 3, audio = mapOf("warm" to clip("a3", 1.5))),
        ),
        voices = VoiceChoice.RECORDED,
    )

    /** Warm: 3 + 4 + 2.5 + 20 + 2 + 1.5 + 3 seconds. */
    private val warmSeconds = 36.0

    /** Recordings that take as long as they say, except [failing] (by file), which can't be played. */
    private class FakeClips(private val failing: Set<String> = emptySet()) : ClipPlayer {
        val played = mutableListOf<String>()
        var stops = 0
        private var playing: CompletableDeferred<Boolean>? = null

        override suspend fun play(voice: String, clip: MeditationClip): Boolean {
            if (clip.file in failing) return false
            val done = CompletableDeferred<Boolean>().also { playing = it }
            played += "$voice/${clip.file}"
            return withTimeoutOrNull((clip.seconds * 1000).toLong()) { done.await() } ?: true
        }

        override fun stop() {
            stops++
            playing?.complete(false)
        }
    }

    /** The phone's voice: takes [secondsEach] to read anything, and keeps what it read. */
    private class FakeVoice(private val secondsEach: Long) : Speaker {
        val said = mutableListOf<String>()
        private var reading: CompletableDeferred<Boolean>? = null

        override suspend fun say(text: String): Boolean {
            val done = CompletableDeferred<Boolean>().also { reading = it }
            said += text
            return withTimeoutOrNull(secondsEach * 1000) { done.await() } ?: true
        }

        override fun stop() {
            reading?.complete(false)
        }
    }

    /** A phone voice that takes the words and never reads them, or never says it has (some phones' engines). */
    private class SilentVoice : Speaker {
        var asked = 0
        private var reading: CompletableDeferred<Boolean>? = null
        override suspend fun say(text: String): Boolean {
            asked++
            return CompletableDeferred<Boolean>().also { reading = it }.await()
        }

        override fun stop() {
            reading?.complete(false)
        }
    }

    private class Counter : Chimes {
        var count = 0
        override suspend fun chime() {
            count++
        }
    }

    private fun TestScope.engine(
        clips: ClipPlayer? = FakeClips(),
        voice: Speaker? = null,
        choice: String = VoiceChoice.WARM,
        fadeOut: Boolean = false,
        chimes: Chimes = Counter(),
        ended: MutableList<PlayerState> = mutableListOf(),
    ) = MeditationEngine(meditation, clips, voice, chimes, { currentTime }, choice, fadeOut, onEnd = { ended += it })

    @Test
    fun `each recording plays to its end, then the pacer, then the quiet, with the time left from the recordings`() = runTest {
        val clips = FakeClips()
        val ended = mutableListOf<PlayerState>()
        val chimes = Counter()
        val e = engine(clips, chimes = chimes, ended = ended)
        assertEquals(warmSeconds, e.state.value.secondsLeft, 1e-9)
        e.start(this)
        runCurrent()
        assertEquals(1, chimes.count)
        assertTrue(e.state.value.speaking)
        // Counting down each second.
        advanceTimeBy(1_001)
        assertEquals(warmSeconds - 1, e.state.value.secondsLeft, 0.01)
        assertEquals("0:35 left", MeditationPlan.clockText(e.state.value.secondsLeft))
        // The recording (3 s), then its quiet (4 s): nothing playing meanwhile.
        advanceTimeBy(2_100)
        assertFalse(e.state.value.speaking)
        assertEquals(0, e.state.value.step)
        advanceTimeBy(4_000)
        assertEquals(1, e.state.value.step)
        assertNull(e.state.value.breath)
        // Its recording takes 2.5 s; the pacer follows.
        advanceTimeBy(2_500)
        val breath = e.state.value.breath
        assertNotNull(breath)
        assertEquals(BreathPhase.IN, breath!!.phase)
        assertEquals(warmSeconds - 9.6, e.state.value.secondsLeft, 0.15)
        advanceUntilIdle()
        assertEquals(listOf("warm/a1", "warm/a2", "warm/a3").map { it.padEnd(21, '0') + ".mp3" }, clips.played)
        val end = ended.single()
        assertTrue(end.finished)
        assertEquals(warmSeconds * 1000, end.activeMs.toDouble(), 300.0)
        assertEquals(Heard.CLIP, end.heard)
        assertFalse(end.wordsOnly)
        assertEquals(2, chimes.count)
        assertEquals(0.0, e.state.value.secondsLeft, 1e-9)
    }

    @Test
    fun `the time left is the chosen voice's recordings, the pacer and the quiet`() = runTest {
        assertEquals(warmSeconds, engine(choice = "warm").state.value.secondsLeft, 1e-9)
        // Soft: 4 + 4 + 3 + 20 + 2 + (not recorded softly: 1 s reading) + 3.
        assertEquals(37.0, engine(choice = "soft").state.value.secondsLeft, 1e-9)
        // Text only: reading time, 2 + 4 + 2.4 + 20 + 2 + 1 + 3.
        assertEquals(34.4, engine(choice = VoiceChoice.TEXT).state.value.secondsLeft, 1e-9)
        // A voice that's gone: the default.
        assertEquals("warm", engine(choice = "robot").state.value.voice)
    }

    @Test
    fun `a recording that can't play is read by the phone's voice instead, and the next one plays`() = runTest {
        val clips = FakeClips(failing = setOf(clip("a1", 0.0).file))
        val voice = FakeVoice(secondsEach = 5)
        val ended = mutableListOf<PlayerState>()
        val e = engine(clips, voice, ended = ended)
        e.start(this)
        advanceTimeBy(1_000)
        assertEquals(listOf(meditation.steps[0].say), voice.said)
        advanceTimeBy(5_000)
        assertEquals(Heard.DEVICE, e.state.value.heard)
        assertFalse(e.state.value.wordsOnly)
        advanceUntilIdle()
        assertEquals(1, voice.said.size)
        assertEquals(2, clips.played.size)
        assertEquals(Heard.CLIP, ended.single().heard)
        // 5 (the phone's voice) + 4 + 2.5 + 20 + 2 + 1.5 + 3.
        assertEquals(38_000.0, ended.single().activeMs.toDouble(), 300.0)
    }

    @Test
    fun `with neither, the words show for as long as the recording would have taken`() = runTest {
        val all = meditation.steps.mapNotNull { it.audio["warm"]?.file }.toSet()
        val ended = mutableListOf<PlayerState>()
        val e = engine(FakeClips(failing = all), voice = null, ended = ended)
        e.start(this)
        advanceTimeBy(1_000)
        assertEquals(Heard.WORDS, e.state.value.heard)
        assertTrue(e.state.value.wordsOnly)
        assertEquals(meditation.steps[0].say, e.state.value.say)
        advanceUntilIdle()
        assertTrue(ended.single().finished)
        assertEquals(warmSeconds * 1000, ended.single().activeMs.toDouble(), 300.0)

        // No recordings at all (nothing fetched, nothing to play them with): the same.
        val none = mutableListOf<PlayerState>()
        engine(clips = null, ended = none).start(this)
        advanceUntilIdle()
        assertEquals(warmSeconds * 1000, none.single().activeMs.toDouble(), 300.0)
    }

    @Test
    fun `a phone voice that never reads doesn't hold it up, and isn't asked again`() = runTest {
        val all = meditation.steps.mapNotNull { it.audio["warm"]?.file }.toSet()
        val voice = SilentVoice()
        val ended = mutableListOf<PlayerState>()
        val e = engine(FakeClips(failing = all), voice, ended = ended)
        e.start(this)
        runCurrent()
        // Twice the 2 s the words take to read, and 8 s more: then the words only, for what's left of the recording's 3 s (none).
        advanceTimeBy(12_100)
        assertEquals(Heard.WORDS, e.state.value.heard)
        advanceUntilIdle()
        assertEquals(1, voice.asked)
        // 12 + 4 + 2.5 + 20 + 2 + 1.5 + 3.
        assertEquals(45_000.0, ended.single().activeMs.toDouble(), 300.0)
    }

    @Test
    fun `text only shows each step for as long as it would take to read, and plays nothing`() = runTest {
        val clips = FakeClips()
        val ended = mutableListOf<PlayerState>()
        val e = engine(clips, FakeVoice(5), choice = VoiceChoice.TEXT, ended = ended)
        e.start(this)
        runCurrent()
        assertFalse(e.state.value.wordsOnly)
        assertFalse(e.state.value.speaking)
        advanceUntilIdle()
        assertTrue(clips.played.isEmpty())
        assertEquals(34_400.0, ended.single().activeMs.toDouble(), 300.0)
    }

    @Test
    fun `a pause stops the recording, and it plays again from the start on resuming`() = runTest {
        val clips = FakeClips()
        val ended = mutableListOf<PlayerState>()
        val e = engine(clips, ended = ended)
        e.start(this)
        advanceTimeBy(2_000)
        e.pause()
        runCurrent()
        assertEquals(PlayerPhase.PAUSED, e.state.value.phase)
        assertFalse(e.state.value.speaking)
        assertTrue(clips.stops >= 1)
        val left = e.state.value.secondsLeft
        advanceTimeBy(60_000)
        assertEquals(0, e.state.value.step)
        assertEquals(left, e.state.value.secondsLeft, 1e-9)
        e.resume()
        advanceUntilIdle()
        assertEquals(clips.played[0], clips.played[1])
        assertEquals(4, clips.played.size)
        // The minute paused doesn't count; the 2 s heard before it do.
        assertEquals((warmSeconds + 2) * 1000, ended.single().activeMs.toDouble(), 300.0)
    }

    @Test
    fun `changing the voice starts the words again in the new one, or shows them`() = runTest {
        val clips = FakeClips()
        val ended = mutableListOf<PlayerState>()
        val e = engine(clips, ended = ended)
        e.start(this)
        advanceTimeBy(1_000)
        e.setVoice("soft")
        assertEquals("soft", e.state.value.voice)
        // The soft recording's 4 s, from now, and the rest in the soft voice.
        assertEquals(37.0, e.state.value.secondsLeft, 0.01)
        advanceUntilIdle()
        assertEquals(listOf("warm/a1", "soft/b1", "soft/b2").map { it.padEnd(21, '0') + ".mp3" }, clips.played)
        // 1 + 4 + 4 + 3 + 20 + 2 + (no soft recording, no phone voice: 1 s of words) + 3.
        assertEquals(38_000.0, ended.single().activeMs.toDouble(), 300.0)

        val shown = mutableListOf<PlayerState>()
        val t = engine(FakeClips(), ended = shown)
        t.start(this)
        advanceTimeBy(1_000)
        t.setVoice(VoiceChoice.TEXT)
        assertFalse(t.state.value.wordsOnly)
        advanceUntilIdle()
        // 1 + 2 (the words, shown) + 4 + 2.4 + 20 + 2 + 1 + 3.
        assertEquals(35_400.0, shown.single().activeMs.toDouble(), 300.0)
    }

    @Test
    fun `stopping ends it there, not finished, with the time actually spent`() = runTest {
        val ended = mutableListOf<PlayerState>()
        val chimes = Counter()
        val clips = FakeClips()
        val e = engine(clips, chimes = chimes, ended = ended)
        e.start(this)
        advanceTimeBy(12_000)
        e.stop()
        advanceUntilIdle()
        val end = ended.single()
        assertFalse(end.finished)
        assertFalse(end.speaking)
        assertEquals(PlayerPhase.ENDED, end.phase)
        assertEquals(12_000L, end.activeMs)
        assertEquals(1, chimes.count)
        assertTrue(clips.stops >= 1)
        // Under a minute: nothing's kept.
        assertFalse(MeditationPlayback.keeps(end))
        assertTrue(MeditationPlayback.keeps(end.copy(activeMs = 60_000)))
        assertTrue(MeditationPlayback.keeps(end.copy(finished = true, activeMs = 5_000)))
        val session = MeditationPlayback.session(end.copy(activeMs = 90_000))
        assertEquals(1.5, session.minutes, 1e-9)
        assertEquals("breathing-5", session.meditationId)
        assertFalse(session.finished)
        // Stopping again changes nothing.
        e.stop()
        assertEquals(1, ended.size)
    }

    @Test
    fun `fading out leaves the last chime out, and the background sound is kept with the rest`() = runTest {
        val chimes = Counter()
        val e = MeditationEngine(meditation, FakeClips(), null, chimes, { currentTime }, "warm", fadeOut = true, sound = BackgroundSound.RAIN, soundLevel = SoundLevel.SOFTER)
        assertEquals(BackgroundSound.RAIN, e.state.value.sound)
        e.setSound(BackgroundSound.HUM)
        assertEquals(BackgroundSound.HUM, e.state.value.sound)
        assertEquals(SoundLevel.SOFTER, e.state.value.soundLevel)
        e.start(this)
        advanceUntilIdle()
        assertEquals(1, chimes.count)
        assertTrue(e.state.value.finished)
        assertTrue(e.state.value.fadeOut)
    }
}
