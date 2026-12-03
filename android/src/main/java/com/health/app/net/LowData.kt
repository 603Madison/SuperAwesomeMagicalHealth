package com.health.app.net

/**
 * What the app sends and fetches on a constrained link (low-data mode: a satellite link, a
 * bandwidth-constrained or very slow one). Small, important things go as ever, compressed where
 * the server takes it; big things that can wait, wait, with "Do it anyway" where that's reasonable.
 */
enum class Traffic(val big: Boolean, val label: String) {
    /** What the person logged (the outbox). */
    LOGS(false, "What you log"),
    /** Device readings (batches, gzipped where the server takes it). */
    DEVICE_BATCHES(false, "Device readings"),
    DOSES(false, "Doses"),
    /** Health alerts after each sync. */
    ALERT_CHECKS(false, "Health alerts"),
    /** Approving another of the person's devices for their own key. */
    KEY_APPROVALS(false, "Key approvals"),
    /** Today, Care and the medication list as they're opened. */
    PAGES(false, "Today and Care"),

    MEDITATION_AUDIO(true, "Meditation recordings"),
    PHOTOS(true, "Progress photos"),
    RECORDS_SYNC(true, "Medical records sync"),
    CLAIMS_SYNC(true, "Insurance claims sync"),
    /** Body's year (and other long chart loads). */
    BIG_CHARTS(true, "Body's year view"),
    /** Searching food databases over the network (USDA and the rest): recent and saved foods instead. */
    FOOD_SEARCH(true, "Food search"),
    ;

    companion object {
        /** What waits in low-data mode, in the order You lists it. */
        val DEFERRED: List<Traffic> = entries.filter { it.big }
    }
}

/**
 * "Do it anyway" for the rest of this time the app is open, for what the person asked to have
 * now on a constrained link (photos); a new start of the app saves data again.
 */
object LowDataAnyway {
    private val _chosen = kotlinx.coroutines.flow.MutableStateFlow<Set<Traffic>>(emptySet())
    val chosen: kotlinx.coroutines.flow.StateFlow<Set<Traffic>> = _chosen

    fun allow(what: Traffic) {
        _chosen.value = _chosen.value + what
    }

    fun allowed(what: Traffic): Boolean = what in _chosen.value
}

object LowData {
    /** Whether [what] waits on [state] (low-data mode, and not something small and important). [anyway]: the person said "Do it anyway". */
    fun defers(what: Traffic, state: NetState, anyway: Boolean = false): Boolean = what.big && state.isLowData && !anyway

    /** The note on a deferred action: "Low-data mode (satellite): photos load and upload on a faster connection." */
    fun deferredNote(what: Traffic, state: NetState): String {
        val thing = when (what) {
            Traffic.MEDITATION_AUDIO -> "recordings wait for a faster connection; what's on the phone plays, or the phone's own voice."
            Traffic.PHOTOS -> "photos load and upload on a faster connection."
            Traffic.RECORDS_SYNC -> "updating medical records waits for a faster connection."
            Traffic.CLAIMS_SYNC -> "updating claims waits for a faster connection."
            Traffic.BIG_CHARTS -> "the year's chart waits for a faster connection."
            Traffic.FOOD_SEARCH -> "searching your own foods only; food databases wait for a faster connection."
            else -> "this waits for a faster connection."
        }
        return "${state.note ?: "Low-data mode"}: $thing"
    }

    /** Searching [mine] (the person's recent and saved foods) for [query], on the phone, instead of food databases. */
    fun <T> searchMine(mine: List<T>, query: String, name: (T) -> String): List<T> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        return mine.filter { f -> val n = name(f).lowercase(); words.all { it in n } }
    }

    /** You's line about it, while it's on: what still goes, and what waits. */
    fun youLine(state: NetState): String? {
        if (!state.isLowData) return null
        return "Sending only what matters, compressed: what you log, doses, device readings and alerts. " +
            "Photos, recordings, records, claims, the year's charts and food search wait for a faster connection."
    }

    /** Whether device batches go gzipped: wherever the server takes it (fewer bytes on any link, most on a satellite one). */
    fun gzipBatches(serverTakesGzip: Boolean): Boolean = serverTakesGzip
}
