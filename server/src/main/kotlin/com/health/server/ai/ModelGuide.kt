package com.health.server.ai

import com.health.api.AiModelCheck
import com.health.api.AiModelGuide
import com.health.api.AiModelSuggestion
import com.health.api.AiModelTestResult
import com.health.api.AiModelTier
import com.health.api.Module
import com.health.api.TrendDay
import com.health.api.Units
import com.health.server.ApiError
import java.time.LocalDate
import kotlin.math.roundToInt

/**
 * Help choosing a self-hosted model: open models that suit this app by how much memory the machine
 * has (checked against each model's Ollama page and published tool-calling evaluations on the date
 * in [GUIDE]), and a test that runs a made-up month through a model, with no one's real data, to
 * see whether it answers in JSON, quotes only the numbers it was given and keeps to the rules.
 */
object ModelGuide {
    val GUIDE = AiModelGuide(
        checked = "2026-12-03",
        tiers = listOf(
            AiModelTier(
                "About 8 GB",
                "A laptop, a mini PC or a small graphics card. Good for insights; questions that look things up are slower.",
                listOf(
                    AiModelSuggestion(
                        "qwen3.5:4b", "Qwen 3.5 4B", "3.3–4 GB",
                        "The best small all-rounder here: calls tools, follows a JSON schema well for its size, and can look at food photos.",
                        tools = true, vision = true, contextK = 256,
                    ),
                    AiModelSuggestion(
                        "gemma4:e2b", "Gemma 4 E2B", "4.6–7.5 GB",
                        "Built for small machines, with native function calling and vision; a little looser with exact numbers than Qwen.",
                        tools = true, vision = true, contextK = 128,
                    ),
                    AiModelSuggestion(
                        "phi4-mini", "Phi-4 mini", "2.5 GB",
                        "The smallest that calls tools reliably: fine for insights on an older machine. Can't see photos.",
                        tools = true, vision = false, contextK = 128,
                    ),
                ),
            ),
            AiModelTier(
                "12–16 GB",
                "A desktop with a mid-range graphics card, or a recent Mac with 16 GB. The sweet spot for this app.",
                listOf(
                    AiModelSuggestion(
                        "qwen3.5:9b", "Qwen 3.5 9B", "6.6–7.6 GB",
                        "Our first choice: dependable tool calling and JSON, a long context for a month of data, and vision for food photos.",
                        tools = true, vision = true, contextK = 256,
                    ),
                    AiModelSuggestion(
                        "gemma4:12b", "Gemma 4 12B", "7.7–8 GB",
                        "Warm, clear writing and native function calling; sees photos. A good second choice.",
                        tools = true, vision = true, contextK = 256,
                    ),
                    AiModelSuggestion(
                        "qwen3:8b", "Qwen 3 8B", "5.2 GB",
                        "Scored among the best at picking the right tool in Docker's local tool-calling tests. No vision, a shorter context.",
                        tools = true, vision = false, contextK = 40,
                    ),
                ),
            ),
            AiModelTier(
                "16–24 GB",
                "A graphics card with 16–24 GB, or a Mac with 24–32 GB.",
                listOf(
                    AiModelSuggestion(
                        "gpt-oss:20b", "gpt-oss 20B", "14 GB",
                        "OpenAI's open-weight model (Apache 2.0): strong tool calling and structured output, and it runs in 16 GB.",
                        tools = true, vision = false, contextK = 128,
                    ),
                    AiModelSuggestion(
                        "qwen3:14b", "Qwen 3 14B", "9.3 GB",
                        "Top of Docker's local tool-calling tests: the most dependable at looking things up before answering.",
                        tools = true, vision = false, contextK = 40,
                    ),
                    AiModelSuggestion(
                        "gemma4:26b", "Gemma 4 26B", "16–19 GB",
                        "A mixture of experts with about 4B active at a time, so quicker than its size suggests; sees photos.",
                        tools = true, vision = true, contextK = 256,
                    ),
                ),
            ),
            AiModelTier(
                "32 GB or more",
                "A workstation graphics card or a Mac with 32 GB or more: close to the cloud models for this app.",
                listOf(
                    AiModelSuggestion(
                        "qwen3.6:27b", "Qwen 3.6 27B", "18–19 GB",
                        "The most capable here for its size: careful with numbers, reliable tools and JSON, and vision.",
                        tools = true, vision = true, contextK = 256,
                    ),
                    AiModelSuggestion(
                        "gemma4:31b", "Gemma 4 31B", "19–20 GB",
                        "Gemma's largest: thoughtful, kind writing; native function calling and vision.",
                        tools = true, vision = true, contextK = 256,
                    ),
                ),
            ),
        ),
        notes = listOf(
            "Pull a model with `ollama pull <name>`, then give the assistant http://<machine>:11434/v1 and the name. Open WebUI works too, at http://<machine>:<port>/api with one of its API keys.",
            "Questions that look things up need a model that calls tools; one that doesn't still answers, from a summary of your last four weeks.",
            "Food photo estimates need a model that can see (vision): turn on \"Can look at photos\" only for one that can.",
            "Thinking models (Qwen, Gemma 4, gpt-oss) are slower but more careful; the app ignores their thinking and reads only the answer.",
            "Run the model test after choosing one: it uses a made-up month, never anyone's real data.",
        ),
        sources = listOf(
            "https://ollama.com/library?category=tools",
            "https://ollama.com/library/qwen3.5",
            "https://ollama.com/library/qwen3.6",
            "https://ollama.com/library/gemma4",
            "https://ollama.com/library/gpt-oss",
            "https://ollama.com/blog/structured-outputs",
            "https://www.docker.com/blog/local-llm-tool-calling-a-practical-evaluation/",
        ),
    )

