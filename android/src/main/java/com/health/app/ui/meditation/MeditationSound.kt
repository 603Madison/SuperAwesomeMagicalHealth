package com.health.app.ui.meditation

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/*
 * The background sound under the voice, made on the phone as it plays (no audio files, nothing
 * downloaded), in plain Kotlin so it's tested without one. Each sound is worked out sample by
 * sample from where the last one left off, so there's no loop and no seam to hear; every change of
 * loudness is a smooth fade, so it never clicks. MeditationAudio's BackgroundSoundPlayer plays it.
 */

/** A sound, one sample at a time, about a third of full scale on average and never beyond it. */
interface SoundSource {
    fun next(): Double
}

/** A small fast random number source (xorshift), the same each time for the same seed, so it's tested. */
internal class Noise(seed: Long) {
    private var state = seed.takeIf { it != 0L } ?: 0x9E3779B97F4A7C15uL.toLong()

    /** Evenly between -1 and 1. */
    fun white(): Double {
        var x = state
        x = x xor (x shl 13)
        x = x xor (x ushr 7)
        x = x xor (x shl 17)
        state = x
        return (x ushr 11).toDouble() / (1L shl 53).toDouble() * 2.0 - 1.0
    }
}

/**
 * Soft rain: pink noise with its hiss rolled off, over a deeper brown noise, its loudness drifting
 * very slowly (as rain does), so it's like rain heard from indoors.
 */
class SoftRain(private val rate: Int = MeditationSounds.RATE, seed: Long = 7L) : SoundSource {
    private val noise = Noise(seed)
    private var b0 = 0.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var b3 = 0.0
    private var b4 = 0.0
    private var b5 = 0.0
    private var b6 = 0.0
    private var brown = 0.0
    private var low1 = 0.0
    private var low2 = 0.0
    private var n = 0L
    private val soften = exp(-2 * PI * 1_600.0 / rate)
    private val dull = exp(-2 * PI * 3_200.0 / rate)

    override fun next(): Double {
        val w = noise.white()
        // Pink noise (Paul Kellet's filter): even energy per octave.
        b0 = 0.99886 * b0 + w * 0.0555179
        b1 = 0.99332 * b1 + w * 0.0750759
        b2 = 0.96900 * b2 + w * 0.1538520
        b3 = 0.86650 * b3 + w * 0.3104856
        b4 = 0.55000 * b4 + w * 0.5329522
        b5 = -0.7616 * b5 - w * 0.0168980
        val pink = (b0 + b1 + b2 + b3 + b4 + b5 + b6 + w * 0.5362) * 0.11
        b6 = w * 0.115926
        // Brown noise: deeper, the rain's body.
        brown = (brown + 0.02 * w) / 1.02
        // The hiss rolled off, twice, so it's soft rather than sharp.
        low1 = soften * low1 + (1 - soften) * pink
        low2 = dull * low2 + (1 - dull) * low1
        val t = n++.toDouble() / rate
        val drift = 1.0 + 0.09 * sin(2 * PI * 0.071 * t) + 0.06 * sin(2 * PI * 0.13 * t + 1.3)
        return tanh((low2 * 1.3 + brown * 1.8) * drift)
    }
}

/**
 * A low hum: a soft open fifth on A (110 Hz and 165 Hz, with the octaves above, faintly, so a
 * phone's speaker carries it too) and a quiet second voice a shade apart that shimmers slowly with
 * it, swelling and easing once every ten seconds, about the length of a slow breath; with a breath
 * of brown noise under it so it isn't too pure.
 */
class LowHum(private val rate: Int = MeditationSounds.RATE, seed: Long = 11L) : SoundSource {
    private val noise = Noise(seed)
    private val tones = doubleArrayOf(110.0, 110.15, 164.81, 220.0, 329.63)
    private val loudness = doubleArrayOf(0.50, 0.07, 0.24, 0.12, 0.04)
    private val phases = DoubleArray(tones.size)
    private var breath = 0.0
    private var brown = 0.0

    override fun next(): Double {
        var tone = 0.0
        for (i in tones.indices) {
            tone += loudness[i] * sin(phases[i])
            phases[i] = (phases[i] + 2 * PI * tones[i] / rate) % (2 * PI)
        }
        val swell = 0.8 + 0.2 * sin(breath)
        breath = (breath + 2 * PI / (BREATH_SECONDS * rate)) % (2 * PI)
        brown = (brown + 0.02 * noise.white()) / 1.02
        return tanh((tone * swell + brown * 0.5) * 0.95)
    }

    companion object {
        const val BREATH_SECONDS = 10.0
    }
}

