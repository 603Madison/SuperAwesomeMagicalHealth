package com.health.app.reminders

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.health.api.AlertLevel
import com.health.api.HealthAlert
import com.health.api.isEmergency
import com.health.app.MainActivity
import com.health.app.R
import com.health.app.attempt
import com.health.app.ui.alerts.Alerts
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * The emergency alarm: for an alert whose advice says to call emergency services now (the
 * emergency level, AlertLevel.isEmergency: URGENT alone), the phone's notification sounds the
 * system alarm tone at alarm volume (USAGE_ALARM), vibrates hard, and repeats until the person
 * has seen it (opening it, or "I've seen this"), for at most two minutes; then it stays, quiet.
 * Over a locked screen it opens a calm full-screen page (EmergencyAlertActivity) where Android
 * allows it, and otherwise is a heads-up notification. Do Not Disturb lets it through only once
 * the person has given the app that access themselves. It's armed to start, on each phone; the
 * person can turn it off, or keep it quiet for a while, and a disarmed alarm is still an urgent,
 * high-priority notification. It never sounds for any other level, nor twice for one alert.
 */

/** The alarm's decisions, without Android: what sounds, for how long, and when it's quiet. */
object EmergencyLogic {
    /** The sound repeats until seen, for at most this long; then the notification stays, quiet. */
    const val CAP_MS = 2 * 60_000L

    /** "Test the alarm" plays it for this long. */
    const val TEST_MS = 5_000L

    /** A strong vibration: three long pulses, a pause, again. */
    val VIBRATION = longArrayOf(0, 900, 300, 900, 300, 900, 1200)

    /** Where the morning starts, for "until tomorrow morning". */
    val MORNING: LocalTime = LocalTime.of(7, 0)

    /** For a while the alarm is quiet: for an hour, for 8 hours, or until tomorrow morning. */
    enum class Quiet(val label: String) { HOUR("For an hour"), EIGHT_HOURS("For 8 hours"), TOMORROW("Until tomorrow morning") }

    /** When [quiet], chosen at [now], ends. */
    fun quietUntil(quiet: Quiet, now: Long, zone: ZoneId): Long = when (quiet) {
        Quiet.HOUR -> now + 3_600_000L
        Quiet.EIGHT_HOURS -> now + 8 * 3_600_000L
        Quiet.TOMORROW -> Instant.ofEpochMilli(now).atZone(zone).toLocalDate().plusDays(1).atTime(MORNING).atZone(zone).toInstant().toEpochMilli()
    }

    /** Armed, and not kept quiet just now. */
    fun armedNow(armed: Boolean, quietUntil: Long?, now: Long): Boolean = armed && (quietUntil == null || now >= quietUntil)

    /** Whether [level] sounds the alarm: the emergency level only, armed, and not one already seen. */
    fun sounds(level: AlertLevel, armed: Boolean, quietUntil: Long?, now: Long, acknowledged: Boolean): Boolean =
        level.isEmergency && armedNow(armed, quietUntil, now) && !acknowledged

    /** Whether the full-screen page may open: Android 14 and later ask the person ([allowed]); before that, always. */
    fun fullScreen(sdk: Int, allowed: Boolean): Boolean = sdk < 34 || allowed

    /** Where it stands, in a line: "On", "Off", "Quiet until 3:40 PM". */
    fun status(armed: Boolean, quietUntil: Long?, now: Long, zone: ZoneId): String = when {
        !armed -> "Off"
        quietUntil != null && now < quietUntil -> {
            val at = Instant.ofEpochMilli(quietUntil).atZone(zone)
            val time = at.format(DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH))
            if (at.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) "Quiet until $time" else "Quiet until $time tomorrow"
        }
        else -> "On"
    }

    /**
     * The local emergency number for a country (ISO 3166 two letters), for the dialler (never
     * dialled for the person). 112 works from mobiles across Europe and in many other places.
     */
    fun emergencyNumber(country: String?): String = when (country?.uppercase(Locale.ROOT)) {
        "US", "CA", "MX", "PR", "PH" -> "911"
        "GB", "IE", "HK", "MY" -> "999"
        "SG" -> "995"
        "AU" -> "000"
        "NZ" -> "111"
        "JP", "KR", "TW" -> "119"
        "CN" -> "120"
        "IN" -> "112"
        "ZA" -> "112"
        "BR" -> "192"
        else -> "112"
    }

    /** What to do now, from an alert's advice: its sentence about emergency services. */
    fun emergencySentence(advice: String): String =
        advice.split(Regex("(?<=\\.) ")).firstOrNull { "emergency" in it.lowercase() }?.trim() ?: GENERIC_NOW

    /** Over a locked screen, nothing about what was found: what to do, in general. */
    const val GENERIC_NOW = "If someone is very unwell, confused, struggling to breathe or has chest pain, call your local emergency number now."
}

/** The alarm's sound: the system alarm tone at alarm volume, with the vibration. Replaced in tests. */
interface AlarmSound {
    fun start()
    fun stop()
}

