package com.health.app.devices.colmi

import android.content.Context
import androidx.core.content.edit
import com.health.api.ApiJson
import com.health.api.Metric
import com.health.api.Sample
import com.health.api.SleepSession
import com.health.app.attempt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable

/** What a ring can bring in, in the order the Devices page lists them. */
enum class RingReading(val label: String, val metrics: Set<Metric>) {
    HEART_RATE("Heart rate", setOf(Metric.HEART_RATE)),
    ACTIVITY("Steps and activity", setOf(Metric.STEPS, Metric.DISTANCE, Metric.ACTIVE_CALORIES)),
    SLEEP("Sleep", emptySet()),
    SPO2("Blood oxygen", setOf(Metric.SPO2)),
    HRV("Heart rate variability", setOf(Metric.HRV)),
    STRESS("Stress", setOf(Metric.STRESS)),
    SKIN_TEMPERATURE("Skin temperature", setOf(Metric.SKIN_TEMPERATURE)),
}

/** How one reading has gone with the paired ring. */
@Serializable
data class ReadingStatus(
    /** The newest reading that has come in (epoch ms; for activity and sleep, where it ended). */
    val latest: Long? = null,
    /** When readings of it last came in (the sync that brought them). */
    val arrivedAt: Long? = null,
    /** How the ring answered the last time it was asked (only kept for the readings rings may not have). */
    val answer: Answer? = null,
    /** False when this ring doesn't keep it, so it isn't asked for (skin temperature on most rings). */
    val offered: Boolean = true,
)

/** What the app remembers about the paired ring's readings. */
@Serializable
data class RingReadingsState(
    /** The ring they're about. */
    val address: String? = null,
    /** Which of the ring's own measurements the app has turned on ([RingReadingsState.AUTO_MEASURE] once all are). */
    val autoMeasure: Int = 0,
    val readings: Map<RingReading, ReadingStatus> = emptyMap(),
    /** Whether the ring keeps skin temperature: true or false once the app knows, null while it's finding out. */
    val temperature: Boolean? = null,
    /** While finding out: the syncs in a row that asked for skin temperature and got nothing that reads… */
    val temperatureMisses: Int = 0,
    /** …and when the first of them was. */
    val temperatureMissedSince: Long? = null,
) {
    /** Whether the ring's own measurements still need turning on (a new ring, or an app that now turns on more). */
    fun needsAutoMeasure(address: String): Boolean = this.address != address || autoMeasure < AUTO_MEASURE

    /** This state, if it's about the ring at [address]; else a fresh one for that ring. */
    fun of(address: String): RingReadingsState = if (this.address == address) this else RingReadingsState(address = address)

    /**
     * Whether to ask the ring at [address] (called [name]) for skin temperature, and to turn its
     * measuring on: the rings known to keep it, and any other until it's found not to.
     */
    fun asksTemperature(address: String, name: String?): Boolean =
        ColmiProtocol.measuresTemperature(name) || of(address).temperature != false

    /**
     * After asking the ring (called [name]) about skin temperature in a sync at [now]. Readings, or
     * the ring's own word, make it a ring that keeps it; refusing to measure it (before any reading
     * came) makes it one that doesn't; nothing that reads [PROBE_SYNCS] syncs in a row, over at
     * least [PROBE_SPAN_MS] (a ring only keeps a reading each half hour, once it's been turned on,
     * and may only measure while it's worn), does too. A sync that broke off before asking tells
     * nothing. Once it's known, skin temperature is listed for the ring, or left out.
     */
    fun probedTemperature(name: String?, probe: TemperatureProbe, now: Long): RingReadingsState {
        val gave = readings[RingReading.SKIN_TEMPERATURE]?.latest != null
        val found: RingReadingsState = when {
            ColmiProtocol.measuresTemperature(name) || probe.readings -> knows(true)
            temperature == false -> this
            probe.refused && !gave -> knows(false)
            probe.saysSo == true -> knows(true)
            temperature != null || probe.reply == null -> this
            else -> {
                val since = temperatureMissedSince ?: now
                val misses = temperatureMisses + 1
                if (misses >= PROBE_SYNCS && now - since >= PROBE_SPAN_MS) knows(false) else copy(temperatureMisses = misses, temperatureMissedSince = since)
            }
        }
        val offered = found.temperature != false
        val status = (found.readings[RingReading.SKIN_TEMPERATURE] ?: ReadingStatus()).copy(offered = offered)
        return found.copy(readings = found.readings + (RingReading.SKIN_TEMPERATURE to status))
    }

    private fun knows(keeps: Boolean) = copy(temperature = keeps, temperatureMisses = 0, temperatureMissedSince = null)

    /**
     * After a sync of the ring at [address]: each reading's newest time from what came in, how the
     * ring answered ([answers]), and which readings it keeps ([offered]).
     */
    fun after(
        address: String,
        samples: List<Sample>,
        sleep: List<SleepSession>,
        answers: Map<RingReading, Answer>,
        offered: Set<RingReading>,
        now: Long,
    ): RingReadingsState {
        val before = if (this.address == address) readings else emptyMap()
        val next = RingReading.entries.associateWith { reading ->
            val old = before[reading] ?: ReadingStatus()
            val newest = if (reading == RingReading.SLEEP) {
                sleep.maxOfOrNull { it.end }
            } else {
                samples.filter { it.metric in reading.metrics }.maxOfOrNull { it.end ?: it.start }
            }
            ReadingStatus(
                latest = listOfNotNull(old.latest, newest).maxOrNull(),
                arrivedAt = if (newest != null) now else old.arrivedAt,
                answer = answers[reading] ?: old.answer,
                offered = reading in offered,
            )
        }
        return of(address).copy(readings = next)
    }

    companion object {
        /**
         * Raised when the app turns on more of the ring's own measurements, so paired rings get them
         * too (3: skin temperature on any ring that may keep it, not only R09s and R10s).
         */
        const val AUTO_MEASURE = 3

        /** Syncs in a row with nothing that reads, and how long they must span, before a ring is taken not to keep skin temperature. */
        const val PROBE_SYNCS = 3
        const val PROBE_SPAN_MS = 2 * 24 * 3_600_000L
    }
}

/** What one sync found out about the ring's skin temperature. */
data class TemperatureProbe(
    /** The ring's own word, in its reply to setting the clock (null: it didn't say). */
    val saysSo: Boolean? = null,
    /** It refused to turn measuring skin temperature on. */
    val refused: Boolean = false,
    /** How it answered the request for skin temperature; null when it wasn't asked, or the asking broke off. */
    val reply: Answer? = null,
    /** Whether that reply held readings a finger could give. */
    val readings: Boolean = false,
)

/** Keeps [RingReadingsState] on the phone (its own preferences, so the sync store stays as it is). */
class RingReadingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("colmi-readings", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(read())
    val state: StateFlow<RingReadingsState> = _state.asStateFlow()

    fun set(state: RingReadingsState) {
        prefs.edit { putString(KEY, ApiJson.encodeToString(RingReadingsState.serializer(), state)) }
        _state.value = state
    }

    fun clear() {
        prefs.edit { remove(KEY) }
        _state.value = RingReadingsState()
    }

    private fun read(): RingReadingsState =
        prefs.getString(KEY, null)?.let { attempt { ApiJson.decodeFromString(RingReadingsState.serializer(), it) }.getOrNull() } ?: RingReadingsState()

    private companion object {
        const val KEY = "state"
    }
}