object MeditationSounds {
    const val RATE = 22_050

    fun source(sound: BackgroundSound, rate: Int = RATE): SoundSource? = when (sound) {
        BackgroundSound.OFF -> null
        BackgroundSound.RAIN -> SoftRain(rate)
        BackgroundSound.HUM -> LowHum(rate)
    }
}

/**
 * The background sound as it's heard: [sound] at [gain], faded smoothly to wherever it's asked to
 * go, a little quieter while the voice speaks ([ducked]). Asked for a different sound, it fades the
 * one playing to silence first, then brings the new one in. Asked from one thread ([want], [ducked])
 * and drawn on the sound's own ([render]).
 */
class BackgroundMix(private val rate: Int = MeditationSounds.RATE, private val make: (BackgroundSound) -> SoundSource? = { MeditationSounds.source(it, rate) }) {
    private data class Wanted(val sound: BackgroundSound, val gain: Double, val fadeSeconds: Double)

    @Volatile
    private var wanted = Wanted(BackgroundSound.OFF, 0.0, 0.0)

    /** A little quieter while a recording plays. */
    @Volatile
    var ducked: Boolean = false

    private var playing = BackgroundSound.OFF
    private var source: SoundSource? = null

    /** How loud it is now, and the fade it's in: from [from] to [to] over [length] samples, [done] of them so far. */
    @Volatile
    var gain = 0.0
        private set
    private var from = 0.0
    private var to = 0.0
    private var length = 0L
    private var done = 0L
    private var duck = 1.0
    private val duckStep = 1.0 - exp(-1.0 / (DUCK_SECONDS * rate))

    /** Asks for [sound] at [gain] (0 for silence), faded there over [fadeSeconds]. */
    fun want(sound: BackgroundSound, gain: Double, fadeSeconds: Double) {
        wanted = Wanted(sound, if (sound == BackgroundSound.OFF) 0.0 else gain.coerceIn(0.0, 1.0), fadeSeconds.coerceAtLeast(0.0))
    }

    /** Silent, and staying so: nothing to draw until it's asked for something. */
    val silent: Boolean get() = gain == 0.0 && to == 0.0 && done >= length && (wanted.gain == 0.0 || wanted.sound == BackgroundSound.OFF)

    private fun fade(target: Double, seconds: Double) {
        if (target == to && done < length) return
        if (target == gain && done >= length) {
            to = target
            return
        }
        from = gain
        to = target
        length = (seconds * rate).toLong().coerceAtLeast(1)
        done = 0
    }

    /** Fills [out] with what's heard next, a short block at a time, each following what's asked for then. */
    fun render(out: ShortArray, count: Int = out.size) {
        var at = 0
        while (at < count) {
            val end = minOf(count, at + BLOCK)
            follow()
            block(out, at, end)
            at = end
        }
    }

    private fun follow() {
        val w = wanted
        if (w.sound != playing) {
            // Another sound (or none): the one playing fades out first, quickly, and the new one comes in from silence.
            if (gain > 0.0 || done < length) fade(0.0, SWAP_SECONDS) else {
                playing = w.sound
                source = make(w.sound)
                fade(if (source == null) 0.0 else w.gain, w.fadeSeconds)
            }
        } else {
            fade(if (source == null) 0.0 else w.gain, w.fadeSeconds)
        }
    }

    private fun block(out: ShortArray, start: Int, end: Int) {
        val duckTo = if (ducked) DUCK else 1.0
        val src = source
        for (i in start until end) {
            val g = if (done < length) {
                done++
                val x = done.toDouble() / length
                // Smoothstep: starts and ends gently, so the fade itself is never heard as a step.
                from + (to - from) * x * x * (3 - 2 * x)
            } else to
            gain = g
            duck += (duckTo - duck) * duckStep
            val s = if (src == null || g == 0.0) 0.0 else src.next() * g * duck
            out[i] = (s * Short.MAX_VALUE).roundToInt().coerceIn(-Short.MAX_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    companion object {
        /** How much quieter it is while the voice speaks (about 4 dB). */
        const val DUCK = 0.62
        const val DUCK_SECONDS = 0.35

        /** Fading in at the start, out at the end, out on Stop, and in and out for pausing. */
        const val FADE_IN_SECONDS = 3.0
        const val FADE_OUT_SECONDS = 4.0
        const val STOP_SECONDS = 1.5
        const val PAUSE_SECONDS = 0.8
        const val SWAP_SECONDS = 0.8

        /** How often (in samples, about 12 ms) it looks at what's asked for. */
        const val BLOCK = 256
    }
}
