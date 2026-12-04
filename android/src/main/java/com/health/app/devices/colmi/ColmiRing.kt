package com.health.app.devices.colmi

import com.health.app.attempt
import com.health.app.devices.ble.GattConnection
import com.health.app.devices.ble.Notification
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

/** How a ring answered a request. */
@Serializable
enum class Answer {
    /** The whole reply came. */
    COMPLETE,

    /** Some of it came before the time ran out (rings can be terse): what came is kept. */
    PARTIAL,

    /** The ring said it can't (the reply's error flag). */
    REFUSED,

    /** Nothing came back in time: older rings and firmwares don't answer what they don't do. */
    SILENT,
    ;

    /** Whether the ring said anything at all. */
    val answered: Boolean get() = this == COMPLETE || this == PARTIAL
}

/** What a request for a log brought: how the ring answered, and the log, if it had one. */
data class Reply<T>(val answer: Answer, val value: T?)

/** What [ColmiRing] needs of a Bluetooth connection: a [GattConnection], or a pretend ring in tests. */
interface RingLink {
    val notifications: ReceiveChannel<Notification>

    fun hasService(service: UUID): Boolean

    suspend fun enableNotifications(service: UUID, characteristic: UUID)

    suspend fun write(service: UUID, characteristic: UUID, value: ByteArray)

    suspend fun read(service: UUID, characteristic: UUID): ByteArray?
}

/** This connection as a ring's link. */
fun GattConnection.asRingLink(): RingLink {
    val gatt = this
    return object : RingLink {
        override val notifications: ReceiveChannel<Notification> get() = gatt.notifications
        override fun hasService(service: UUID) = gatt.hasService(service)
        override suspend fun enableNotifications(service: UUID, characteristic: UUID) = gatt.enableNotifications(service, characteristic)
        override suspend fun write(service: UUID, characteristic: UUID, value: ByteArray) = gatt.write(service, characteristic, value)
        override suspend fun read(service: UUID, characteristic: UUID): ByteArray? = gatt.read(service, characteristic)
    }
}

/** A conversation with a connected ring: one request at a time, each read until its reply is whole. */
class ColmiRing(private val gatt: RingLink) {
    var hasBigData = false
        private set

    suspend fun start() {
        gatt.enableNotifications(ColmiProtocol.SERVICE, ColmiProtocol.NOTIFY)
        hasBigData = gatt.hasService(ColmiProtocol.BIG_SERVICE)
        if (hasBigData) attempt { gatt.enableNotifications(ColmiProtocol.BIG_SERVICE, ColmiProtocol.BIG_NOTIFY) }.onFailure { hasBigData = false }
    }

    /**
     * Sets the ring's clock. The reply also says whether the ring keeps skin temperature (null
     * when it didn't say).
     */
    suspend fun setTime(now: LocalDateTime): Boolean? {
        var temperature: Boolean? = null
        request(ColmiProtocol.setTime(now), ColmiProtocol.CMD_SET_TIME, timeoutMs = 3_000) { p ->
            temperature = ColmiProtocol.saysItKeepsTemperature(p)
            true
        }
        return temperature
    }

    suspend fun battery(): ColmiProtocol.Battery? {
        var result: ColmiProtocol.Battery? = null
        request(ColmiProtocol.battery(), ColmiProtocol.CMD_BATTERY) { p ->
            result = ColmiProtocol.parseBattery(p)
            true
        }
        return result
    }

    suspend fun firmware(): String? = attempt {
        gatt.read(ColmiProtocol.DEVICE_INFO, ColmiProtocol.FIRMWARE_REVISION)?.toString(Charsets.UTF_8)?.trim()?.ifBlank { null }
    }.getOrNull()

    /** Has the ring take a heart-rate reading every [intervalMinutes] by itself. */
    suspend fun enableHeartRateLog(intervalMinutes: Int = 5) {
        request(ColmiProtocol.writeHeartRateSettings(true, intervalMinutes), ColmiProtocol.CMD_HEART_RATE_SETTINGS, timeoutMs = 3_000) { true }
    }

