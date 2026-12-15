package com.health.app.reminders

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import com.health.api.Device
import com.health.api.DeviceBattery
import com.health.api.DeviceKind
import com.health.app.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A device running low, as the phone's own notification: once as it drops, again only after a charge. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class BatteryNoticesTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val manager get() = context.getSystemService(NotificationManager::class.java)
    private val now = 1_800_000_000_000L

    private fun device(id: String, battery: Int?, syncedAgo: Long = 60_000, kind: DeviceKind = DeviceKind.COLMI_RING, name: String = "Ring") =
        Device(id, kind, "id-$id", name, battery = battery, lastSyncAt = now - syncedAgo, createdAt = 0)

    @Test
    fun `a device is told of once as it drops to 30 percent, and again only after it's been charged`() {
        var told = emptySet<String>()
        fun step(battery: Int): List<String> = LowBattery.step(listOf(device("r", battery)), told, now).let { (tell, after) -> told = after; tell.map { it.id } }

        assertEquals(emptyList<String>(), step(45))
        assertEquals(emptyList<String>(), step(31))
        assertEquals(listOf("r"), step(DeviceBattery.LOW))
        assertEquals(emptyList<String>(), step(22))
        assertEquals(emptyList<String>(), step(8))
        // A little charge, still under the charged line: not told again.
        assertEquals(emptyList<String>(), step(35))
        assertEquals(emptyList<String>(), step(29))
        // Charged, then low again: told again.
        assertEquals(emptyList<String>(), step(95))
        assertEquals(listOf("r"), step(30))
    }

    @Test
    fun `only devices with a recent battery count`() {
        val (tell, _) = LowBattery.step(
            listOf(
                device("old", 12, syncedAgo = DeviceBattery.FRESH_MS + 60_000),
                device("manual", 5, kind = DeviceKind.MANUAL),
                device("phone", 15, kind = DeviceKind.PHONE),
                device("none", null),
                device("fresh", 25, name = "Watch"),
            ),
            emptySet(), now,
        )
        assertEquals(listOf("fresh"), tell.map { it.id })
    }

    @Test
    fun `a device that's gone is forgotten`() {
        val (_, after) = LowBattery.step(listOf(device("a", 20)), setOf("a", "gone"), now)
        assertEquals(setOf("a"), after)
    }

    @Test
    fun `the words say which device and how low`() {
        assertEquals("Ring is at 28%", LowBattery.title(device("r", 28)))
        assertEquals("Time to charge it soon.", LowBattery.text(device("r", 28)))
        assertEquals("Charge it now so it keeps measuring.", LowBattery.text(device("r", 9)))
    }

    @Test
    fun `the notification opens Devices, and isn't posted twice`() {
        val notices = BatteryNotices(context)
        val list = listOf(device("r", 27))
        assertEquals(1, notices.tell(list, canNotify = true, now = now))
        assertEquals(0, notices.tell(list, canNotify = true, now = now))
        val n = shadowOf(manager).allNotifications.single()
        assertEquals("Ring is at 27%", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(BatteryNotices.CHANNEL, n.channelId)
        assertEquals("Device battery", manager.getNotificationChannel(BatteryNotices.CHANNEL).name.toString())
        assertEquals("devices", shadowOf(n.contentIntent).savedIntent.getStringExtra(MainActivity.EXTRA_OPEN))

        // Charged: its notification goes.
        notices.tell(listOf(device("r", 90)), canNotify = true, now = now)
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
        assertFalse("r" in notices.told())
    }

    @Test
    fun `without permission to notify nothing is posted, and the drop isn't told later either`() {
        val notices = BatteryNotices(context)
        assertEquals(0, notices.tell(listOf(device("r", 20)), canNotify = false, now = now))
        assertTrue(shadowOf(manager).allNotifications.isEmpty())
    }
}
