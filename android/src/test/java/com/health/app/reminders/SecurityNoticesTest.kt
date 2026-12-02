package com.health.app.reminders

import android.app.Application
import android.app.NotificationManager
import com.health.api.PasswordResetPending
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A password reset an admin started, as the phone's own notification: told once for each reset. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class SecurityNoticesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)

    @Test
    fun `which reset to tell of`() {
        val pending = PasswordResetPending(startedAt = 10, expiresAt = 20)
        assertEquals(pending, ResetNotices.toTell(pending, told = null))
        assertNull(ResetNotices.toTell(pending, told = 10))
        assertEquals(pending, ResetNotices.toTell(pending, told = 5))
        assertNull(ResetNotices.toTell(null, told = null))
    }

    @Test
    fun `a reset an admin started is told once`() {
        val notices = SecurityNotices(context)
        val pending = PasswordResetPending(startedAt = 1_000, expiresAt = 2_000)
        assertFalse(notices.tell(pending, canNotify = false))
        assertTrue(notices.tell(pending, canNotify = true))
        val posted = shadowOf(manager).allNotifications.single()
        assertEquals(ResetNotices.TITLE, posted.extras.getString("android.title"))
        assertFalse(notices.tell(pending, canNotify = true))
        // A new reset is told again; signing out forgets.
        assertTrue(notices.tell(pending.copy(startedAt = 3_000), canNotify = true))
        notices.clear()
        assertNull(notices.told())
    }
}
