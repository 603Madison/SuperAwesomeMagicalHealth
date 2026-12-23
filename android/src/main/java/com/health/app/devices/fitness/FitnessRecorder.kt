package com.health.app.devices.fitness

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.health.api.WorkoutType
import com.health.app.MainActivity
import com.health.app.R
import com.health.app.attempt
import com.health.app.container
import com.health.app.devices.ble.BleException
import com.health.app.devices.ble.GattConnection
import com.health.app.devices.colmi.ColmiConduit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Whether the sensor being recorded is connected, and why not when there's a reason. */
data class FitnessLive(val connected: Boolean = false, val problem: String? = null)

/**
 * Records a workout from a paired fitness sensor: its own Bluetooth connection, each reading
 * handed to [FitnessStore]. When the sensor goes (out of reach, asleep between rides), it connects
 * again by itself, waiting a little longer each time. Stopping keeps the workout and sends it.
 */
class FitnessRecorder(
    private val context: Context,
    private val store: FitnessStore,
    private val scope: CoroutineScope,
    private val upload: suspend () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _live = MutableStateFlow(FitnessLive())
    val live: StateFlow<FitnessLive> = _live.asStateFlow()
    private var job: Job? = null

    val running: Boolean get() = job?.isActive == true

    /** Starts a [type] workout with the sensor [address], or carries on with the one under way. */
    @Synchronized
    fun start(address: String? = null, type: WorkoutType? = null): Boolean {
        if (job?.isActive == true) return true
        val recording = store.recording.value ?: run {
            val sensor = address?.let(store::sensor) ?: return false
            store.start(sensor.address, type ?: sensor.kind.workout, clock())
        } ?: return false
        job = scope.launch { record(recording.address) }
        return true
    }

    /** Stops: the workout is kept and (unless not [send]: signing out) sent. Returns whether there was one. */
    @Synchronized
    fun stop(send: Boolean = true): Boolean {
        job?.cancel()
        job = null
        val kept = store.stop(clock())
        _live.value = FitnessLive()
        if (send && kept) scope.launch { attempt { upload() }.onFailure { Log.w(TAG, "Couldn't send the workout", it) } }
        return kept
    }

    private suspend fun record(address: String) {
        var wait = FIRST_RETRY_MS
        while (true) {
            try {
                val sensor = store.sensor(address) ?: throw BleException("That sensor isn't paired any more")
                val gatt = GattConnection.connect(context, address, noun = "sensor")
                try {
                    FitnessProtocol.battery(attempt { gatt.read(FitnessProtocol.BATTERY_SERVICE, FitnessProtocol.BATTERY_LEVEL) }.getOrNull())
                        ?.let { level -> store.update(address) { it.copy(battery = level) } }
                    val listening = FitnessProtocol.measurements(sensor.kind).filter { gatt.has(sensor.kind.service, it) }
                    if (listening.isEmpty()) throw BleException("That doesn't seem to be a ${sensor.kind.label.lowercase()}")
                    listening.forEach { gatt.enableNotifications(sensor.kind.service, it) }
                    _live.value = FitnessLive(connected = true)
                    while (true) {
                        val n = withTimeoutOrNull(QUIET_MS) { gatt.notifications.receiveCatching().getOrNull() } ?: break
                        val reading = FitnessProtocol.decode(n.characteristic, n.value) ?: continue
                        wait = FIRST_RETRY_MS
                        store.record(reading, clock())
                    }
                } finally {
                    gatt.close()
                }
                _live.value = FitnessLive()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "The sensor's connection ended: ${e.javaClass.simpleName}")
                _live.value = FitnessLive(problem = (e as? BleException)?.message)
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
        }
    }

    companion object {
        private const val TAG = "FitnessRecorder"

        /** A sensor sends about every second; a bike sensor goes quiet when the wheel stops, so this is generous. */
        private const val QUIET_MS = 60_000L
        private const val FIRST_RETRY_MS = 2_000L
        private const val MAX_RETRY_MS = 30_000L
    }
}

/** A fitness sensor or machine found nearby. */
data class FoundSensor(val address: String, val name: String, val kind: SensorKind, val rssi: Int)

/** Looks for anything nearby offering one of the standard fitness profiles. */
object FitnessScanner {
    @SuppressLint("MissingPermission") // the Devices page asks first (ColmiConduit.hasPermission)
    fun scan(context: Context): Flow<FoundSensor> = callbackFlow {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
        if (scanner == null) {
            close(BleException(if (adapter == null) "This phone has no Bluetooth" else "Bluetooth is off"))
            return@callbackFlow
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val kind = SensorKind.of(result.scanRecord?.serviceUuids.orEmpty().map { it.uuid }) ?: return
                val name = result.scanRecord?.deviceName ?: attempt { result.device.name }.getOrNull()
                trySend(FoundSensor(result.device.address, name?.ifBlank { null } ?: kind.label, kind, result.rssi))
            }

            override fun onScanFailed(errorCode: Int) {
                close(BleException("Couldn't look for sensors ($errorCode)"))
            }
        }
        val filters = SensorKind.entries.map { ScanFilter.Builder().setServiceUuid(ParcelUuid(it.service)).build() }
        scanner.startScan(filters, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        awaitClose { attempt { scanner.stopScan(callback) } }
    }
}