    /** Turns on one of the ring's own measurements ([packet] from ColmiProtocol.write…Settings). */
    suspend fun enableMeasurement(packet: ByteArray): Answer =
        request(packet, ColmiProtocol.command(packet), timeoutMs = 3_000) { true }

    suspend fun heartRates(date: LocalDate): HeartRateLog? {
        val parser = HeartRateLogParser()
        request(ColmiProtocol.heartRateLog(date), ColmiProtocol.CMD_HEART_RATE_LOG, timeoutMs = 10_000) { parser.feed(it) }
        return parser.result()
    }

    suspend fun steps(dayOffset: Int): List<StepSlot> {
        val parser = StepsParser()
        request(ColmiProtocol.steps(dayOffset), ColmiProtocol.CMD_STEPS, timeoutMs = 10_000) { parser.feed(it) }
        return parser.slots
    }

    /** Today's stress log, a reading each half hour. */
    suspend fun stress(): Reply<HalfHourLog> = halfHourLog(ColmiProtocol.stressLog(), ColmiProtocol.CMD_STRESS_LOG)

    /** The HRV log of the day [daysAgo] days ago, a reading each half hour. */
    suspend fun hrv(daysAgo: Int): Reply<HalfHourLog> = halfHourLog(ColmiProtocol.hrvLog(daysAgo), ColmiProtocol.CMD_HRV_LOG)

    private suspend fun halfHourLog(packet: ByteArray, command: Int): Reply<HalfHourLog> {
        val parser = HalfHourLogParser(command)
        val answer = request(packet, command, timeoutMs = 10_000, firstReplyMs = FIRST_REPLY_MS) { parser.feed(it) }
        return Reply(answer, parser.result())
    }

    /** The whole sleep reply from the big-data service, or null if the ring has none to give. */
    suspend fun sleep(): ByteArray? = bigData(ColmiProtocol.BIG_DATA_SLEEP, ColmiProtocol.sleepRequest(), firstReplyMs = 15_000).value

    /** The blood oxygen the ring holds (the last week or so), as one reply. */
    suspend fun spo2(): Reply<ByteArray> = bigData(ColmiProtocol.BIG_DATA_SPO2, ColmiProtocol.spo2Request())

    /**
     * The skin temperature the ring holds (only some rings keep it: RingReadingsState.asksTemperature).
     * A ring holding more than one day sends each as a reply of its own, oldest first (an R02 sends
     * yesterday, then today), so replies are taken until one reaches today, or no more come.
     */
    suspend fun temperature(): Reply<List<ByteArray>> =
        bigDataReplies(ColmiProtocol.BIG_DATA_TEMPERATURE, ColmiProtocol.temperatureRequest()) { ColmiTemperature.reachesToday(it) }

    /** Sends a big-data [request] and puts the [type] reply together from its notifications. */
    private suspend fun bigData(type: Int, request: ByteArray, firstReplyMs: Long = FIRST_REPLY_MS, timeoutMs: Long = 15_000): Reply<ByteArray> {
        if (!hasBigData) return Reply(Answer.SILENT, null)
        drain(gatt.notifications)
        val assembler = BigDataAssembler(type)
        gatt.write(ColmiProtocol.BIG_SERVICE, ColmiProtocol.BIG_WRITE, request)
        val whole = withTimeoutOrNull(timeoutMs) {
            val started = System.currentTimeMillis()
            var reply: ByteArray? = null
            while (reply == null) {
                val left = if (assembler.started) Long.MAX_VALUE else firstReplyMs - (System.currentTimeMillis() - started)
                if (left <= 0) break
                // Null when the time's up, or the ring went away (the channel closes).
                val n = withTimeoutOrNull(left) { gatt.notifications.receiveCatching().getOrNull() } ?: break
                if (n.characteristic == ColmiProtocol.BIG_NOTIFY) reply = assembler.feed(n.value)
            }
            reply
        }
        return when {
            whole != null -> Reply(Answer.COMPLETE, whole)
            assembler.started -> Reply(Answer.PARTIAL, null)
            else -> Reply(Answer.SILENT, null)
        }
    }

