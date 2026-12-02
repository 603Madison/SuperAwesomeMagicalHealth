package com.health.server

import com.health.server.modules.MeditationAudio
import com.health.server.modules.Meditations
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File

private val PrettyJson = Json { prettyPrint = true }

/**
 * Writes the meditation scripts as JSON for `tools/meditation-audio/render.py`, which records them
 * (`./gradlew :server:meditationScripts`). The Kotlin scripts stay the one source of truth: this
 * says what to record (every voice, every different thing said, and the file each goes in) and how,
 * and the tool only renders it.
 */
fun main(args: Array<String>) {
    val out = File(args.firstOrNull() ?: "build/meditation-scripts.json")
    val r = MeditationAudio.Render
    val json = buildJsonObject {
        put("render", MeditationAudio.RENDER)
        putJsonObject("settings") {
            put("model", r.MODEL)
            put("sampleRate", r.SAMPLE_RATE)
            put("bitrateKbps", r.BITRATE_KBPS)
            put("speechDbfs", r.SPEECH_DBFS)
            put("peakDbfs", r.PEAK_DBFS)
            put("lead", r.LEAD)
            put("tail", r.TAIL)
            put("version", r.VERSION)
        }
        putJsonArray("voices") {
            MeditationAudio.VOICES.forEach { v ->
                add(buildJsonObject {
                    put("id", v.id); put("label", v.label); put("kokoro", v.kokoro); put("speed", v.speed)
                    put("lang", v.lang); put("sentenceGap", v.sentenceGap)
                })
            }
        }
        putJsonArray("clips") {
            MeditationAudio.VOICES.forEach { v ->
                Meditations.SAYINGS.forEach { say ->
                    add(buildJsonObject {
                        put("voice", v.id)
                        put("file", MeditationAudio.fileFor(v, say))
                        put("text", say)
                        put("sentences", JsonArray(MeditationAudio.sentences(say).map { JsonPrimitive(it) }))
                    })
                }
            }
        }
        // For the tool's summary of how long each one runs.
        putJsonArray("meditations") {
            Meditations.ALL.forEach { m ->
                add(buildJsonObject {
                    put("id", m.id); put("minutes", m.minutes)
                    put("steps", buildJsonArray {
                        m.steps.forEach { s ->
                            add(buildJsonObject {
                                put("say", s.say); put("pauseSeconds", s.pauseSeconds); put("pacerSeconds", Meditations.pacerSeconds(s))
                                put("breath", s.breath != null)
                            })
                        }
                    })
                })
            }
        }
    }
    out.parentFile?.mkdirs()
    out.writeText(PrettyJson.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), json) + "\n")
    println("Wrote ${out.absolutePath}")
}
