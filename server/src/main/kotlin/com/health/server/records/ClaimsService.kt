package com.health.server.records

import com.health.api.AppPage
import com.health.api.Claim
import com.health.api.ClaimStatus
import com.health.api.ClaimsSummary
import com.health.api.Module
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.Profile
import com.health.api.TimelineItem
import com.health.api.TimelineKind
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.platform.Feed
import com.health.server.platform.FeatureHooks
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * An insurer's claims as the apps read them (/api/claims), kept by [RecordsService] when it brings
 * an insurer up to date, and their part of Today: a Right now item for each newly denied claim until
 * it's opened or put away, and denials on the timeline on the day of the care. Only the person's own
 * ([ownOnly]): never shared, never in digests, reports, exports or reminders, never offered to the
 * assistant or connector links. Reading them sends nothing anywhere.
 */
class ClaimsService(private val services: Services, private val store: RecordStore) : FeatureHooks {
    override val module: Module? = null
    override val ownOnly: Boolean = true

    private suspend fun zone(userId: String) = services.profiles.days(userId)

    /** The claims for care in the last [days] days (default two years), newest first; with [status], only those. */
    suspend fun list(userId: String, days: Int?, status: ClaimStatus?): List<Claim> {
        val back = (days ?: DEFAULT_DAYS).coerceIn(1, MAX_DAYS)
        val since = zone(userId).today(services.clock()).minusDays(back.toLong()).toString()
        return store.claims(userId, since = since).filter { status == null || it.status == status }
    }

    /** One claim: opening it counts as seeing it (a new denial's Right now item goes). */
    suspend fun open(userId: String, id: String): Claim {
        store.claim(userId, id) ?: throw ApiError.notFound(NO_SUCH)
        store.claimSeen(userId, id)
        return store.claim(userId, id) ?: throw ApiError.notFound(NO_SUCH)
    }

    /** Marks [id] seen, or with none every claim (as the apps do once the person has looked at the list). */
    suspend fun seen(userId: String, id: String?) {
        if (!store.claimSeen(userId, id)) throw ApiError.notFound(NO_SUCH)
    }

    suspend fun dismiss(userId: String, id: String): Claim {
        if (!store.claimDismissed(userId, id)) throw ApiError.notFound(NO_SUCH)
        return store.claim(userId, id) ?: throw ApiError.notFound(NO_SUCH)
    }

    /** Denials not opened or put away, first seen here in the last [NEW_DAYS] days. */
    suspend fun newDenials(userId: String): List<Claim> = store.newDenials(userId, services.clock() - NEW_DAYS * DAY_MS)

    /** This year's totals (by the day of care), the newest denials, new ones, and the plans. */
    suspend fun summary(userId: String): ClaimsSummary {
        val now = services.clock()
        val year = zone(userId).today(now).year
        val all = store.claims(userId)
        val thisYear = all.filter { it.serviceDate?.startsWith("$year-") == true }
        val connections = store.connections(userId).filter { it.provider.insurer }
        return ClaimsSummary(
            year = year,
            claims = thisYear.size,
            billedCents = thisYear.sumOf { it.billedCents ?: 0L },
            planPaidCents = thisYear.sumOf { it.planPaidCents ?: 0L },
            youOwedCents = thisYear.sumOf { it.youOweCents ?: 0L },
            denied = thisYear.count { it.status == ClaimStatus.DENIED },
            newestDenials = all.filter { it.status == ClaimStatus.DENIED }.take(5),
            newDenials = newDenials(userId),
            coverage = store.coverage(userId),
            connected = connections.isNotEmpty(),
            lastSyncAt = connections.mapNotNull { it.lastSyncAt }.maxOrNull(),
        )
    }

    // ---- Today (the person's own only)

    /** Denied claims, on the day of the care they were for. Nothing else: the timeline stays the day's. */
    override suspend fun timeline(userId: String, profile: Profile, from: LocalDate, to: LocalDate): List<TimelineItem> {
        val zone = zone(userId)
        return store.claims(userId, from = from.toString(), to = to.toString()).filter { it.status == ClaimStatus.DENIED }.mapNotNull { c ->
            val day = c.serviceDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return@mapNotNull null
            TimelineItem(
                id = Feed.id(TimelineKind.CLAIM, c.id), kind = TimelineKind.CLAIM, at = zone.start(day), allDay = true,
                title = DENIED_TITLE, detail = Feed.line(c.provider, c.what), page = AppPage.CLAIMS, ref = c.id,
            )
        }
    }

    /** "A claim was denied · Concord Hospital, Nov 3": each new denial, until it's opened or put away. */
    override suspend fun now(userId: String, profile: Profile, at: Long): List<NowItem> {
        val year = zone(userId).today(at).year
        return newDenials(userId).map { c ->
            NowItem(
                id = "claim:${c.id}",
                kind = NowKind.CLAIM_DENIED,
                title = DENIED_TITLE,
                detail = listOfNotNull(c.provider, c.serviceDate?.let { day(it, year) }).joinToString(", ").ifEmpty { null },
                page = AppPage.CLAIMS,
                action = NowAction("Open", NowAction.CLAIM_OPEN, mapOf("claimId" to c.id)),
                priority = PRIORITY,
                at = c.deniedSeenAt,
            )
        }
    }

    companion object {
        const val DEFAULT_DAYS = 730
        const val MAX_DAYS = 3660
        /** A new denial stays news this long, unless it's opened or put away first. */
        const val NEW_DAYS = 30L
        /** Below anything about health now, above gentle nudges. */
        const val PRIORITY = 50
        const val DENIED_TITLE = "A claim was denied"
        const val NO_SUCH = "No such claim"
        private const val DAY_MS = 86_400_000L

        /** "Nov 3" this year, "Nov 3, 2025" another. */
        fun day(date: String, year: Int): String = runCatching {
            val d = LocalDate.parse(date)
            d.format(DateTimeFormatter.ofPattern(if (d.year == year) "MMM d" else "MMM d, yyyy", Locale.ENGLISH))
        }.getOrDefault(date)
    }
}
