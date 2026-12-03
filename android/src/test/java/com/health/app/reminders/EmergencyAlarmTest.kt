package com.health.app.reminders

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioAttributes
import android.os.Looper
import com.health.api.AlertKind
import com.health.api.AlertLevel
import com.health.api.HealthAlert
import com.health.api.HealthAlerts
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The emergency alarm: only the emergency level sounds it; its channel; it repeats until seen and
 * at most two minutes; the test; turning it off or quiet for a while; and without the full-screen
 * page, a heads-up notification.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class EmergencyAlarmTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private var now = 1_794_470_400_000L

    private class FakeSound : AlarmSound {
        var playing = false
        var starts = 0
        override fun start() {
            playing = true
            starts++
        }
        override fun stop() {
            playing = false
        }
    }

    private val sound = FakeSound()
    private fun alarm(fullScreen: Boolean = true, dnd: Boolean = false) = EmergencyAlarm(context, { now }, sound, { dnd }, { fullScreen })

    private fun alert(id: String, level: AlertLevel = AlertLevel.URGENT) = HealthAlert(
        id, AlertKind.HIGH_BLOOD_PRESSURE, level, "Your blood pressure read very high", "It read 186/104, at 7:00 am today.",
        "If you have chest pain, shortness of breath, back pain, numbness or weakness, a change in your vision or trouble speaking, call your local emergency number now. Otherwise, sit quietly for 5 minutes and re-check.",
        start = 1_000, createdAt = 2_000,
    )

    private fun posted(): List<Notification> = shadowOf(manager).allNotifications
    private fun insistent(n: Notification) = n.flags and Notification.FLAG_INSISTENT != 0

    @Test
    fun `only the emergency level sounds it`() {
        AlertLevel.entries.forEach { level ->
            assertEquals(level == AlertLevel.URGENT, EmergencyLogic.sounds(level, armed = true, quietUntil = null, now = now, acknowledged = false))
        }
        val notices = AlertNotices(context, alarm())
        notices.tell(HealthAlerts(listOf(alert("d", AlertLevel.DOCTOR), alert("w", AlertLevel.WATCH))), canNotify = true)
        assertTrue(posted().none { it.channelId == EmergencyAlarm.CHANNEL || insistent(it) })
        assertEquals(0, sound.starts)
        notices.tell(HealthAlerts(listOf(alert("u"))), canNotify = true)
        assertEquals(1, posted().count { it.channelId == EmergencyAlarm.CHANNEL && insistent(it) })
    }

    @Test
    fun `its channel plays the alarm tone at alarm volume, vibrates hard, and is set to bypass Do Not Disturb`() {
        val id = alarm().channel()
        assertEquals(EmergencyAlarm.CHANNEL, id)
        val channel = manager.getNotificationChannel(id)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals(AudioAttributes.USAGE_ALARM, channel.audioAttributes.usage)
        assertTrue(channel.canBypassDnd())
        assertTrue(channel.shouldVibrate())
        assertArrayEquals(EmergencyLogic.VIBRATION, channel.vibrationPattern)
        assertEquals("Emergency health alerts", channel.name.toString())
        // Once the person gives Do Not Disturb access, a channel made after it, so the bypass sticks.
        assertEquals(EmergencyAlarm.CHANNEL_DND, alarm(dnd = true).channel())
        assertTrue(manager.getNotificationChannel(EmergencyAlarm.CHANNEL_DND).canBypassDnd())
    }

    @Test
    fun `it repeats until seen, then stays quiet, and is never sounded again`() {
        val a = alarm()
        val notices = AlertNotices(context, a)
        val u = alert("u")
        notices.tell(HealthAlerts(listOf(u)), canNotify = true)
        val loud = posted().single()
        assertTrue(insistent(loud))
        assertEquals(Notification.CATEGORY_ALARM, loud.category)
        assertEquals("An urgent health alert", loud.publicVersion.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("I've seen this", loud.actions.single().title.toString())
        assertTrue(a.isSounding("u"))
        // "I've seen this" (as the notification's button sends it).
        EmergencyAlarmReceiver().onReceive(context, Intent(EmergencyAlarm.ACTION_ACK).putExtra(EmergencyAlarm.EXTRA_ALERT, "u"))
        val quiet = posted().single()
        assertFalse(insistent(quiet))
        assertEquals(AlertNotices.CHANNEL_URGENT, quiet.channelId)
        assertFalse(a.isSounding("u"))
        assertTrue("u" in a.acknowledged())
        // A bad sync, or the told list forgotten (signing out and in): never again.
        notices.clear()
        notices.tell(HealthAlerts(listOf(u)), canNotify = true)
        assertTrue(posted().none(::insistent))
        assertFalse(a.sounds(u))
    }

    @Test
    fun `at most two minutes, then it stays without the sound`() {
        val a = alarm()
        a.post(alert("u"), discreet = false)
        val scheduled = shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm
        assertNotNull(scheduled)
        assertEquals(now + EmergencyLogic.CAP_MS, scheduled!!.triggerAtTime)
        EmergencyAlarmReceiver().onReceive(context, Intent(EmergencyAlarm.ACTION_CAP).putExtra(EmergencyAlarm.EXTRA_ALERT, "u"))
        assertFalse(insistent(posted().single()))
        assertFalse(a.isSounding("u"))
        assertNull(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)
        // Swiped away: gone.
        a.post(alert("v"), discreet = false)
        EmergencyAlarmReceiver().onReceive(context, Intent(EmergencyAlarm.ACTION_SWIPED).putExtra(EmergencyAlarm.EXTRA_ALERT, "v"))
        assertEquals(1, posted().size)
    }

    @Test
    fun `the test plays the real sound for a few seconds and shows the page, marked as a test`() {
        val a = alarm()
        a.test()
        assertTrue(sound.playing && a.testing)
        val started = shadowOf(context).nextStartedActivity
        assertEquals(EmergencyAlertActivity::class.java.name, started.component!!.className)
        assertTrue(started.getBooleanExtra(EmergencyAlertActivity.EXTRA_TEST, false))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(EmergencyLogic.TEST_MS))
        assertFalse(sound.playing || a.testing)
        // Stopped sooner from its page.
        a.test()
        a.stopTest()
        assertFalse(sound.playing)
        // Nothing posted, nothing kept.
        assertTrue(posted().isEmpty())
        assertTrue(a.acknowledged().isEmpty())
    }

    @Test
    fun `turned off, or quiet for a while, it's still an urgent notification`() {
        val a = alarm()
        val notices = AlertNotices(context, a)
        a.armed = false
        notices.tell(HealthAlerts(listOf(alert("off"))), canNotify = true)
        val plain = posted().single()
        assertEquals(AlertNotices.CHANNEL_URGENT, plain.channelId)
        assertFalse(insistent(plain))
        assertEquals(Notification.PRIORITY_HIGH, plain.priority)

        a.armed = true
        a.quietUntil = now + 3_600_000L
        assertFalse(a.sounds(alert("q")))
        now += 3_600_000L
        assertTrue(a.sounds(alert("q")))
        // The windows.
        val zone = ZoneId.of("America/New_York")
        val at = LocalDateTime.of(2026, 11, 12, 22, 30).atZone(zone).toInstant().toEpochMilli()
        assertEquals(at + 3_600_000L, EmergencyLogic.quietUntil(EmergencyLogic.Quiet.HOUR, at, zone))
        assertEquals(at + 8 * 3_600_000L, EmergencyLogic.quietUntil(EmergencyLogic.Quiet.EIGHT_HOURS, at, zone))
        assertEquals(LocalDateTime.of(2026, 11, 13, 7, 0).atZone(zone).toInstant().toEpochMilli(), EmergencyLogic.quietUntil(EmergencyLogic.Quiet.TOMORROW, at, zone))
        assertEquals("Quiet until 11:30 PM", EmergencyLogic.status(true, at + 3_600_000L, at, zone))
        assertEquals("Quiet until 7:00 AM tomorrow", EmergencyLogic.status(true, EmergencyLogic.quietUntil(EmergencyLogic.Quiet.TOMORROW, at, zone), at, zone))
        assertEquals("Off", EmergencyLogic.status(false, null, at, zone))
        assertEquals("On", EmergencyLogic.status(true, at - 1, at, ZoneOffset.UTC))
    }

    @Test
    fun `without the full-screen page, a heads-up notification`() {
        assertNotNull(alarm(fullScreen = true).post(alert("a"), discreet = false).fullScreenIntent)
        val headsUp = alarm(fullScreen = false).post(alert("b"), discreet = false)
        assertNull(headsUp.fullScreenIntent)
        assertTrue(insistent(headsUp))
        assertTrue(EmergencyLogic.fullScreen(33, allowed = false))
        assertFalse(EmergencyLogic.fullScreen(34, allowed = false))
        assertTrue(EmergencyLogic.fullScreen(34, allowed = true))
    }

    @Test
    fun `the page's words, a locked screen's, and the local emergency number`() {
        val page = EmergencyPage.of(alert("u"), discreet = false, number = "911")
        assertTrue(page.now.startsWith("If you have chest pain") && page.now.endsWith("call your local emergency number now."))
        val locked = EmergencyPage.of(alert("u"), discreet = true, number = "911")
        assertEquals("Urgent health alert", locked.title)
        assertFalse(locked.body.contains("186"))
        assertEquals(EmergencyLogic.GENERIC_NOW, locked.now)
        assertTrue(EmergencyPage.of(null, false, "112").test)
        assertEquals("911", EmergencyLogic.emergencyNumber("us"))
        assertEquals("999", EmergencyLogic.emergencyNumber("GB"))
        assertEquals("000", EmergencyLogic.emergencyNumber("AU"))
        assertEquals("112", EmergencyLogic.emergencyNumber("DE"))
        assertEquals("112", EmergencyLogic.emergencyNumber(null))
        // The app locked: the full-screen page doesn't carry what was found.
        val intent = EmergencyAlertActivity.intent(context, alert("u"), discreet = true)
        assertNull(intent.getStringExtra(EmergencyAlertActivity.EXTRA_TITLE))
    }
}
