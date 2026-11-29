package com.health.app.ui.meditation

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The background sound made on the phone: soft rain and a low hum stay within bounds and well
 * under full scale, are soft rather than hissy, have no seams however they're drawn, and every fade
 * (in, out, pausing, ducking, changing sound) is smooth, so nothing clicks.
 */
class MeditationSoundTest {
    private val rate = MeditationSounds.RATE

    private fun samples(source: SoundSource, seconds: Double) = DoubleArray((seconds * rate).toInt()) { source.next() }

    private fun rms(x: DoubleArray) = sqrt(x.sumOf { it * it } / x.size)

    /** The average step from one sample to the next: large for hiss, small for something soft. */
    private fun roughness(x: DoubleArray) = (1 until x.size).sumOf { abs(x[it] - x[it - 1]) } / (x.size - 1)

    private fun maxStep(x: ShortArray, from: Int = 1, to: Int = x.size) = (maxOf(from, 1) until to).maxOf { abs(x[it] - x[it - 1]) }

    private fun render(mix: BackgroundMix, seconds: Double): ShortArray = ShortArray((seconds * rate).toInt()).also { mix.render(it) }

    /** A sound that's always [value], so what's heard is the fade itself. */
    private class Steady(private val value: Double) : SoundSource {
        override fun next() = value
    }

    @Test
    fun `rain and hum stay within bounds, centred, and about a third of full scale`() {
        for (sound in listOf(BackgroundSound.RAIN, BackgroundSound.HUM)) {
            val x = samples(MeditationSounds.source(sound)!!, 60.0)
            assertTrue("$sound bounded", x.all { abs(it) < 1.0 })
            val level = rms(x)
            assertTrue("$sound level $level", level in 0.2..0.45)
            assertTrue("$sound centred", abs(x.average()) < 0.05)
            // Never silent for long, never jumping to the edge.
            assertTrue("$sound peak", x.maxOf { abs(it) } < 0.95)
        }
        assertEquals(null, MeditationSounds.source(BackgroundSound.OFF))
    }

    @Test
    fun `rain is soft, not hiss, and the hum is softer still`() {
        val noise = Noise(3)
        val white = DoubleArray(rate * 10) { noise.white() }
        val rain = samples(SoftRain(), 10.0)
        val hum = samples(LowHum(), 10.0)
        val whiteRough = roughness(white) / rms(white)
        val rainRough = roughness(rain) / rms(rain)
        val humRough = roughness(hum) / rms(hum)
        assertTrue("rain $rainRough against white $whiteRough", rainRough < whiteRough / 4)
        assertTrue("hum $humRough", humRough < rainRough)
    }

    @Test
    fun `the hum swells and eases with a slow breath`() {
        val x = samples(LowHum(), LowHum.BREATH_SECONDS * 2)
        val second = rate
        val loudness = (0 until x.size / second).map { s -> rms(x.copyOfRange(s * second, (s + 1) * second)) }
        assertTrue(loudness.max() / loudness.min() > 1.3)
        // Each second's loudness close to the last: it breathes, it doesn't pulse.
        assertTrue(loudness.zipWithNext().all { (a, b) -> abs(a - b) / a < 0.3 })
    }

    @Test
    fun `there's no seam, however it's drawn`() {
        for (sound in listOf(BackgroundSound.RAIN, BackgroundSound.HUM)) {
            val whole = BackgroundMix(rate).apply { want(sound, 0.5, 0.0) }
            val all = render(whole, 20.0)
            val pieces = BackgroundMix(rate).apply { want(sound, 0.5, 0.0) }
            val drawn = ShortArray(all.size)
            var at = 0
            val sizes = intArrayOf(1024, 17, 3000, 512, 1, 4096)
            var i = 0
            while (at < drawn.size) {
                val n = minOf(sizes[i++ % sizes.size], drawn.size - at)
                val chunk = ShortArray(n)
                pieces.render(chunk)
                chunk.copyInto(drawn, at)
                at += n
            }
            assertArrayEquals("$sound", all, drawn)
        }
    }

