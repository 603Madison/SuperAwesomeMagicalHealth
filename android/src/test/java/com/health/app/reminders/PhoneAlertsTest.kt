package com.health.app.reminders

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import com.health.api.AlertKind
import com.health.api.AlertLevel
import com.health.api.AlertSettings
import com.health.api.BloodPressure
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.ExtraAlerts
import com.health.api.GlucoseReading
import com.health.api.HealthAlert
import com.health.api.HealthAlerts
import com.health.api.IngestBatch
import com.health.api.Metric
import com.health.api.Sample
import com.health.api.UrgentRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The most urgent readings, checked on the phone while the server can't be reached: the server's
 * own thresholds (UrgentRulesAgreeTest checks those against the server's rules), the emergency
 * alarm as for the server's alerts, never twice for the same spell, and the server's alert for the
 * same thing, when it comes, sounding nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PhoneAlertsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private fun posted(): List<Notification> = shadowOf(manager).allNotifications

    private val minute = 60_000L
    private val now = 1_794_470_400_000L
    private val strap = DeviceInfo(DeviceKind.HEART_RATE_STRAP, "C0:FF:EE", "Polar H10")
    private val ring = DeviceInfo(DeviceKind.COLMI_RING, "30:36", "R02")
    private val cuff = DeviceInfo(DeviceKind.BP_MONITOR, "0B:9F", "Omron")
    private val meter = DeviceInfo(DeviceKind.GLUCOSE_METER, "1C:2D", "Contour")

    /** A reading a minute from [fromAgo] to [toAgo] minutes ago. */
    private fun heart(device: DeviceInfo, bpm: Double, fromAgo: Int = 60, toAgo: Int = 40) =
        IngestBatch(device, samples = (toAgo..fromAgo).map { Sample(Metric.HEART_RATE, now - it * minute, value = bpm) })

    private fun notices() = AlertNotices(context).let { it to PhoneAlerts(context, it) }

    @Test
    fun `a racing heart from a strap sounds the alarm once, and the server's alert for it sounds nothing`() {
        val (notices, phone) = notices()
        val told = phone.check(listOf(heart(strap, 162.0)), now, canNotify = true, discreet = false)
        assertEquals(1, told.size)
        assertEquals(AlertKind.HIGH_HEART_RATE, told.single().kind)
        assertTrue(told.single().advice.startsWith(UrgentRules.EMERGENCY))
        val alarm = posted().single()
        assertEquals(EmergencyAlarm.CHANNEL, alarm.channelId)
        assertEquals("Your heart rate stayed high at rest", alarm.extras.getString(Notification.EXTRA_TITLE))

        // The next sync, still offline, with more of the same readings: not again.
        assertTrue(phone.check(listOf(heart(strap, 162.0), heart(strap, 163.0, fromAgo = 39, toAgo = 30)), now + 5 * minute, true, false).isEmpty())
        assertEquals(1, posted().size)

        // Back online: the server tells of the same spell (its own id, starting a minute apart).
        val server = HealthAlert(
            "srv-1", AlertKind.HIGH_HEART_RATE, AlertLevel.URGENT, "Your heart rate stayed high at rest", "It was 158–165 bpm.", UrgentRules.EMERGENCY,
            start = told.single().start - minute, end = told.single().end, createdAt = now + 30 * minute,
        )
        assertEquals(0, notices.tell(HealthAlerts(listOf(server)), canNotify = true))
        assertEquals(1, posted().size)
        assertTrue("srv-1:URGENT" in notices.told())
        // Something else the server finds is told as ever.
        val other = server.copy(id = "srv-2", kind = AlertKind.LOW_OXYGEN, title = "Your blood oxygen read very low while you were resting")
        assertEquals(1, notices.tell(HealthAlerts(listOf(other)), canNotify = true))
    }

    @Test
    fun `one ring alone, or a high heart rate under the urgent line, sounds nothing`() {
        val (_, phone) = notices()
        assertTrue(phone.check(listOf(heart(ring, 165.0)), now, true, false).isEmpty())
        assertTrue(phone.check(listOf(heart(strap, 140.0)), now, true, false).isEmpty())
        assertTrue(posted().isEmpty())
        // Two devices agreeing is enough.
        assertEquals(1, phone.check(listOf(heart(ring, 158.0), heart(DeviceInfo(DeviceKind.PEBBLE, "P1", "Pebble"), 156.0)), now, true, false).size)
    }

    @Test
    fun `a cuff's 180 over 120 and a meter's very low glucose, where the person turned those alerts on`() {
        val (_, phone) = notices()
        val bp = IngestBatch(cuff, bloodPressure = listOf(BloodPressure(now - 20 * minute, 186, 104, source = "Omron")))
        val glucose = IngestBatch(meter, glucose = listOf(GlucoseReading(now - 10 * minute, 2.8)))
        // Off to start (as on the server): nothing.
        assertTrue(phone.check(listOf(bp, glucose), now, true, false).isEmpty())
        phone.rememberSettings(AlertSettings(extra = ExtraAlerts(bloodPressure = true, glucose = true)))
        val told = phone.check(listOf(bp, glucose), now, true, false)
        assertEquals(setOf(AlertKind.HIGH_BLOOD_PRESSURE, AlertKind.LOW_GLUCOSE), told.map { it.kind }.toSet())
        assertTrue(told.all { it.advice.contains("emergency number now") })
        // Alerts off altogether: nothing, ever.
        phone.clear()
        phone.rememberSettings(AlertSettings(enabled = false, extra = ExtraAlerts(bloodPressure = true, glucose = true)))
        assertTrue(phone.check(listOf(bp, glucose), now, true, false).isEmpty())
    }

    @Test
    fun `the same kind at about the same time is the same alert, and only an urgent one`() {
        val kept = listOf(PhoneAlertsLogic.Kept("high-heart:1", AlertKind.HIGH_HEART_RATE, now - 60 * minute, now - 40 * minute, now))
        fun server(kind: AlertKind, level: AlertLevel, start: Long) = HealthAlert("s", kind, level, "", "", "", start = start, end = start + 20 * minute, createdAt = now)
        assertTrue(PhoneAlertsLogic.matches(server(AlertKind.HIGH_HEART_RATE, AlertLevel.URGENT, now - 70 * minute), kept))
        assertFalse(PhoneAlertsLogic.matches(server(AlertKind.HIGH_HEART_RATE, AlertLevel.DOCTOR, now - 70 * minute), kept))
        assertFalse(PhoneAlertsLogic.matches(server(AlertKind.LOW_OXYGEN, AlertLevel.URGENT, now - 70 * minute), kept))
        // Hours later is another spell.
        assertFalse(PhoneAlertsLogic.matches(server(AlertKind.HIGH_HEART_RATE, AlertLevel.URGENT, now + 4 * 60 * minute), kept))
        // Kept three days, then let go.
        assertTrue(PhoneAlertsLogic.remember(kept, emptyList(), now + PhoneAlertsLogic.KEEP_MS).isNotEmpty())
        assertTrue(PhoneAlertsLogic.remember(kept, emptyList(), now + PhoneAlertsLogic.KEEP_MS + 1).isEmpty())
        assertEquals("phone-high-heart:1", PhoneAlertsLogic.id("high-heart:1"))
    }
}
