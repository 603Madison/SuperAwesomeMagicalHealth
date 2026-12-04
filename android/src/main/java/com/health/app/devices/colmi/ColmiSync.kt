package com.health.app.devices.colmi

import android.util.Log
import com.health.api.Sample
import com.health.api.SleepSession
import com.health.app.devices.ble.BleException
import com.health.app.sync.PairedRing
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** What one sync of the ring brought in, and what the app now knows about the ring. */
class RingSyncResult(
    val samples: List<Sample>,
    val sleep: List<SleepSession>,
    /** What couldn't be read, for the sync's note. */
    val problems: List<String>,
    val battery: Int?,
    val firmware: String?,
    /** The readings' state to keep (the readings' times, the ring's answers, whether it keeps skin temperature). */
    val readings: RingReadingsState,
    /** Whether any of the ring's readings couldn't be read, so the next sync starts from the same day. */
    val readFailed: Boolean,
)

/**
 * One sync of a connected [ring] (whose readings' state was [known]): sets its clock, reads its
 * battery, then the days since the last sync ([since], up to a week, which is about what a ring
 * keeps): heart rate, activity, and sleep; then what rings differ in: stress (today's, all the
 * ring gives), HRV, blood oxygen, and skin temperature on the rings that may keep it. A reading the
 * ring doesn't answer is left for next time; the rest still sync.
 *
 * Skin temperature is found out rather than assumed: any ring not known to lack it is asked to
 * measure it and for what it holds, and how it answers is remembered ([RingReadingsState.probedTemperature]).
 */
