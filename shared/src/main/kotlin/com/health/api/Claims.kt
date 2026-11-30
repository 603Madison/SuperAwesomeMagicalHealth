package com.health.api

import kotlinx.serialization.Serializable

/*
 * Insurance claims (Care › Claims, /api/claims): what a connected health insurer (Anthem, through
 * You › Medical records) says it was billed, what it paid and what the person owes, read from its
 * Patient Access API (CARIN Blue Button ExplanationOfBenefit and Coverage, SMART on FHIR R4).
 * Read-only; sealed on the server like a record's items; never shared, and never offered to the
 * assistant or connector links. Every word here is plain: no billing codes.
 *
 * Amounts are whole cents (US dollars), null where the insurer didn't say.
 */

/** What a claim was for, in the insurer's own split. */
@Serializable
enum class ClaimType(val label: String) {
    /** A visit, test or treatment: a professional's claim, or a hospital's outpatient one. */
    MEDICAL("Medical"),
    PHARMACY("Pharmacy"),
    DENTAL("Dental"),
    VISION("Vision"),
    /** A hospital's claim for a stay (inpatient). */
    HOSPITAL_STAY("Hospital stay"),
}

/** Where a claim stands. */
@Serializable
enum class ClaimStatus(val label: String) {
    /** Processed: the plan paid its share (which may be nothing, where it all went toward the deductible). */
    PAID("Paid"),
    /** Processed, but some of it wasn't covered. */
    PARTLY_PAID("Partly paid"),
    /** The plan didn't pay it. */
    DENIED("Denied"),
    /** Not processed yet. */
    PENDING("Pending"),
}

/** One service or item on a claim. */
@Serializable
data class ClaimLine(
    /** "Office visit", "Comprehensive metabolic panel", "Estradiol 2 mg tablet". */
    val what: String? = null,
    /** "YYYY-MM-DD". */
    val date: String? = null,
    val billedCents: Long? = null,
    val allowedCents: Long? = null,
    val planPaidCents: Long? = null,
    val youOweCents: Long? = null,
    /** Why this line wasn't paid, in plain words. */
    val denialReasons: List<String> = emptyList(),
)

/** One claim (an explanation of benefits), in plain words. */
@Serializable
data class Claim(
    val id: String,
    val connectionId: String,
    val type: ClaimType,
    val status: ClaimStatus,
    /** "Paid", "Went toward your deductible", "Partly paid", "Denied", "Pending": one short line. */
    val statusText: String,
    /** The day of the care (or the fill, for a prescription), "YYYY-MM-DD". */
    val serviceDate: String? = null,
    /** The last day, for care over several days (a hospital stay). */
    val serviceEnd: String? = null,
    /** Who gave the care, or the pharmacy: "Concord Hospital", "Dr Jane Smith", "CVS Pharmacy". */
    val provider: String? = null,
    /** What it was for, in plain words: the service, or the drug's name. */
    val what: String? = null,
    /** The diagnoses on it, where the insurer names them in words. */
    val diagnoses: List<String> = emptyList(),
    /** What the provider billed (submitted). */
    val billedCents: Long? = null,
    /** What the plan allows for it (the in-network price). */
    val allowedCents: Long? = null,
    /** What the plan paid. */
    val planPaidCents: Long? = null,
    /** What the person owes (their deductible, copay, coinsurance and anything not covered). */
    val youOweCents: Long? = null,
    /** Why it wasn't paid (or not all of it), in plain words, where the insurer says. */
    val denialReasons: List<String> = emptyList(),
    /** The insurer's notes on it, as it wrote them. */
    val notes: List<String> = emptyList(),
    /** For a prescription: the drug, how many days it lasts, and the day it was filled. */
    val drug: String? = null,
    val daysSupply: Int? = null,
    val fillDate: String? = null,
    /** "Anthem Blue Cross and Blue Shield". */
    val insurer: String,
    /** The insurer's claim number, to quote when calling them or appealing. */
    val claimNumber: String? = null,
    /** When the insurer processed it, "YYYY-MM-DD". */
    val processedOn: String? = null,
    val lines: List<ClaimLine> = emptyList(),
    /**
     * For a denial: when this server first saw it denied (it's "new": a Right now item and a phone
     * notification until it's opened or put away). Denials already old at the first import have none.
     */
    val deniedSeenAt: Long? = null,
    /** When the person opened it (GET /api/claims/{id}) or marked them all seen. */
    val seenAt: Long? = null,
    /** When the person put it away (POST /api/claims/{id}/dismiss). */
    val dismissedAt: Long? = null,
)

/** One plan the person is covered by. */
@Serializable
data class CoverageSummary(
    val id: String,
    val connectionId: String,
    val insurer: String,
    /** "Blue Access PPO", where the insurer names it. */
    val plan: String? = null,
    /** "Medical", "Dental", "Vision", "Pharmacy", where it says. */
    val kind: String? = null,
    /** "YYYY-MM-DD". */
    val memberSince: String? = null,
    val until: String? = null,
    val active: Boolean = true,
)

/** This year at a glance (GET /api/claims/summary). */
@Serializable
data class ClaimsSummary(
    /** The calendar year it's for (by service date), in the person's time zone. */
    val year: Int,
    val claims: Int = 0,
    val billedCents: Long = 0,
    val planPaidCents: Long = 0,
    val youOwedCents: Long = 0,
    /** Claims denied this year. */
    val denied: Int = 0,
    /** The newest denials (any year), newest first: at most five. */
    val newestDenials: List<Claim> = emptyList(),
    /**
     * Denials not opened or put away yet ([Claim.deniedSeenAt] set, no [Claim.seenAt] or
     * [Claim.dismissedAt]): what the phone tells by its own notification after a sync (keeping
     * which it told), and what Today's Right now shows.
     */
    val newDenials: List<Claim> = emptyList(),
    val coverage: List<CoverageSummary> = emptyList(),
    /** Whether an insurer is connected (or was, and its claims were kept). */
    val connected: Boolean = false,
    /** When claims were last brought up to date. */
    val lastSyncAt: Long? = null,
)