/** The phone's own alarm tone (or ringtone, without one), looping at alarm volume, and the vibration. */
class RingtoneAlarmSound(private val context: Context) : AlarmSound {
    private var ringtone: Ringtone? = null

    override fun start() {
        stop()
        ringtone = attempt {
            RingtoneManager.getRingtone(context, EmergencyAlarm.toneUri())?.apply {
                audioAttributes = EmergencyAlarm.ALARM_AUDIO
                isLooping = true
                play()
            }
        }.getOrNull()
        attempt { vibrator()?.vibrate(VibrationEffect.createWaveform(EmergencyLogic.VIBRATION, 0)) }
    }

    override fun stop() {
        attempt { ringtone?.stop() }
        ringtone = null
        attempt { vibrator()?.cancel() }
    }

    @Suppress("DEPRECATION")
    private fun vibrator(): Vibrator? = context.getSystemService(Vibrator::class.java)
}

class EmergencyAlarm(
    private val context: Context,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sound: AlarmSound = RingtoneAlarmSound(context),
    /** Whether the person gave the app Do Not Disturb access. */
    private val dndAccess: () -> Boolean = { context.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true },
    /** Whether Android lets the app open a full-screen page (Android 14 and later ask the person). */
    private val fullScreenAccess: () -> Boolean = {
        if (Build.VERSION.SDK_INT >= 34) context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true else true
    },
) {
    private val prefs = context.getSharedPreferences("emergency-alarm", Context.MODE_PRIVATE)

    /** Armed (on to start). */
    var armed: Boolean
        get() = prefs.getBoolean(ARMED, true)
        set(value) = prefs.edit { putBoolean(ARMED, value) }

    /** Quiet until then, though armed. */
    var quietUntil: Long?
        get() = prefs.getLong(QUIET, 0L).takeIf { it > 0 }
        set(value) = prefs.edit { if (value == null) remove(QUIET) else putLong(QUIET, value) }

    fun armedNow(): Boolean = EmergencyLogic.armedNow(armed, quietUntil, clock())

    fun dndAllowed(): Boolean = attempt { dndAccess() }.getOrDefault(false)

    fun fullScreenAllowed(): Boolean = EmergencyLogic.fullScreen(Build.VERSION.SDK_INT, attempt { fullScreenAccess() }.getOrDefault(false))

    /** Whether Android 14's full-screen permission applies on this phone. */
    val asksForFullScreen: Boolean get() = Build.VERSION.SDK_INT >= 34

    /** The alerts already seen (by id): never sounded again, whatever a sync brings. */
    fun acknowledged(): Set<String> = prefs.getString(SEEN, null)?.split('\n')?.filter { it.isNotBlank() }?.toSet().orEmpty()

    /** Whether [alert] sounds the alarm now. */
    fun sounds(alert: HealthAlert): Boolean = EmergencyLogic.sounds(alert.level, armed, quietUntil, clock(), alert.id in acknowledged())

    /**
     * The channel the alarm goes out on. Do Not Disturb's bypass only sticks on a channel made after
     * the person gave the access, so there's a second channel for then.
     */
    fun channel(): String {
        val manager = context.getSystemService(NotificationManager::class.java)
        val id = if (dndAllowed()) CHANNEL_DND else CHANNEL
        if (manager != null && manager.getNotificationChannel(id) == null) {
            manager.createNotificationChannel(
                NotificationChannel(id, "Emergency health alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "A loud alarm, even on silent, when a reading could need care now. Turn it off or test it in Health alerts."
                    setSound(toneUri(), ALARM_AUDIO)
                    enableVibration(true)
                    vibrationPattern = EmergencyLogic.VIBRATION
                    setBypassDnd(true)
                    lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                },
            )
        }
        return id
    }

    /**
     * Sounds the alarm for [alert]: on the alarm's channel, repeating (insistent) until it's seen or
     * [EmergencyLogic.CAP_MS] has passed; the full-screen page where it's allowed, else heads-up.
     * [discreet]: the app is locked, so only "An urgent health alert" shows. Returns the notification.
     */
    fun post(alert: HealthAlert, discreet: Boolean): Notification {
        val channel = channel()
        val id = AlertNotices.id(alert)
        val title = if (discreet) Alerts.privateTitle(alert.level) else alert.title
        val text = if (discreet) AlertNotices.PRIVATE_TEXT else Alerts.firstSentence(alert.body)
        val builder = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setWhen(alert.createdAt)
            .setShowWhen(true)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(false)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(channel, alert.level))
            .setVibrate(EmergencyLogic.VIBRATION)
            .setContentIntent(openAlerts(id))
            .setDeleteIntent(broadcast(ACTION_SWIPED, alert.id, id + 1))
            .addAction(0, "I've seen this", broadcast(ACTION_ACK, alert.id, id + 2))
        if (fullScreenAllowed()) builder.setFullScreenIntent(fullScreen(alert, discreet, id), true)
        val notification = builder.build().apply { flags = flags or Notification.FLAG_INSISTENT }
        @Suppress("MissingPermission") // the caller checked (AlertNotices.tell's canNotify)
        NotificationManagerCompat.from(context).notify(id, notification)
        prefs.edit { putString(sounding(alert.id), listOf(id.toString(), title, text).joinToString(SEP)) }
        scheduleCap(alert.id, id)
        return notification
    }

    /** The person saw it (opened it, "I've seen this", "I'm OK", or put it away): quiet, and never sounded again. */
    fun acknowledge(alertId: String, keep: Boolean = true) {
        prefs.edit { putString(SEEN, (acknowledged().toList().filterNot { it == alertId } + alertId).takeLast(KEPT).joinToString("\n")) }
        quiet(alertId, keep)
    }

    /** Two minutes on, unseen: it stays, without the sound. */
    fun capReached(alertId: String) = quiet(alertId, keep = true)

    /** Stops the sound: the notification is taken away and, with [keep], put back quietly (an urgent one stays until swiped). */
    private fun quiet(alertId: String, keep: Boolean) {
        val stored = prefs.getString(sounding(alertId), null)?.split(SEP) ?: return
        prefs.edit { remove(sounding(alertId)) }
        cancelCap(alertId)
        val id = stored[0].toIntOrNull() ?: return
        val manager = NotificationManagerCompat.from(context)
        manager.cancel(id)
        if (!keep || stored.size < 3) return
        AlertNotices.channels(context)
        val quiet = NotificationCompat.Builder(context, AlertNotices.CHANNEL_URGENT)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(stored[1])
            .setContentText(stored[2])
            .setStyle(NotificationCompat.BigTextStyle().bigText(stored[2]))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion(AlertNotices.CHANNEL_URGENT, AlertLevel.URGENT))
            .setContentIntent(openAlerts(id))
            .build()
        @Suppress("MissingPermission")
        attempt { manager.notify(id, quiet) }
    }

    /** Whether [alertId]'s alarm is still sounding (posted, and not seen or capped yet). */
    fun isSounding(alertId: String): Boolean = prefs.contains(sounding(alertId))

    /**
     * "Test the alarm": the real sound and vibration for [EmergencyLogic.TEST_MS], and the
     * full-screen page, marked as a test ([stopTest] stops it sooner). Nothing is sent or kept.
     */
    fun test() {
        stopTest()
        sound.start()
        testing = true
        val stop = Runnable { stopTest() }
        testStop = stop
        handler.postDelayed(stop, EmergencyLogic.TEST_MS)
        attempt { context.startActivity(EmergencyAlertActivity.testIntent(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** Whether the test is playing. */
    @Volatile var testing: Boolean = false
        private set

    fun stopTest() {
        testStop?.let(handler::removeCallbacks)
        testStop = null
        if (testing) sound.stop()
        testing = false
    }

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var testStop: Runnable? = null

    // ---- Intents ----

    private fun publicVersion(channel: String, level: AlertLevel): Notification =
        NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(Alerts.privateTitle(level)).setContentText(AlertNotices.PRIVATE_TEXT).build()

    private fun openAlerts(id: Int): PendingIntent = PendingIntent.getActivity(
        context, id,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra(MainActivity.EXTRA_OPEN, "alerts"),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun fullScreen(alert: HealthAlert, discreet: Boolean, id: Int): PendingIntent = PendingIntent.getActivity(
        context, id + 3,
        EmergencyAlertActivity.intent(context, alert, discreet).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun broadcast(action: String, alertId: String, code: Int): PendingIntent = PendingIntent.getBroadcast(
        context, code,
        Intent(context, EmergencyAlarmReceiver::class.java).setAction(action).putExtra(EXTRA_ALERT, alertId),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun capIntent(alertId: String): PendingIntent = broadcast(ACTION_CAP, alertId, ("emergency-cap:$alertId").hashCode())

    private fun scheduleCap(alertId: String, id: Int) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val at = clock() + EmergencyLogic.CAP_MS
        attempt {
            if (Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, capIntent(alertId))
            else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, capIntent(alertId))
        }
    }

    private fun cancelCap(alertId: String) {
        attempt { context.getSystemService(AlarmManager::class.java)?.cancel(capIntent(alertId)) }
    }

    companion object {
        const val CHANNEL = "health-alerts-emergency"

        /** The same, made once the person gave Do Not Disturb access (so its bypass sticks). */
        const val CHANNEL_DND = "health-alerts-emergency-dnd"
        const val ACTION_ACK = "com.health.app.EMERGENCY_ACK"
        const val ACTION_CAP = "com.health.app.EMERGENCY_CAP"

        /** Swiped away: seen, and gone. */
        const val ACTION_SWIPED = "com.health.app.EMERGENCY_SWIPED"
        const val EXTRA_ALERT = "alert"
        private const val ARMED = "armed"
        private const val QUIET = "quiet_until"
        private const val SEEN = "acknowledged"
        private const val KEPT = 200
        private const val SEP = "\u001f"
        private fun sounding(alertId: String) = "sounding:$alertId"

        /** Alarm volume: it plays even with media or the ringer turned down. */
        val ALARM_AUDIO: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        /** The phone's alarm tone; its ringtone or notification sound where it has none. */
        fun toneUri(): Uri? = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
    }
}