    @Test
    fun `it fades in from silence over three seconds, smoothly, to exactly its level`() {
        val mix = BackgroundMix(rate) { Steady(1.0) }
        mix.want(BackgroundSound.RAIN, SoundLevel.QUIET.gain, BackgroundMix.FADE_IN_SECONDS)
        val out = render(mix, 4.0)
        val full = (SoundLevel.QUIET.gain * Short.MAX_VALUE).toInt()
        assertEquals(0, out[0].toInt())
        // Rising all the way, never by more than a hair at a time.
        assertTrue((1 until out.size).all { out[it] >= out[it - 1] })
        assertTrue(maxStep(out) <= 1)
        assertTrue(abs(out[(rate * 1.5).toInt()] - full / 2) <= 2)
        assertTrue(abs(out[rate * 3] - full) <= 1)
        assertTrue(out.drop(rate * 3 + 1).all { abs(it - full) <= 1 })
    }

    @Test
    fun `pausing mid-fade, resuming, ducking and stopping never jump`() {
        val mix = BackgroundMix(rate) { Steady(1.0) }
        mix.want(BackgroundSound.HUM, 0.2, 3.0)
        val parts = mutableListOf(render(mix, 1.2))
        // Paused part way in.
        mix.want(BackgroundSound.HUM, 0.0, BackgroundMix.PAUSE_SECONDS)
        parts += render(mix, 1.0)
        assertTrue(mix.silent)
        assertTrue(parts.last().takeLast(100).all { it.toInt() == 0 })
        mix.want(BackgroundSound.HUM, 0.2, 1.5)
        assertFalse(mix.silent)
        parts += render(mix, 2.0)
        mix.ducked = true
        parts += render(mix, 2.5)
        val ducked = parts.last().last()
        assertEquals(0.2 * BackgroundMix.DUCK * Short.MAX_VALUE, ducked.toDouble(), 3.0)
        mix.ducked = false
        parts += render(mix, 1.5)
        mix.want(BackgroundSound.OFF, 0.0, BackgroundMix.STOP_SECONDS)
        parts += render(mix, 2.0)
        assertTrue(mix.silent)
        val all = parts.reduce { a, b -> a + b }
        assertEquals(0, all.last().toInt())
        // At 0.2 of full scale, the steepest moment of any of it is a few steps of 32767.
        assertTrue("step ${maxStep(all)}", maxStep(all) <= 12)
    }

    @Test
    fun `changing the sound fades the old one out before the new one comes in`() {
        val made = mutableListOf<BackgroundSound>()
        val mix = BackgroundMix(rate) { s -> made += s; if (s == BackgroundSound.RAIN) Steady(1.0) else Steady(-1.0) }
        mix.want(BackgroundSound.RAIN, 0.2, 0.5)
        val rain = render(mix, 1.0)
        mix.want(BackgroundSound.HUM, 0.2, 0.5)
        val swap = render(mix, 3.0)
        val all = rain + swap
        assertEquals(listOf(BackgroundSound.RAIN, BackgroundSound.HUM), made)
        // Down to silence, then up the other way, without a jump anywhere.
        assertTrue(swap.any { it.toInt() == 0 })
        assertTrue(swap.last() < 0)
        assertTrue("step ${maxStep(all)}", maxStep(all) <= 12)
    }

    @Test
    fun `real rain and hum through a fade click no more than they do anyway`() {
        for (sound in listOf(BackgroundSound.RAIN, BackgroundSound.HUM)) {
            val mix = BackgroundMix(rate)
            mix.want(sound, SoundLevel.QUIET.gain, BackgroundMix.FADE_IN_SECONDS)
            val fadingIn = render(mix, 3.0)
            val steady = render(mix, 10.0)
            mix.want(sound, 0.0, BackgroundMix.FADE_OUT_SECONDS)
            val fadingOut = render(mix, 4.5)
            val limit = SoundLevel.QUIET.gain * Short.MAX_VALUE
            for (part in listOf(fadingIn, steady, fadingOut)) assertTrue(part.all { abs(it.toInt()) <= limit + 1 })
            assertTrue(abs(fadingIn.first().toInt()) <= 1)
            assertEquals(0, fadingOut.last().toInt())
            assertTrue(mix.silent)
            // No step bigger than the sound itself takes at full level, and those are small.
            val most = maxStep(steady)
            assertTrue("$sound steady $most", most < limit * 0.3)
            assertTrue("$sound in ${maxStep(fadingIn)} against $most", maxStep(fadingIn) <= most * 1.1 + 2)
            assertTrue("$sound out ${maxStep(fadingOut)} against $most", maxStep(fadingOut) <= most * 1.1 + 2)
        }
    }
}
