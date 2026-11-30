package com.health.app.reminders

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import com.health.api.Claim
import com.health.api.ClaimStatus
import com.health.api.ClaimType
import com.health.api.ClaimsSummary
import com.health.app.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate

/** New denials as the phone's own notifications: each once, never who gave the care on a locked screen. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class ClaimNoticesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val today = LocalDate.of(2026, 11, 30)

    private fun denied(id: String) = Claim(
        id, "c1", ClaimType.MEDICAL, ClaimStatus.DENIED, "Denied", serviceDate = "2026-11-03", provider = "Concord Hospital",
        what = "MRI of the knee", youOweCents = 182_000, insurer = "Anthem", deniedSeenAt = 5,
    )

    private fun posted(): List<Notification> = shadowOf(manager).allNotifications

    @Test
    fun `each new denial is told once, with a private lock-screen version`() {
        val notices = ClaimNotices(context)
        val summary = ClaimsSummary(2026, newDenials = listOf(denied("d1")), connected = true)
        assertEquals(1, notices.tell(summary, canNotify = true, today = today))
        assertEquals(0, notices.tell(summary, canNotify = true, today = today))
        val n = posted().single()
        assertEquals("A claim was denied", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Concord Hospital, 3 Nov · MRI of the knee · You owe $1,820.00", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(Notification.VISIBILITY_PRIVATE, n.visibility)
        assertEquals("A claim was denied", n.publicVersion.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Open the app to see it", n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertTrue(n.publicVersion.extras.getCharSequence(Notification.EXTRA_TEXT).toString().let { !it.contains("Concord") })
        assertEquals(ClaimNotices.CHANNEL, n.channelId)
        assertEquals("claims/d1", shadowOf(n.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_OPEN))
        assertEquals(listOf("d1"), notices.told())
        assertEquals("Insurance claims", manager.getNotificationChannel(ClaimNotices.CHANNEL).name.toString())

        // A second one comes: only it is told.
        assertEquals(1, notices.tell(summary.copy(newDenials = listOf(denied("d2"), denied("d1"))), canNotify = true, today = today))
        assertEquals(listOf("d1", "d2"), notices.told())
    }

    @Test
    fun `while the app is locked, the notification itself is discreet`() {
        ClaimNotices(context).tell(ClaimsSummary(2026, newDenials = listOf(denied("d1"))), canNotify = true, today = today, discreet = true)
        val n = posted().single()
        assertEquals("Open the app to see it", n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun `nothing is told without permission, or once it's opened or put away (it's kept to tell later)`() {
        val notices = ClaimNotices(context)
        assertEquals(0, notices.tell(ClaimsSummary(2026, newDenials = listOf(denied("d1"))), canNotify = false, today = today))
        assertTrue(notices.told().isEmpty())
        assertEquals(0, notices.tell(ClaimsSummary(2026, newDenials = listOf(denied("d1").copy(seenAt = 9))), canNotify = true, today = today))
        assertEquals(0, notices.tell(ClaimsSummary(2026, newDenials = listOf(denied("d1").copy(dismissedAt = 9))), canNotify = true, today = today))
        assertEquals(1, notices.tell(ClaimsSummary(2026, newDenials = listOf(denied("d1"))), canNotify = true, today = today))
        notices.clear()
        assertTrue(notices.told().isEmpty())
    }

    @Test
    fun `the bookkeeping keeps the newest few hundred`() {
        val many = (1..250).map { "c$it" }
        val kept = DenialNotices.remember(emptyList(), many)
        assertEquals(DenialNotices.KEEP, kept.size)
        assertEquals("c250", kept.last())
        assertEquals(listOf("a", "b"), DenialNotices.remember(listOf("a"), listOf("a", "b")))
        assertEquals(listOf("d2"), DenialNotices.toTell(listOf(denied("d1"), denied("d2")), setOf("d1")).map { it.id })
    }
}
