package com.health.api

import kotlinx.serialization.Serializable

/*
 * The assistant beyond questions: a person's own self-hosted model, "What your assistant noticed"
 * (insights from a short summary of their own data, every few hours, for those who turn it on),
 * the app's own data checks (gaps, duplicates, readings that can't be right: no AI, nothing leaves
 * the server), and help choosing a self-hosted model.
 */

// ---------------------------------------------------------------- A person's own model

/**
 * A person's own self-hosted model (GET/PUT/DELETE /api/ai/own-model), where the admin allows it:
 * sealed in their settings (under their own key where they have one). The key is never returned.
 */
@Serializable
data class AiOwnModel(
    val baseUrl: String = "",
    val model: String = "",
    val hasKey: Boolean = false,
    val vision: Boolean = false,
    /** Use it for everything the assistant does for them (questions and insights). */
    val use: Boolean = true,
)

/** Saving one's own model: [apiKey] null keeps the one saved, "" removes it. */
@Serializable
data class AiOwnModelInput(
    val baseUrl: String,
    val model: String,
    val apiKey: String? = null,
    val vision: Boolean = false,
    val use: Boolean = true,
)

// ---------------------------------------------------------------- Insights and data checks

/** A person's choices (GET/PUT /api/ai/insights/settings). All off until they turn them on. */
@Serializable
data class AiInsightSettings(
    /** "What your assistant noticed": the assistant reads a short summary of their data every few hours. */
    val enabled: Boolean = false,
    /** The app checks their data for gaps, duplicates and readings that can't be right. Stays on this server; no AI. */
    val dataChecks: Boolean = false,
    /** A phone notification for something new (discreet on a locked screen). */
    val notify: Boolean = false,
)

@Serializable
enum class AiInsightKind(val label: String) {
    TREND("A trend"),
    PATTERN("A pattern"),
    NUDGE("Worth trying"),
    CELEBRATION("Going well"),
    /** Found by the app's own checks: a gap, a duplicate, a reading that can't be right. */
    DATA("Your data"),
}

@Serializable
enum class AiInsightFeedback { HELPFUL, NOT_HELPFUL, FIXED }

/** What a data check's fix does: always asked first, through the endpoint that already does it. Never done on its own. */
@Serializable
enum class AiFixKind {
    /** DELETE /api/measurements/{ref}: a reading entered by hand. */
    DELETE_MEASUREMENT,
    /** DELETE /api/sleep/{ref}. */
    DELETE_SLEEP,
    /** DELETE /api/workouts/{ref}. */
    DELETE_WORKOUT,
    /** Nothing changes: opens [AiFix.page] to look. */
    OPEN,
}

@Serializable
data class AiFix(
    val kind: AiFixKind,
    /** The button: "Delete that entry". */
    val label: String,
    /** What the confirmation asks: "Delete the weight you entered on 2 Dec at 08:10 (7.5 kg)? This can't be undone." */
    val confirm: String? = null,
    /** The id the endpoint takes. */
    val ref: String? = null,
    val page: AppPage? = null,
)

/**
 * One thing noticed (GET /api/ai/insights). Kept sealed, the person's own: never shared with
 * viewers, never offered to AI connector links. [model] says which model wrote it (null: the app's
 * own data checks).
 */
@Serializable
data class AiInsight(
    val id: String,
    val kind: AiInsightKind,
    val title: String,
    val body: String,
    /** The feature it's about, where one. */
    val module: Module? = null,
    val page: AppPage? = null,
    val model: String? = null,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    val feedback: AiInsightFeedback? = null,
    val dismissedAt: Long? = null,
    val fix: AiFix? = null,
)

@Serializable
data class AiInsights(
    val insights: List<AiInsight> = emptyList(),
    val settings: AiInsightSettings = AiInsightSettings(),
    /** When it last looked (epoch ms). */
    val lastRunAt: Long? = null,
    /** Why insights aren't coming now, in words, where they aren't (the assistant paused, not set up…). */
    val waiting: String? = null,
    /** Who writes them: "qwen3.5:9b on 192.168.1.20". */
    val model: String? = null,
    /** Whether the model is in a company's cloud. */
    val cloud: Boolean = false,
)

/** Putting one away, or saying whether it helped (POST /api/ai/insights/{id}). */
@Serializable
data class AiInsightAction(val feedback: AiInsightFeedback? = null, val dismiss: Boolean = false)

// ---------------------------------------------------------------- Choosing a self-hosted model

/** One suggested open model for a self-hosted assistant. */
@Serializable
data class AiModelSuggestion(
    /** What Ollama calls it: "qwen3.5:9b". */
    val pull: String,
    val name: String,
    /** About how much it downloads. */
    val download: String,
    /** Why it suits this app: JSON, tool calling, context. */
    val why: String,
    val tools: Boolean = true,
    val vision: Boolean = false,
    /** Its context window, in thousands of tokens. */
    val contextK: Int? = null,
)

/** Suggestions for a machine with about [memory] of RAM (or a graphics card's memory). */
@Serializable
data class AiModelTier(val memory: String, val note: String, val models: List<AiModelSuggestion>)

/** GET /api/ai/models. */
@Serializable
data class AiModelGuide(
    /** When the suggestions were last checked (YYYY-MM-DD). */
    val checked: String,
    val tiers: List<AiModelTier>,
    val notes: List<String> = emptyList(),
    val sources: List<String> = emptyList(),
)

/** One check of a model test. */
@Serializable
data class AiModelCheck(val name: String, val passed: Boolean, val detail: String)

/**
 * A model test (POST /api/admin/ai/model-test, POST /api/ai/own-model/test): a made-up month, no
 * real data, through the chosen model, and how it did.
 */
@Serializable
data class AiModelTestResult(
    val ok: Boolean,
    val model: String,
    val millis: Long,
    val checks: List<AiModelCheck>,
    /** What to make of it, plainly. */
    val summary: String,
)