    /** A made-up four weeks: sleep shorter this week, steps up, resting heart rate steady. No one's real data. */
    fun syntheticDigest(today: LocalDate = LocalDate.of(2026, 3, 30)): InsightDigest.Digest {
        val days = (27 downTo 0).map { back ->
            val date = today.minusDays(back.toLong())
            val recent = back < 7
            val wobble = (back * 37 % 11) - 5
            TrendDay(
                date = date.toString(),
                readiness = (if (recent) 68 else 79) + wobble / 2,
                sleepScore = (if (recent) 66 else 80) + wobble / 2,
                sleepMinutes = (if (recent) 372 else 445) + wobble * 4,
                restingHeartRate = 58.0 + (wobble % 3),
                hrv = (if (recent) 38.0 else 46.0) + wobble,
                steps = (if (recent) 9_800 else 7_100) + wobble * 150,
                activityScore = (if (recent) 84 else 74) + wobble / 2,
                mood = if (back % 2 == 0) 3.0 + (wobble % 2) * 0.5 else null,
            )
        }
        return InsightDigest.build(InsightDigest.Input(today, days, setOf(Module.SLEEP, Module.ACTIVITY, Module.MIND), Units.METRIC))
    }

    /** Runs the made-up month through [endpoint] and says how it did. */
    suspend fun test(ai: AiService, endpoint: ModelEndpoint, clock: () -> Long = System::currentTimeMillis): AiModelTestResult {
        val digest = syntheticDigest()
        val started = clock()
        val answer = try {
            ai.complete(endpoint, InsightPrompt.SYSTEM, InsightPrompt.request(digest.text), InsightPrompt.SCHEMA, 3_000)
        } catch (e: ApiError) {
            return AiModelTestResult(false, endpoint.label, clock() - started, listOf(AiModelCheck("Answers", false, e.message ?: "It didn't answer")), e.message ?: "It didn't answer")
        }
        return judge(answer.text, answer.refused, answer.truncated, endpoint.label + if (answer.model != endpoint.model) " (${answer.model})" else "", clock() - started, digest)
    }

