package com.health.app.ui.ai

import com.health.api.AiFix
import com.health.api.AiFixKind
import com.health.api.AiInsight
import com.health.api.AiInsightFeedback
import com.health.api.AiInsightKind
import com.health.api.AiInsightSettings
import com.health.api.AiInsights
import com.health.api.AiModelSuggestion
import com.health.api.AiProviderKind
import com.health.api.AiStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NoticedLogicTest {
    private fun note(id: String, kind: AiInsightKind = AiInsightKind.TREND, at: Long = 1_000, model: String? = "qwen3.5:9b on 10.0.0.2", away: Long? = null, feedback: AiInsightFeedback? = null, fix: AiFix? = null) =
        AiInsight(id, kind, "Title $id", "Body", model = model, createdAt = at, updatedAt = at, dismissedAt = away, feedback = feedback, fix = fix)

    @Test
    fun bylineSaysWhoWroteIt() {
        assertEquals("Written by qwen3.5:9b on 10.0.0.2", Noticed.byline(note("a")))
        assertEquals("From the app's checks on your data (no AI)", Noticed.byline(note("b", AiInsightKind.DATA, model = null)))
        assertEquals("From the app's checks on your data (no AI)", Noticed.byline(note("c", model = null)))
    }

    @Test
    fun dataChecksFirstThenNewestAndPutAwayOnlyWhenAsked() {
        val list = listOf(note("old", at = 1), note("new", at = 5), note("data", AiInsightKind.DATA, at = 0), note("away", at = 9, away = 10))
        assertEquals(listOf("data", "new", "old"), Noticed.shown(list).map { it.id })
        assertEquals(listOf("data", "new", "old", "away"), Noticed.shown(list, showPutAway = true).map { it.id })
    }

    @Test
    fun bodyLineSaysWhatsThereOrWhyNot() {
        assertEquals("Your assistant's notes on your data, and checks for gaps and slips", Noticed.line(null))
        assertTrue(Noticed.line(AiInsights()).startsWith("Off."))
        val on = AiInsightSettings(enabled = true, dataChecks = true)
        assertEquals("1 note · 2 things to check in your data", Noticed.line(AiInsights(listOf(note("a"), note("b", AiInsightKind.DATA), note("c", AiInsightKind.DATA)), on)))
        assertEquals("2 notes", Noticed.line(AiInsights(listOf(note("a"), note("b"), note("c", away = 5)), on)))
        assertEquals("The assistant is paused", Noticed.line(AiInsights(settings = on, waiting = "The assistant is paused")))
        assertEquals("Nothing new: it looks again every few hours", Noticed.line(AiInsights(settings = on.copy(enabled = false))))
    }

    @Test
    fun whereSaysWhetherItLeavesTheServer() {
        assertEquals("", Noticed.where(AiInsights()))
        assertTrue(Noticed.where(AiInsights(model = "a-cloud-model", cloud = true)).contains("company's cloud: a summary"))
        assertTrue(Noticed.where(AiInsights(model = "qwen3.5:9b on 10.0.0.2", cloud = false)).contains("nothing goes to a company's cloud"))
    }

    @Test
    fun aFixThatChangesSomethingIsOnlyOfferedWithItsRef() {
        val delete = AiFix(AiFixKind.DELETE_MEASUREMENT, "Delete it", "Sure?", ref = "4")
        assertTrue(Noticed.changes(note("a", AiInsightKind.DATA, fix = delete)))
        assertFalse(Noticed.changes(note("b", AiInsightKind.DATA, fix = delete.copy(ref = null))))
        assertFalse(Noticed.changes(note("c", AiInsightKind.DATA, fix = AiFix(AiFixKind.OPEN, "Open"))))
        assertFalse(Noticed.changes(note("d", AiInsightKind.DATA, fix = delete, away = 3)))
    }

    @Test
    fun notificationsOnlyWhenOnAndOnlyOnce() {
        val data = AiInsights(listOf(note("a"), note("b"), note("c", away = 2), note("d", feedback = AiInsightFeedback.HELPFUL)), AiInsightSettings(enabled = true))
        assertTrue(Noticed.toTell(data, emptySet()).isEmpty())
        val on = data.copy(settings = data.settings.copy(notify = true))
        assertEquals(listOf("a", "b"), Noticed.toTell(on, emptySet()).map { it.id })
        assertEquals(listOf("b"), Noticed.toTell(on, setOf("a")).map { it.id })
        assertEquals(Noticed.KEEP, Noticed.remember((1..300).map { "$it" }, listOf("x")).size)
        assertEquals("Something to check in your data", Noticed.noticeTitle(note("e", AiInsightKind.DATA)))
        // A locked screen never says what it's about.
        assertFalse(Noticed.PRIVATE_TEXT.contains("Title"))
    }

    @Test
    fun modelFacts() {
        val m = AiModelSuggestion("qwen3.5:9b", "Qwen 3.5 9B", "6.6 GB", "Good", vision = true, contextK = 256)
        assertEquals("ollama pull qwen3.5:9b", Noticed.pull(m))
        assertEquals("6.6 GB · 256K context · sees photos", Noticed.facts(m))
        assertEquals("2.5 GB", Noticed.facts(m.copy(vision = false, contextK = null, download = "2.5 GB")))
    }

    @Test
    fun cloudAndSelfHostedAreSaidDifferently() {
        val cloud = AiStatus(available = true, provider = "OpenAI", providerKind = AiProviderKind.OPENAI, cloud = true)
        assertEquals("OpenAI", AiWhere.who(cloud))
        assertTrue(AiWhere.acknowledge(cloud).endsWith("is sent to OpenAI."))
        val local = AiStatus(available = true, provider = "This server's own model", providerKind = AiProviderKind.SELF_HOSTED, cloud = false, host = "192.168.1.20")
        assertEquals("your server's own model", AiWhere.who(local))
        assertEquals("I've read this, and I understand that what the assistant looks at goes to your server's own model at 192.168.1.20.", AiWhere.acknowledge(local))
        assertTrue(AiWhere.banner(local).contains("nothing goes to a company's cloud"))
        val own = local.copy(ownModel = true, provider = "Your own model")
        assertEquals("your own model", AiWhere.who(own))
        assertTrue(AiWhere.sensitive(own).contains("your own model"))
    }
}
