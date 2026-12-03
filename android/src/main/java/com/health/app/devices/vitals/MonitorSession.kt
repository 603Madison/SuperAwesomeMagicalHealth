package com.health.app.devices.vitals

import com.health.app.attempt
import com.health.app.devices.ble.BleException
import com.health.app.devices.ble.GattLink
import com.health.app.devices.ble.Notification
import com.health.app.devices.vitals.VitalsProtocol as P
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId

/**
 * One visit to a paired device over GATT: its battery, the phone's time where it keeps one, and
 * its readings, each profile in its own way. A monitor, scale or thermometer sends what it has
 * as soon as someone listens (its memory, then a fresh reading if one's being taken), and goes
 * quiet; a glucose meter and a pulse oximeter are asked for their stored records through the
 * Record Access Control Point, a meter only for the ones after the last it sent.
 */
class MonitorSession(
    private val link: GattLink,
    private val monitor: PairedMonitor,
    private val zone: () -> ZoneId,
    private val clock: () -> Long,
    /** How long a device can go without sending before it's taken to have finished. */
    private val quietMs: Long = QUIET_MS,
    /** The longest a visit lasts. */
    private val totalMs: Long = TOTAL_MS,
) {
    /** What a visit brought: the readings, the battery, and (for a meter) the last record's number. */
    data class Fetched(val readings: List<MonitorReading>, val battery: Int?, val lastSequence: Int?)

    suspend fun fetch(): Fetched {
        val battery = attempt { P.battery(link.read(P.BATTERY_SERVICE, P.BATTERY_LEVEL)) }.getOrNull()
        // Monitors and scales that keep time date their readings by the phone's.
        if (link.writable(P.CURRENT_TIME_SERVICE, P.CURRENT_TIME)) {
            attempt { link.write(P.CURRENT_TIME_SERVICE, P.CURRENT_TIME, P.currentTime(Instant.ofEpochMilli(clock()).atZone(zone()).toLocalDateTime())) }
        }
        return when (monitor.kind) {
            MonitorKind.BLOOD_PRESSURE -> Fetched(bloodPressure(), battery, null)
            MonitorKind.GLUCOSE -> glucose().let { (readings, last) -> Fetched(readings, battery, last) }
            MonitorKind.SCALE -> Fetched(scale(), battery, null)
            MonitorKind.THERMOMETER -> Fetched(thermometer(), battery, null)
            MonitorKind.PULSE_OXIMETER -> Fetched(oximeter(), battery, null)
        }
    }

    private fun require(service: java.util.UUID) {
        if (!link.hasService(service)) throw BleException("That isn't a ${monitor.kind.label.lowercase()}: it doesn't offer Bluetooth's standard profile for one")
    }

    /**
     * Takes notifications until [done] says so, the device goes quiet for [quiet], or the visit's
     * time is up. A device still measuring (a cuff inflating, a thermometer warming) sends as it
     * goes, so the quiet starts again with each one.
     */
    private suspend fun gather(quiet: Long = quietMs, done: (Notification) -> Boolean = { false }, each: (Notification) -> Unit) {
        withTimeoutOrNull(totalMs) {
            while (true) {
                val n = withTimeoutOrNull(quiet) { link.notifications.receiveCatching().getOrNull() } ?: break
                each(n)
                if (done(n)) break
            }
        }
    }

    // ---- Blood pressure: what the monitor has in memory, sent as soon as someone listens ----

    private suspend fun bloodPressure(): List<MonitorReading> {
        require(P.BP_SERVICE)
        link.listen(P.BP_SERVICE, P.BP_MEASUREMENT)
        if (link.has(P.BP_SERVICE, P.INTERMEDIATE_CUFF)) attempt { link.listen(P.BP_SERVICE, P.INTERMEDIATE_CUFF) }
        val now = clock()
        val readings = ArrayList<MonitorReading>()
        val collect: (Notification) -> Unit = { n ->
            if (n.characteristic == P.BP_MEASUREMENT) P.bloodPressure(n.value)?.let { readings += MonitorMapping.bloodPressure(it, zone(), now) }
        }
        // A newer monitor keeps records behind a control point: asked for all of them (what came before is told apart later).
        if (link.has(P.BP_SERVICE, P.RACP)) {
            link.listen(P.BP_SERVICE, P.RACP)
            link.write(P.BP_SERVICE, P.RACP, P.reportRecords(null))
            gather(done = { it.characteristic == P.RACP && P.racp(it.value) != null }, each = collect)
        }
        gather(each = collect)
        return readings.distinctBy { it.key }
    }

    // ---- Glucose: the records after the last one sent, by number ----

    private suspend fun glucose(): Pair<List<MonitorReading>, Int?> {
        require(P.GLUCOSE_SERVICE)
        link.listen(P.GLUCOSE_SERVICE, P.GLUCOSE_MEASUREMENT)
        if (link.has(P.GLUCOSE_SERVICE, P.GLUCOSE_CONTEXT)) attempt { link.listen(P.GLUCOSE_SERVICE, P.GLUCOSE_CONTEXT) }
        link.listen(P.GLUCOSE_SERVICE, P.RACP)
        val records = LinkedHashMap<Int, P.GlucoseRecord>()
        val contexts = HashMap<Int, P.GlucoseContextInfo>()
        var last = monitor.lastSequence

        suspend fun ask(request: ByteArray): P.RacpReply? {
            var reply: P.RacpReply? = null
            link.write(P.GLUCOSE_SERVICE, P.RACP, request)
            gather(done = { n -> n.characteristic == P.RACP && P.racp(n.value)?.also { reply = it } != null }) { n ->
                when (n.characteristic) {
                    P.GLUCOSE_MEASUREMENT -> P.glucose(n.value)?.let { records[it.sequence] = it }
                    P.GLUCOSE_CONTEXT -> P.glucoseContext(n.value)?.let { contexts[it.sequence] = it }
                }
            }
            return reply
        }

        val reply = ask(P.reportRecords(last))
        when {
            // A meter that only knows "all records": everything, keeping the new ones.
            reply != null && !reply.ok && last != null -> ask(P.reportRecords(null))
            // Nothing after the last one: unless its numbering started again (a reset, new batteries), when its newest is behind ours.
            reply?.none == true && last != null -> {
                ask(P.REPORT_LAST)
                val newest = records.keys.maxOrNull()
                records.clear()
                if (newest != null && newest < last) {
                    last = null
                    ask(P.reportRecords(null))
                }
            }
        }
        val kept = records.values.filter { last == null || it.sequence > last!! }
        val now = clock()
        val readings = kept.mapNotNull { MonitorMapping.glucose(it, contexts[it.sequence], zone(), now) }
        val newLast = (kept.map { it.sequence } + listOfNotNull(last)).maxOrNull()
        return readings to newLast
    }

    // ---- Scales: weight, and body composition where it measures it ----

    private suspend fun scale(): List<MonitorReading> {
        val weight = link.hasService(P.WEIGHT_SERVICE)
        val composition = link.has(P.BODY_COMPOSITION_SERVICE, P.BODY_COMPOSITION_MEASUREMENT)
        if (!weight && !composition) require(P.WEIGHT_SERVICE)
        if (weight) link.listen(P.WEIGHT_SERVICE, P.WEIGHT_MEASUREMENT)
        if (composition) link.listen(P.BODY_COMPOSITION_SERVICE, P.BODY_COMPOSITION_MEASUREMENT)
        // A scale shared by several people sends a person's weighings once they've said who they are.
        val index = monitor.userIndex
        val code = monitor.consentCode
        if (index != null && code != null && link.has(P.USER_DATA_SERVICE, P.USER_CONTROL_POINT)) {
            val reply = userControl(P.consent(index, code))
            if (reply?.ok != true) throw BleException("The scale didn't take your code. Forget it here, then add it again.")
        }
        val weights = ArrayList<P.WeightReading>()
        val compositions = ArrayList<P.BodyComposition>()
        var partial: P.BodyComposition? = null
        gather { n ->
            when (n.characteristic) {
                P.WEIGHT_MEASUREMENT -> P.weight(n.value)?.let { weights += it }
                P.BODY_COMPOSITION_MEASUREMENT -> P.bodyComposition(n.value)?.let { c ->
                    // A measurement too long for one packet comes in two.
                    val whole = partial?.merge(c) ?: c
                    partial = if (c.continues) whole else null
                    if (!c.continues) compositions += whole
                }
            }
        }
        partial?.let { compositions += it }
        fun mine(user: Int?) = index == null || user == null || user == index
        return MonitorMapping.weighings(weights.filter { mine(it.user) }, compositions.filter { mine(it.user) }, zone(), clock()).distinctBy { it.key }
    }

    /** Writes [request] to the scale's User Control Point and waits for its answer. */
    private suspend fun userControl(request: ByteArray): P.UserReply? {
        link.listen(P.USER_DATA_SERVICE, P.USER_CONTROL_POINT)
        link.write(P.USER_DATA_SERVICE, P.USER_CONTROL_POINT, request)
        var reply: P.UserReply? = null
        gather(done = { n -> n.characteristic == P.USER_CONTROL_POINT && P.userReply(n.value)?.also { reply = it } != null }) {}
        return reply
    }

    /** Registers this person on a shared scale with [code]: their number on it, or an error the person can act on. */
    suspend fun registerUser(code: Int): Int {
        if (!link.has(P.USER_DATA_SERVICE, P.USER_CONTROL_POINT)) throw BleException("This scale doesn't keep separate people")
        val reply = userControl(P.registerUser(code)) ?: throw BleException("The scale didn't answer. Step on it to wake it, then try again.")
        if (!reply.ok || reply.index == null) throw BleException("The scale couldn't add you (it may be full). Its manual says how to clear a place.")
        return reply.index
    }

    // ---- Thermometers ----

    private suspend fun thermometer(): List<MonitorReading> {
        require(P.THERMOMETER_SERVICE)
        link.listen(P.THERMOMETER_SERVICE, P.TEMPERATURE_MEASUREMENT)
        if (link.has(P.THERMOMETER_SERVICE, P.INTERMEDIATE_TEMPERATURE)) attempt { link.listen(P.THERMOMETER_SERVICE, P.INTERMEDIATE_TEMPERATURE) }
        val now = clock()
        val readings = ArrayList<MonitorReading>()
        gather { n -> if (n.characteristic == P.TEMPERATURE_MEASUREMENT) P.temperature(n.value)?.let { readings += MonitorMapping.temperature(it, zone(), now) } }
        return readings.distinctBy { it.key }
    }

    // ---- Pulse oximeters: spot checks (and their memory), and continuous readings as a minute each ----

    private suspend fun oximeter(): List<MonitorReading> {
        require(P.PLX_SERVICE)
        val spot = link.has(P.PLX_SERVICE, P.PLX_SPOT_CHECK)
        val continuous = link.has(P.PLX_SERVICE, P.PLX_CONTINUOUS)
        if (spot) link.listen(P.PLX_SERVICE, P.PLX_SPOT_CHECK)
        if (continuous) link.listen(P.PLX_SERVICE, P.PLX_CONTINUOUS)
        val now = clock()
        val readings = ArrayList<MonitorReading>()
        val flowing = ArrayList<Pair<Long, P.PlxReading>>()
        val collect: (Notification) -> Unit = { n ->
            when (n.characteristic) {
                P.PLX_SPOT_CHECK -> P.plxSpotCheck(n.value)?.let { readings += MonitorMapping.oximeter(it, zone(), now) }
                P.PLX_CONTINUOUS -> P.plxContinuous(n.value)?.let { flowing += clock() to it }
            }
        }
        if (spot && link.has(P.PLX_SERVICE, P.RACP)) {
            link.listen(P.PLX_SERVICE, P.RACP)
            link.write(P.PLX_SERVICE, P.RACP, P.reportRecords(null))
            gather(done = { it.characteristic == P.RACP && P.racp(it.value) != null }, each = collect)
        }
        gather(each = collect)
        return readings.distinctBy { it.key } + MonitorMapping.oximeterMinutes(flowing)
    }

    companion object {
        const val QUIET_MS = 6_000L
        const val TOTAL_MS = 45_000L
    }
}