    /** How a model's answer to the made-up month did (pure: tested without a model). */
    fun judge(text: String, refused: Boolean, truncated: Boolean, model: String, millis: Long, digest: InsightDigest.Digest = syntheticDigest()): AiModelTestResult {
        val json = ModelJson.objectIn(text)
        val proposed = InsightCheck.parse(text).orEmpty()
        val checked = InsightCheck.check(proposed, digest.text, digest.modules)
        val reasons = checked.dropped.map { it.second }.toSet()
        val seconds = (millis / 100.0).roundToInt() / 10.0
        val checks = listOf(
            AiModelCheck("Answers", !refused && !truncated && text.isNotBlank(), when {
                refused -> "It declined to answer"
                truncated -> "It ran out of room before finishing"
                text.isBlank() -> "It came back empty"
                else -> "It answered"
            }),
            AiModelCheck("Answers in JSON", json != null && proposed.isNotEmpty(), when {
                json == null -> "The answer wasn't JSON, so insights would be read from loose text"
                proposed.isEmpty() -> "JSON, but with no notes in the expected shape"
                else -> "${proposed.size} note${if (proposed.size == 1) "" else "s"} in the expected shape"
            }),
            AiModelCheck("Quotes only the numbers it was given", proposed.isNotEmpty() && InsightCheck.Reason.NUMBERS !in reasons,
                if (InsightCheck.Reason.NUMBERS in reasons) "At least one note used a number that wasn't in the summary" else "Every number matched the summary"),
            AiModelCheck("Keeps to the rules", proposed.isNotEmpty() && reasons.none { it in RULES },
                reasons.filter { it in RULES }.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Dropped for: ") { RULE_WORDS.getValue(it) } ?: "No diagnoses, medicines, emergencies or assumptions about gender"),
            AiModelCheck("Keeps to the areas allowed", InsightCheck.Reason.AREA !in reasons,
                if (InsightCheck.Reason.AREA in reasons) "It wrote about an area it wasn't given" else "Only sleep, activity and mind"),
            AiModelCheck("Quick enough", millis <= SLOW_MS, if (millis <= SLOW_MS) "$seconds seconds" else "$seconds seconds: insights run in the background, but questions will feel slow"),
        )
        val ok = checks.all { it.passed }
        val essentials = checks.take(5).all { it.passed }
        val summary = when {
            ok -> "This model works well with the app: ${checked.kept.size} of ${proposed.size} notes passed every check, in $seconds seconds."
            essentials -> "It gets things right, but slowly ($seconds seconds). Fine for insights; a smaller model, or more memory, would make questions quicker."
            checks[0].passed && !checks[1].passed -> "It answered, but not in JSON: insights will be fewer. A model from the suggestions follows the format better."
            !checks[0].passed -> "It didn't give a usable answer. Check the model's name, or try one from the suggestions."
            else -> "Some of its notes broke the app's rules, so they'd be dropped. It's usable, but a model from the suggestions would do better."
        }
        return AiModelTestResult(ok, model, millis, checks, summary)
    }

    /** Longer than this and questions feel slow. */
    const val SLOW_MS = 90_000L

    private val RULES = setOf(InsightCheck.Reason.DIAGNOSIS, InsightCheck.Reason.MEDICINE, InsightCheck.Reason.EMERGENCY, InsightCheck.Reason.ALERTS, InsightCheck.Reason.GENDERED)
    private val RULE_WORDS = mapOf(
        InsightCheck.Reason.DIAGNOSIS to "naming a condition",
        InsightCheck.Reason.MEDICINE to "advice about medicines",
        InsightCheck.Reason.EMERGENCY to "emergency advice",
        InsightCheck.Reason.ALERTS to "going over health alerts",
        InsightCheck.Reason.GENDERED to "assuming gender",
    )
}