    /**
     * Sends a big-data [request] and puts together each [type] reply that follows, until one is
     * [last], none more starts within [moreMs] of the one before, or [timeoutMs] passes. The whole
     * replies that came are kept.
     */
    private suspend fun bigDataReplies(
        type: Int,
        request: ByteArray,
        firstReplyMs: Long = FIRST_REPLY_MS,
        moreMs: Long = MORE_REPLIES_MS,
        timeoutMs: Long = 20_000,
        last: (ByteArray) -> Boolean,
    ): Reply<List<ByteArray>> {
        if (!hasBigData) return Reply(Answer.SILENT, null)
        drain(gatt.notifications)
        val replies = ArrayList<ByteArray>()
        var assembler = BigDataAssembler(type)
        var heard = false
        gatt.write(ColmiProtocol.BIG_SERVICE, ColmiProtocol.BIG_WRITE, request)
        withTimeoutOrNull(timeoutMs) {
            var waitingSince = System.currentTimeMillis()
            while (true) {
                val wait = if (replies.isEmpty()) firstReplyMs else moreMs
                val left = if (assembler.started) Long.MAX_VALUE else wait - (System.currentTimeMillis() - waitingSince)
                if (left <= 0) break
                // Null when the time's up, or the ring went away (the channel closes).
                val n = withTimeoutOrNull(left) { gatt.notifications.receiveCatching().getOrNull() } ?: break
                if (n.characteristic != ColmiProtocol.BIG_NOTIFY) continue
                val whole = assembler.feed(n.value)
                if (assembler.started) heard = true
                if (whole != null) {
                    replies += whole
                    if (last(whole)) break
                    assembler = BigDataAssembler(type)
                    waitingSince = System.currentTimeMillis()
                }
            }
        }
        return when {
            replies.isNotEmpty() -> Reply(Answer.COMPLETE, replies)
            heard -> Reply(Answer.PARTIAL, null)
            else -> Reply(Answer.SILENT, null)
        }
    }

    /**
     * Sends [packet] and hands each reply with [command] to [take] until it says the reply is
     * complete, or [timeoutMs] passes (whatever arrived is kept: rings can be terse). A ring that
     * says nothing within [firstReplyMs] isn't waited for any longer, and one that answers with
     * the error flag is taken at its word.
     */
    private suspend fun request(
        packet: ByteArray,
        command: Int,
        timeoutMs: Long = 6_000,
        firstReplyMs: Long = timeoutMs,
        take: (ByteArray) -> Boolean,
    ): Answer {
        drain(gatt.notifications)
        gatt.write(ColmiProtocol.SERVICE, ColmiProtocol.WRITE, packet)
        var heard = false
        var answer = Answer.SILENT
        withTimeoutOrNull(timeoutMs) {
            val started = System.currentTimeMillis()
            while (true) {
                val left = if (heard) Long.MAX_VALUE else firstReplyMs - (System.currentTimeMillis() - started)
                if (left <= 0) return@withTimeoutOrNull
                // Null when the time's up, or the ring went away (the channel closes).
                val n = withTimeoutOrNull(left) { gatt.notifications.receiveCatching().getOrNull() } ?: return@withTimeoutOrNull
                if (n.characteristic != ColmiProtocol.NOTIFY) continue
                if (ColmiProtocol.isRefusal(n.value, command)) {
                    answer = Answer.REFUSED
                    return@withTimeoutOrNull
                }
                if (ColmiProtocol.command(n.value) != command) continue
                heard = true
                if (take(n.value)) {
                    answer = Answer.COMPLETE
                    return@withTimeoutOrNull
                }
            }
        }
        return if (answer == Answer.SILENT && heard) Answer.PARTIAL else answer
    }

    private fun drain(channel: ReceiveChannel<Notification>) {
        while (channel.tryReceive().isSuccess) continue
    }

    private companion object {
        /** How long a ring has to start answering a reading it may not have. */
        const val FIRST_REPLY_MS = 5_000L

        /** How long to wait for a ring's next reply to the same request, once one has come whole. */
        const val MORE_REPLIES_MS = 2_000L
    }
}