/** Keeps the app going while a workout records, screen off: a foreground service with a Stop button. */
class FitnessService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = applicationContext.container
        if (intent?.action == ACTION_STOP) {
            c.fitnessRecorder.stop()
            finish()
            return START_NOT_STICKY
        }
        val shown = attempt { ServiceCompat.startForeground(this, NOTIFICATION, FitnessNotification.build(this, null), TYPE) }
        val address = intent?.getStringExtra(EXTRA_ADDRESS)
        val type = intent?.getStringExtra(EXTRA_TYPE)?.let { t -> WorkoutType.entries.firstOrNull { it.name == t } }
        val wanted = address != null || c.fitnessStore.recording.value != null
        if (shown.isFailure || !wanted || !c.settings.value.signedIn || !ColmiConduit.hasPermission(this) || !c.fitnessRecorder.start(address, type)) {
            shown.exceptionOrNull()?.let { Log.w(TAG, "Couldn't keep recording in the background", it) }
            if (c.fitnessStore.recording.value != null && !c.settings.value.signedIn) c.fitnessRecorder.stop(send = false)
            finish()
            return START_NOT_STICKY
        }
        watch()
        return START_STICKY
    }

    private fun watch() {
        if (watching?.isActive == true) return
        val c = applicationContext.container
        watching = scope.launch {
            launch {
                c.fitnessStore.recording.first { it == null }
                finish()
            }
            var shown: String? = null
            while (true) {
                attempt {
                    val lock = wakeLock ?: getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "health:fitness-recording")
                        ?.apply { setReferenceCounted(false) }?.also { wakeLock = it }
                    lock?.acquire(5 * 60_000L)
                }
                val text = FitnessNotification.words(c.fitnessStore.recording.value, c.fitnessRecorder.live.value, c.settings.value.units == com.health.api.Units.IMPERIAL)
                if (text != shown && NotificationManagerCompat.from(this@FitnessService).areNotificationsEnabled()) {
                    @Suppress("MissingPermission")
                    attempt { NotificationManagerCompat.from(this@FitnessService).notify(NOTIFICATION, FitnessNotification.build(this@FitnessService, text)) }
                    shown = text
                }
                delay(5_000)
            }
        }
    }

    private fun finish() {
        watching?.cancel()
        watching = null
        attempt { wakeLock?.takeIf { it.isHeld }?.release() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        attempt { wakeLock?.takeIf { it.isHeld }?.release() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FitnessService"
        const val ACTION_STOP = "com.health.app.fitness.STOP"
        private const val EXTRA_ADDRESS = "address"
        private const val EXTRA_TYPE = "type"
        const val NOTIFICATION = 4402
        private val TYPE = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0

        /** Starts a [type] workout with the sensor [address] (the app is on screen). */
        fun start(context: Context, address: String, type: WorkoutType): Boolean = attempt {
            ContextCompat.startForegroundService(
                context,
                Intent(context, FitnessService::class.java).putExtra(EXTRA_ADDRESS, address).putExtra(EXTRA_TYPE, type.name),
            )
        }.onFailure { Log.w(TAG, "Couldn't start recording", it) }.isSuccess

        /** Carries on with a workout the app was closed during. */
        fun resume(context: Context): Boolean = attempt {
            ContextCompat.startForegroundService(context, Intent(context, FitnessService::class.java))
        }.isSuccess

        fun stopIntent(context: Context): PendingIntent = PendingIntent.getService(
            context, NOTIFICATION, Intent(context, FitnessService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}

object FitnessNotification {
    private const val CHANNEL = "fitness-recording"

    fun words(recording: FitnessRecording?, live: FitnessLive, imperial: Boolean): String {
        val s = recording?.session ?: return "Recording your workout"
        val distance = FitnessText.distance(s.distanceM, imperial)
        return when {
            !live.connected -> "$distance · looking for your sensor…"
            else -> "$distance · ${FitnessText.live(s, imperial)}"
        }
    }

    fun build(context: Context, text: String?): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager != null && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Recording a workout", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows while a bike, running or fitness machine sensor records a workout, with a button to stop."
                    setSound(null, null)
                },
            )
        }
        val open = PendingIntent.getActivity(
            context, FitnessService.NOTIFICATION,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra(MainActivity.EXTRA_OPEN, "devices"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Recording a workout")
            .setContentText(text ?: "Connecting to your sensor…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .addAction(0, "Stop", FitnessService.stopIntent(context))
            .build()
    }
}
