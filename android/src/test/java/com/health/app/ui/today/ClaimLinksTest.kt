package com.health.app.ui.today

import com.health.api.AppPage
import com.health.api.Module
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.TimelineItem
import com.health.api.TimelineKind
import com.health.app.ui.isTab
import com.health.app.ui.tabOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A denied claim on Today opens that claim (which marks it seen); Claims sits under Care, Security under You. */
class ClaimLinksTest {
    private val all = Module.entries.toSet()

    @Test
    fun `a denied claim opens straight to it`() {
        val now = NowItem(
            "claim:k1", NowKind.CLAIM_DENIED, "A claim was denied", "Concord Hospital, Nov 3", page = AppPage.CLAIMS,
            action = NowAction("Open", NowAction.CLAIM_OPEN, mapOf("claimId" to "k1")),
        )
        assertEquals("claims/k1", TodayRows.route(now, all, "2026-11-30"))
        assertEquals("claims", TodayRows.route(now.copy(action = NowAction("Open", NowAction.CLAIM_OPEN)), all, "2026-11-30"))
        val day = TimelineItem("claim:k1", TimelineKind.CLAIM, at = 0, title = "A claim was denied", page = AppPage.CLAIMS, ref = "k1", allDay = true)
        assertEquals("claims/k1", TodayRows.route(day, all))
        assertEquals("claims", InsightLinks.target(AppPage.CLAIMS, all).route)
        assertEquals("Claims", InsightLinks.target(AppPage.CLAIMS, all).name)
    }

    @Test
    fun `claims are under Care, security under You, neither a tab`() {
        assertEquals("care", tabOf("claims"))
        assertEquals("care", tabOf("claims/{id}"))
        assertEquals("you", tabOf("security"))
        assertEquals("you", tabOf("security/two-factor"))
        assertFalse(isTab("claims"))
        assertFalse(isTab("security"))
    }
}
