package com.health.server.modules

import com.health.api.MeditationClip
import com.health.api.MeditationVoice
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.security.MessageDigest

/**
 * The meditations' recorded voices. Every step is read once, ahead of time, by Kokoro-82M (an
 * open, Apache-2.0 speech model, run offline by `tools/meditation-audio/render.py`), and the
 * recordings ship in the server's jar under `meditation-audio/`. The server only serves them: it
 * runs no speech model and contacts no voice service.
 *
 * Each recording is named by a hash of everything that makes it ([RENDER], the voice's settings and
 * the words), so a changed script, voice or setting is a new file, and a file never changes.
 * `manifest.json` beside them says how long each one plays. Changing a script means running the
 * tool again; `MeditationTest` fails until it has.
 */
object MeditationAudio {
    /**
     * A recorded voice: [kokoro] is the model's voice, read at [speed] in [lang], each sentence
     * rendered on its own and joined with [sentenceGap] seconds of quiet, for a calm pace.
     */
    data class Voice(
        val id: String,
        val label: String,
        val kokoro: String,
        val speed: Double,
        val lang: String,
        val sentenceGap: Double,
    ) {
        val api get() = MeditationVoice(id, label)
    }

    /** The voices, the default first. Ids are stable: apps keep the one chosen. */
    val VOICES = listOf(
        Voice("warm", "Warm", kokoro = "af_bella", speed = 0.88, lang = "en-us", sentenceGap = 0.9),
        Voice("soft", "Soft, almost a whisper", kokoro = "af_nicole", speed = 1.05, lang = "en-us", sentenceGap = 0.6),
    )

    val DEFAULT = VOICES.first()

    private val BY_ID = VOICES.associateBy { it.id }

    fun voice(id: String?): Voice? = id?.let { BY_ID[it] }

    /** How every recording is made; part of each file's name, so changing any of it renders them all again. */
    object Render {
        const val MODEL = "kokoro-82m-v1.0"
        const val SAMPLE_RATE = 24_000
        const val BITRATE_KBPS = 32
        /** Loudness of the speech itself (RMS over the voiced parts), in dBFS; peaks stay under [PEAK_DBFS]. */
        const val SPEECH_DBFS = -20.0
        const val PEAK_DBFS = -1.5
        /** Quiet before the first word and after the last, in seconds. */
        const val LEAD = 0.15
        const val TAIL = 0.35
        const val VERSION = 1
    }

    val RENDER = with(Render) { "$MODEL ${SAMPLE_RATE}Hz mono mp3 ${BITRATE_KBPS}k speech $SPEECH_DBFS peak $PEAK_DBFS lead $LEAD tail $TAIL v$VERSION" }

    /** The sentences a step is read in, each rendered on its own. */
    fun sentences(text: String): List<String> = text.trim().split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }

    /** The recording of [text] in [voice]: 16 hex characters of a hash of how it's made, then ".mp3". */
    fun fileFor(voice: Voice, text: String): String {
        val key = "$RENDER\n${voice.id} ${voice.kokoro} ${voice.speed} ${voice.lang} ${voice.sentenceGap}\n${text.trim()}"
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return hash.take(8).joinToString("") { "%02x".format(it) } + ".mp3"
    }

    val FILE = Regex("[0-9a-f]{16}\\.mp3")

    /** `manifest.json`: how each recording was made, and how long each plays, by voice and file. */
    @Serializable
    data class Manifest(val render: String = "", val voices: Map<String, Map<String, Double>> = emptyMap())

    const val RESOURCES = "meditation-audio"

    val manifest: Manifest by lazy {
        val text = MeditationAudio::class.java.classLoader.getResource("$RESOURCES/manifest.json")?.readText()
        text?.let { Json { ignoreUnknownKeys = true }.decodeFromString(Manifest.serializer(), it) } ?: Manifest()
    }

    /** [text]'s recording in [voice], if it's been made with today's settings. */
    fun clip(voice: Voice, text: String): MeditationClip? {
        if (manifest.render != RENDER) return null
        val file = fileFor(voice, text)
        return manifest.voices[voice.id]?.get(file)?.let { MeditationClip(file, it) }
    }

    /** Whether [file] is one of [voice]'s recordings. */
    fun has(voice: Voice, file: String): Boolean = FILE.matches(file) && manifest.render == RENDER && manifest.voices[voice.id]?.containsKey(file) == true
}
