package com.health.app.ui.ai

import com.health.api.AiFixKind
import com.health.api.AiInsight
import com.health.api.AiInsightKind
import com.health.api.AiInsights
import com.health.api.AiModelSuggestion
import com.health.api.AiStatus

/*
 * Body › What your assistant noticed, and the app's own checks on the data: the words around them
 * in plain Kotlin, so they're tested without a phone (the web's are lib/noticed.ts: keep them in
 * step). The person's own: never shown while viewing a share.
 */
object Noticed {
    const val TITLE = "What your assistant noticed"
    const val ROUTE = "body/noticed"
    const val OWN_MODEL_ROUTE = "assistant/own-model"

    const val NOTES_HELP =
        "Every few hours, when there's something new, the assistant reads a short summary of the features you let it see, " +
            "and points out a trend, a pattern or something going well. Each note is checked: only numbers from your own data, " +
            "never a diagnosis or medicine advice."
    const val CHECKS_HELP =
        "The app itself looks for a device that stopped sending, something entered twice, or a reading that can't be right. " +
            "No AI: nothing leaves this server. It never changes anything without asking."
    const val NOTIFY_HELP = "A notification when there's something new. A locked screen only says there's a note."
    const val DISCLAIMER = "These notes can be wrong, and they aren't medical advice. Anything that worries you is worth raising with your clinician."

    fun kindLabel(kind: AiInsightKind): String = kind.label

    /** Who it's from: the model that wrote it, or the app's own checks (no AI). */
    fun byline(i: AiInsight): String =
        if (i.kind == AiInsightKind.DATA || i.model.isNullOrBlank()) "From the app's checks on your data (no AI)" else "Written by ${i.model}"

    /** Shown: those not put away (data checks first, then newest), then, if asked, those put away. */
    fun shown(insights: List<AiInsight>, showPutAway: Boolean = false): List<AiInsight> {
        val order = compareBy<AiInsight> { if (it.kind == AiInsightKind.DATA) 0 else 1 }.thenByDescending { it.updatedAt }
        val live = insights.filter { it.dismissedAt == null }.sortedWith(order)
        val away = insights.filter { it.dismissedAt != null }.sortedWith(order)
        return if (showPutAway) live + away else live
    }

    /** Body's row: what's there now, or why nothing is coming, in one line. */
    fun line(data: AiInsights?): String {
        if (data == null) return "Your assistant's notes on your data, and checks for gaps and slips"
        val s = data.settings
        if (!s.enabled && !s.dataChecks) return "Off. Turn on notes from your assistant, or the app's own checks on your data"
        val live = data.insights.filter { it.dismissedAt == null }
        val fixes = live.count { it.kind == AiInsightKind.DATA }
        val notes = live.size - fixes
        val parts = buildList {
            if (notes > 0) add("$notes ${if (notes == 1) "note" else "notes"}")
            if (fixes > 0) add("$fixes thing${if (fixes == 1) "" else "s"} to check in your data")
        }
        if (parts.isNotEmpty()) return parts.joinToString(" · ")
        if (s.enabled && !data.waiting.isNullOrBlank()) return data.waiting!!
        return "Nothing new: it looks again every few hours"
    }

    /** Where it's written and whether that leaves the server, plainly; empty without a model. */
    fun where(data: AiInsights): String {
        val model = data.model?.takeIf { it.isNotBlank() } ?: return ""
        return if (data.cloud) "Written by $model, in a company's cloud: a summary of the features you allowed goes there every few hours."
        else "Written by $model, on a machine your server's admin (or you) runs: nothing goes to a company's cloud."
    }

    /** Whether a fix changes something (asked first) rather than only opening a page. */
    fun changes(i: AiInsight): Boolean = i.fix != null && i.fix!!.kind != AiFixKind.OPEN && i.fix!!.ref != null && i.dismissedAt == null

    /** "ollama pull qwen3.5:9b". */
    fun pull(s: AiModelSuggestion): String = "ollama pull ${s.pull}"

    /** "3.3 GB · 256K context · sees photos". */
    fun facts(s: AiModelSuggestion): String = listOfNotNull(
        s.download,
        s.contextK?.let { "${it}K context" },
        "sees photos".takeIf { s.vision },
    ).joinToString(" · ")

    // ---- The phone's own notification (no push service) ----

    const val NOTICE_TITLE = "Your assistant noticed something"
    const val DATA_NOTICE_TITLE = "Something to check in your data"
    /** What a locked screen (or a locked app) shows: never what it's about. */
    const val PRIVATE_TEXT = "Open the app to see it"

    /** How many told ids are kept (the newest). */
    const val KEEP = 200

    /** The notes to tell of: only with notifications on, new (not seen, not put away) and not told yet. */
    fun toTell(data: AiInsights, told: Set<String>): List<AiInsight> =
        if (!data.settings.notify) emptyList()
        else data.insights.filter { it.id !in told && it.dismissedAt == null && it.feedback == null }

    fun noticeTitle(i: AiInsight): String = if (i.kind == AiInsightKind.DATA) DATA_NOTICE_TITLE else NOTICE_TITLE

    /** [told] with [ids] added, oldest first, at most [KEEP]. */
    fun remember(told: List<String>, ids: List<String>): List<String> = (told + ids).distinct().takeLast(KEEP)
}

/** The assistant's destination, in words for its notices: a company, or a self-hosted model. */
object AiWhere {
    /** "Anthropic", "your server's own model", "your own model". */
    fun who(status: AiStatus): String = when {
        status.cloud -> status.provider
        status.ownModel -> "your own model"
        else -> "your server's own model"
    }

    /** The checkbox under the notice. */
    fun acknowledge(status: AiStatus): String =
        if (status.cloud) "I've read this, and I understand that what the assistant looks at is sent to ${status.provider}."
        else "I've read this, and I understand that what the assistant looks at goes to ${who(status)}${status.host?.let { " at $it" } ?: ""}."

    fun sensitive(status: AiStatus): String = "I understand that what these private features hold will be sent to ${who(status)} when it looks at them."

    fun photo(status: AiStatus): String =
        "With Food allowed, you can snap a photo of a meal to estimate what's in it. That photo goes to ${who(status)} only when you take one, and isn't kept on your server."

    /** The chat's one line on where questions go. */
    fun banner(status: AiStatus): String =
        if (status.cloud) "Questions and what it looks at go to ${status.provider}."
        else "Runs on ${who(status)}${status.host?.let { " at $it" } ?: ""}: nothing goes to a company's cloud."
}