class ColmiSync(
    private val ring: PairedRing,
    private val known: RingReadingsState,
    private val since: Long?,
    private val zone: ZoneId,
    private val now: Long,
) {
    suspend fun run(client: ColmiRing): RingSyncResult {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        // From the day of the last sync (it may have been partway through), at most a week back.
        val from = since?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
            ?.coerceAtLeast(today.minusDays(MAX_DAYS - 1))
            ?: today.minusDays(MAX_DAYS - 1)
        val days = ChronoUnit.DAYS.between(from, today).toInt()

        val samples = ArrayList<Sample>()
        val sleep = ArrayList<SleepSession>()
        val problems = ArrayList<String>()
        var battery: Int? = ring.battery
        var firmware: String? = ring.firmware
        val temperature = known.asksTemperature(ring.address, ring.name)
        val answers = HashMap<RingReading, Answer>()
        val extras = RingExtras(problems, answers)
        var measuring = false
        var saysTemperature: Boolean? = null
        var temperatureRefused = false
        var temperatureReadings = false
        client.start()
        attempt(problems, "clock") { saysTemperature = client.setTime(Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime()) }
        attempt(problems, "battery") { client.battery()?.let { battery = it.level } }
        if (firmware == null) attempt(problems, "firmware") { firmware = client.firmware() }
        // The ring's own measurements, once for each ring (and again when the app turns on more).
        if (since == null || known.needsAutoMeasure(ring.address)) {
            attempt(problems, "heart-rate setting") { client.enableHeartRateLog(5) }
            for (packet in ColmiConduit.autoMeasurements(temperature)) {
                // Not every ring has every one: one that's refused or unanswered is fine.
                attempt(problems, "measurement settings") {
                    val answer = client.enableMeasurement(packet)
                    if (ColmiProtocol.command(packet) == ColmiProtocol.CMD_TEMPERATURE_SETTINGS && answer == Answer.REFUSED) temperatureRefused = true
                }
            }
            measuring = true
        }
        // From here on the ring's readings: if any can't be read, the next sync starts from the same day.
        val readsFrom = problems.size
        for (offset in days downTo 0) {
            val date = today.minusDays(offset.toLong())
            attempt(problems, "heart rate") {
                client.heartRates(date)?.let { samples += ColmiMapping.heartRates(date, it, zone, now) }
            }
            attempt(problems, "activity") {
                samples += ColmiMapping.activity(client.steps(offset), zone)
            }
        }
        attempt(problems, "sleep") {
            client.sleep()?.let { reply ->
                val earliest = from.atStartOfDay(zone).toInstant().toEpochMilli() - 12 * 3_600_000L
                sleep += ColmiMapping.sleep(ColmiSleep.parse(reply, today), zone).filter { it.end > earliest }
            }
        }
        // What rings differ in, after the rest: one a ring doesn't answer (or that drops the
        // connection) can't cost the readings above.
        val fromMs = from.atStartOfDay(zone).toInstant().toEpochMilli()
        // Stress is only ever today's, which the next sync reads anyway: it can't hold the others back.
        val beforeStress = problems.size
        extras.read(RingReading.STRESS) {
            val reply = client.stress()
            reply.value?.let { samples += ColmiMapping.stress(today, it, zone, now) }
            reply.answer
        }
        val stressProblems = problems.size - beforeStress
        extras.read(RingReading.HRV) {
            // Newest first, so a ring that doesn't keep HRV is found out with the first ask.
            var first: Answer? = null
            for (offset in 0..days) {
                val reply = client.hrv(offset)
                if (first == null) first = reply.answer
                if (!reply.answer.answered) break
                reply.value?.let { samples += ColmiMapping.hrv(today.minusDays(offset.toLong()), it, zone, now) }
            }
            first ?: Answer.SILENT
        }
        extras.read(RingReading.SPO2) {
            val reply = client.spo2()
            reply.value?.let { samples += ColmiMapping.spo2(ColmiSpo2.parse(it, today), zone, now).filter { s -> s.start >= fromMs } }
            reply.answer
        }
        // Last: a ring that doesn't keep it costs one unanswered request, until it's found out.
        if (temperature && (!temperatureRefused || ColmiProtocol.measuresTemperature(ring.name))) {
            extras.read(RingReading.SKIN_TEMPERATURE) {
                val reply = client.temperature()
                reply.value?.let { replies ->
                    val held = replies.flatMap { ColmiTemperature.parse(it, today) }.distinctBy { it.time }
                    val read = ColmiMapping.skinTemperature(held, zone, now)
                    temperatureReadings = read.isNotEmpty()
                    samples += read.filter { s -> s.start >= fromMs }
                }
                reply.answer
            }
        }

        val probe = TemperatureProbe(
            saysSo = saysTemperature,
            refused = temperatureRefused || answers[RingReading.SKIN_TEMPERATURE] == Answer.REFUSED,
            // Asked, and not broken off (the ring gone, or a hiccup): only then does the answer tell anything.
            reply = answers[RingReading.SKIN_TEMPERATURE]?.takeIf { RingReading.SKIN_TEMPERATURE !in extras.failed },
            readings = temperatureReadings,
        )
        val state = known.after(ring.address, samples, sleep, answers, RingReading.entries.toSet(), now)
            .probedTemperature(ring.name, probe, now)
            .let { if (measuring) it.copy(autoMeasure = RingReadingsState.AUTO_MEASURE) else it }
        return RingSyncResult(
            samples = samples,
            sleep = sleep,
            problems = problems,
            battery = battery,
            firmware = firmware,
            readings = state,
            readFailed = problems.size - readsFrom - stressProblems > 0,
        )
    }

    /** Runs one part of a sync; a ring that doesn't do it (or hiccups) shouldn't stop the rest. */
    private suspend fun attempt(problems: MutableList<String>, what: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("ColmiConduit", "Reading $what failed", e)
            problems += what
            if (e is BleException && e.message?.contains("disconnected") == true) throw e
        }
    }

    /**
     * Reads what rings differ in, one reading at a time: a reading that fails is noted (and kept
     * as [Answer.SILENT], and in [failed]); once the ring has gone, the rest aren't asked for.
     */
    private class RingExtras(private val problems: MutableList<String>, private val answers: MutableMap<RingReading, Answer>) {
        private var connected = true
        val failed = HashSet<RingReading>()

        suspend fun read(reading: RingReading, block: suspend () -> Answer) {
            if (!connected) return
            answers[reading] = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ColmiConduit", "Reading ${reading.label} failed", e)
                problems += reading.label.lowercase()
                failed += reading
                if (e is BleException) connected = false
                Answer.SILENT
            }
        }
    }

    private companion object {
        const val MAX_DAYS = 7L
    }
}
