package com.health.server.records

import com.health.api.Claim
import com.health.api.ClaimLine
import com.health.api.ClaimStatus
import com.health.api.ClaimType
import com.health.api.CoverageSummary
import com.health.server.records.Fhir.arr
import com.health.server.records.Fhir.num
import com.health.server.records.Fhir.obj
import com.health.server.records.Fhir.str
import com.health.server.util.Days
import kotlinx.serialization.json.JsonObject
import kotlin.math.roundToLong

/**
 * An insurer's claims and coverage in plain words: pure functions, from CARIN Blue Button's FHIR R4
 * shapes (ExplanationOfBenefit in each of its profiles: inpatient and outpatient institutional,
 * professional, pharmacy, oral, vision; and Coverage) to [Claim]s and [CoverageSummary]s. Words only
 * ever come from a concept's text or display (or the plain sentences below for the usual denial
 * reason codes): never a billing code.
 */
object Carin {
    data class MappedClaim(val key: String, val claim: Claim)
    data class MappedCoverage(val key: String, val coverage: CoverageSummary)

    private const val WORDS = 200
    private const val NOTE = 500

    /**
     * [eob] as a claim, or null when it isn't one to show: cancelled, entered in error, a draft, or
     * (with [patient]) someone else's. [included] holds resources the search brought or that were
     * read for it ("Organization/1"), to name the provider and insurer.
     */
    fun claim(eob: JsonObject, insurer: String, zone: Days, patient: String?, included: Map<String, JsonObject> = emptyMap()): MappedClaim? {
        if (eob.str("resourceType") != "ExplanationOfBenefit") return null
        val id = eob.str("id")?.takeIf { it.isNotBlank() } ?: return null
        if (eob.str("status") in setOf("entered-in-error", "cancelled", "draft")) return null
        if (patient != null && !Fhir.belongsTo(eob, patient)) return null
        val type = typeOf(eob)
        fun day(text: String?) = Fhir.time(text, zone).first

        val items = eob.arr("item").orEmpty().mapNotNull { it as? JsonObject }
        val lines = items.map { line(it, ::day) }
        val first = items.firstOrNull()
        val billable = eob.obj("billablePeriod")
        val firstServed = first?.let { day(it.str("servicedDate") ?: it.obj("servicedPeriod")?.str("start")) }
        val start = day(billable?.str("start")) ?: firstServed ?: lines.mapNotNull { it.date }.minOrNull()
        val end = (day(billable?.str("end")) ?: items.mapNotNull { day(it.obj("servicedPeriod")?.str("end")) }.maxOrNull())?.takeIf { start != null && it > start }

        val totals = amounts(eob.arr("total").orEmpty().mapNotNull { it as? JsonObject })
        val itemSums = amounts(items.flatMap { it.arr("adjudication").orEmpty().mapNotNull { a -> a as? JsonObject } })
        fun pick(code: String) = totals[code] ?: itemSums[code]
        val billed = pick("submitted") ?: items.mapNotNull { it.obj("net")?.let(::cents) }.takeIf { it.isNotEmpty() }?.sum()
        val allowed = pick("eligible")
        val payment = eob.obj("payment")?.obj("amount")?.let(::cents)
        val planPaid = totals["benefit"]
            ?: listOfNotNull(totals["paidtoprovider"], totals["paidtopatient"]).takeIf { it.isNotEmpty() }?.sum()
            ?: payment
            ?: itemSums["benefit"]
            ?: listOfNotNull(itemSums["paidtoprovider"], itemSums["paidtopatient"]).takeIf { it.isNotEmpty() }?.sum()
        val owe = pick("memberliability")
            ?: listOf("deductible", "copay", "coinsurance", "noncovered").mapNotNull { pick(it) }.takeIf { it.isNotEmpty() }?.sum()

        // Why it wasn't paid: each line's reasons, the claim's own, and the insurer's notes.
        val header = eob.arr("adjudication").orEmpty().mapNotNull { it as? JsonObject }
        val headerReasons = reasons(header)
        val reasons = (headerReasons + lines.flatMap { it.denialReasons }).distinct()
        val notes = eob.arr("processNote").orEmpty().mapNotNull { (it as? JsonObject)?.str("text")?.trim()?.ifBlank { null }?.take(NOTE) }.distinct()

        val status = status(eob, items, lines, header, planPaid)
        val deductible = pick("deductible")
        val statusText = when {
            status == ClaimStatus.PAID && (planPaid ?: 0) == 0L && (deductible ?: 0) > 0 -> "Went toward your deductible"
            else -> status.label
        }

        val drugWords = if (type == ClaimType.PHARMACY) first?.obj("productOrService")?.let(::words) else null
        val what = drugWords ?: items.mapNotNull { it.obj("productOrService")?.let(::words) }.distinct().let { w ->
            when {
                w.isEmpty() -> null
                w.size == 1 -> w[0]
                w.size == 2 -> "${w[0]} and ${w[1]}"
                else -> "${w[0]}, ${w[1]} and ${w.size - 2} more"
            }
        } ?: diagnoses(eob).firstOrNull()
        val daysSupply = if (type == ClaimType.PHARMACY) supporting(eob, "dayssupply")?.let { s -> s.obj("valueQuantity")?.num("value")?.toInt() } else null

        val claim = Claim(
            id = "", connectionId = "",
            type = type, status = status, statusText = statusText,
            serviceDate = start, serviceEnd = end,
            provider = providerOf(eob, type, included),
            what = what?.take(WORDS),
            diagnoses = diagnoses(eob).take(5),
            billedCents = billed, allowedCents = allowed, planPaidCents = planPaid, youOweCents = owe,
            denialReasons = if (reasons.isEmpty() && status == ClaimStatus.DENIED && (header.any(::isDenialReason) || items.any { i -> i.arr("adjudication").orEmpty().any { (it as? JsonObject)?.let(::isDenialReason) == true } })) listOf(NO_WORDS) else reasons,
            notes = notes,
            drug = drugWords?.take(WORDS),
            daysSupply = daysSupply?.takeIf { it in 1..3650 },
            fillDate = if (type == ClaimType.PHARMACY) firstServed ?: start else null,
            insurer = nameOf(eob.obj("insurer"), eob, included) ?: insurer,
            claimNumber = claimNumber(eob),
            processedOn = day(eob.str("created")),
            lines = if (lines.size > 1) lines.take(50) else emptyList(),
        )
        return MappedClaim("ExplanationOfBenefit/$id", claim)
    }

    /** [c] as a plan the person is covered by, or null when it's someone else's or entered in error. */
    fun coverage(c: JsonObject, insurer: String, zone: Days, patient: String?, included: Map<String, JsonObject> = emptyMap()): MappedCoverage? {
        if (c.str("resourceType") != "Coverage") return null
        val id = c.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val status = c.str("status")
        if (status in setOf("entered-in-error", "draft")) return null
        if (patient != null) {
            val ref = c.obj("beneficiary")?.str("reference")
            if (ref != null && ref != "Patient/$patient" && !ref.endsWith("/Patient/$patient")) return null
        }
        val classes = c.arr("class").orEmpty().mapNotNull { it as? JsonObject }
        fun className(code: String) = classes.firstOrNull { k -> codes(k.obj("type")).contains(code) }?.str("name")?.trim()?.ifBlank { null }
        val typeWords = c.obj("type")?.let(::words)
        val plan = className("plan") ?: className("group") ?: typeWords
        val text = listOfNotNull(typeWords, plan).joinToString(" ").lowercase()
        val kind = when {
            "dental" in text -> "Dental"
            "vision" in text -> "Vision"
            "pharmacy" in text || "drug" in text || "rx" in text.split(' ') -> "Pharmacy"
            else -> "Medical"
        }
        val period = c.obj("period")
        val payor = c.arr("payor").orEmpty().mapNotNull { it as? JsonObject }.firstOrNull()
        val coverage = CoverageSummary(
            id = "", connectionId = "",
            insurer = nameOf(payor, c, included) ?: insurer,
            plan = plan?.take(WORDS),
            kind = kind,
            memberSince = Fhir.time(period?.str("start"), zone).first,
            until = Fhir.time(period?.str("end"), zone).first,
            active = status == null || status == "active",
        )
        return MappedCoverage("Coverage/$id", coverage)
    }

    // ---- Kinds

    /** The claim's type, by its `type` code, `subType` and CARIN profile. */
    fun typeOf(eob: JsonObject): ClaimType {
        val type = codes(eob.obj("type"))
        val sub = codes(eob.obj("subType"))
        val profiles = eob.obj("meta")?.arr("profile").orEmpty().mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.lowercase() }
        fun profile(word: String) = profiles.any { word in it }
        return when {
            "pharmacy" in type || profile("pharmacy") -> ClaimType.PHARMACY
            "oral" in type || profile("oral") -> ClaimType.DENTAL
            "vision" in type || profile("vision") -> ClaimType.VISION
            "inpatient" in sub || profile("inpatient") -> ClaimType.HOSPITAL_STAY
            else -> ClaimType.MEDICAL
        }
    }

    private fun status(eob: JsonObject, items: List<JsonObject>, lines: List<ClaimLine>, header: List<JsonObject>, planPaid: Long?): ClaimStatus {
        val outcome = eob.str("outcome")
        val all = header + items.flatMap { it.arr("adjudication").orEmpty().mapNotNull { a -> a as? JsonObject } }
        val stated = all.flatMap { codes(it.obj("category")) + codes(it.obj("reason")) }.toSet()
        if (outcome == "queued" && stated.none { it in setOf("paid", "denied", "partiallypaid") }) return ClaimStatus.PENDING
        val paid = planPaid ?: 0L
        // A line is denied when it says so (or gives a denial reason) and the plan paid nothing for it.
        val lineDenied = items.zip(lines).map { (item, line) ->
            val adjudication = item.arr("adjudication").orEmpty().mapNotNull { it as? JsonObject }
            val said = adjudication.any { "denied" in codes(it.obj("category")) + codes(it.obj("reason")) || isDenialReason(it) }
            said && (line.planPaidCents ?: 0L) == 0L
        }
        val headerDenied = "denied" in header.flatMap { codes(it.obj("category")) + codes(it.obj("reason")) } || header.any(::isDenialReason)
        return when {
            lineDenied.isNotEmpty() && lineDenied.all { it } && paid == 0L -> ClaimStatus.DENIED
            headerDenied && paid == 0L -> ClaimStatus.DENIED
            outcome == "error" && paid == 0L -> ClaimStatus.DENIED
            "partiallypaid" in stated || lineDenied.any { it } || headerDenied || lines.any { it.denialReasons.isNotEmpty() } -> ClaimStatus.PARTLY_PAID
            outcome == "partial" -> ClaimStatus.PARTLY_PAID
            else -> ClaimStatus.PAID
        }
    }

    private fun line(item: JsonObject, day: (String?) -> String?): ClaimLine {
        val adjudication = item.arr("adjudication").orEmpty().mapNotNull { it as? JsonObject }
        val sums = amounts(adjudication)
        return ClaimLine(
            what = item.obj("productOrService")?.let(::words)?.take(WORDS),
            date = day(item.str("servicedDate") ?: item.obj("servicedPeriod")?.str("start")),
            billedCents = sums["submitted"] ?: item.obj("net")?.let(::cents),
            allowedCents = sums["eligible"],
            planPaidCents = sums["benefit"] ?: listOfNotNull(sums["paidtoprovider"], sums["paidtopatient"]).takeIf { it.isNotEmpty() }?.sum(),
            youOweCents = sums["memberliability"] ?: listOf("deductible", "copay", "coinsurance", "noncovered").mapNotNull { sums[it] }.takeIf { it.isNotEmpty() }?.sum(),
            denialReasons = reasons(adjudication),
        )
    }

    private fun isDenialReason(a: JsonObject) = "denialreason" in codes(a.obj("category"))

    /** The plain words of each denial reason given in [adjudication]. */
    private fun reasons(adjudication: List<JsonObject>): List<String> = adjudication.filter(::isDenialReason).mapNotNull { a ->
        val reason = a.obj("reason") ?: return@mapNotNull null
        words(reason) ?: reason.arr("coding").orEmpty().mapNotNull { c -> (c as? JsonObject)?.str("code")?.trim()?.uppercase()?.let { REASONS[it] } }.firstOrNull()
    }.map { it.take(WORDS) }.distinct()

    /** Amounts by category code, summed (whole cents). */
    private fun amounts(list: List<JsonObject>): Map<String, Long> {
        val out = mutableMapOf<String, Long>()
        for (a in list) {
            val money = a.obj("amount")?.let(::cents) ?: continue
            for (code in codes(a.obj("category")).distinct()) out[code] = (out[code] ?: 0L) + money
        }
        return out
    }

    /** A Money's value in whole cents (US dollars only). */
    private fun cents(m: JsonObject): Long? {
        val currency = m.str("currency")
        if (currency != null && !currency.equals("USD", ignoreCase = true)) return null
        val v = m.num("value") ?: return null
        if (v !in -1e9..1e9) return null
        return (v * 100).roundToLong()
    }

    private fun diagnoses(eob: JsonObject): List<String> = eob.arr("diagnosis").orEmpty().mapNotNull { it as? JsonObject }
        .sortedBy { d -> if (d.arr("type").orEmpty().any { t -> (t as? JsonObject)?.let { "principal" in codes(it) } == true }) 0 else 1 }
        .mapNotNull { d -> d.obj("diagnosisCodeableConcept")?.let(::words)?.take(WORDS) }.distinct()

    private fun supporting(eob: JsonObject, code: String): JsonObject? =
        eob.arr("supportingInfo").orEmpty().mapNotNull { it as? JsonObject }.firstOrNull { code in codes(it.obj("category")) }

    private fun claimNumber(eob: JsonObject): String? {
        val ids = eob.arr("identifier").orEmpty().mapNotNull { it as? JsonObject }
        val unique = ids.firstOrNull { "uc" in codes(it.obj("type")) } ?: ids.firstOrNull()
        return unique?.str("value")?.trim()?.ifBlank { null }?.take(64)
    }

    /** Who gave the care, or the pharmacy: the billing provider, else the one who performed it, else the facility. */
    private fun providerOf(eob: JsonObject, type: ClaimType, included: Map<String, JsonObject>): String? {
        nameOf(eob.obj("provider"), eob, included)?.let { return it }
        val team = eob.arr("careTeam").orEmpty().mapNotNull { it as? JsonObject }
        val performing = team.sortedBy { t -> if (codes(t.obj("role")).any { it in setOf("performing", "rendering", "primary", "attending") }) 0 else 1 }
        performing.firstNotNullOfOrNull { nameOf(it.obj("provider"), eob, included) }?.let { return it }
        if (type != ClaimType.PHARMACY) nameOf(eob.obj("facility"), eob, included)?.let { return it }
        return null
    }

    /** A reference's name: its display, else the contained or included resource it points to. */
    fun nameOf(ref: JsonObject?, owner: JsonObject, included: Map<String, JsonObject>): String? {
        ref ?: return null
        ref.str("display")?.trim()?.ifBlank { null }?.let { return it.take(120) }
        val target = ref.str("reference")?.trim() ?: return null
        val resource = if (target.startsWith("#")) {
            owner.arr("contained").orEmpty().mapNotNull { it as? JsonObject }.firstOrNull { it.str("id") == target.removePrefix("#") }
        } else {
            val key = target.split('/').takeLast(2).joinToString("/")
            included[key]
        } ?: return null
        return resourceName(resource)?.take(120)
    }

    /** An Organization's name, or a Practitioner's: "Concord Hospital", "Dr Jane Smith". */
    fun resourceName(r: JsonObject): String? {
        r.str("name")?.trim()?.ifBlank { null }?.let { return it }
        val name = r.arr("name").orEmpty().mapNotNull { it as? JsonObject }.firstOrNull() ?: return null
        name.str("text")?.trim()?.ifBlank { null }?.let { return it }
        val parts = name.arr("prefix").orEmpty() + name.arr("given").orEmpty()
        val given = parts.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.trim() }.filter { it.isNotEmpty() }
        return (given + listOfNotNull(name.str("family")?.trim())).joinToString(" ").ifBlank { null }
    }

    /** The codes of a CodeableConcept's codings, lower case. */
    private fun codes(c: JsonObject?): List<String> = c?.arr("coding").orEmpty().mapNotNull { (it as? JsonObject)?.str("code")?.trim()?.lowercase() }

    /** A concept's words (its text, else a coding's display), unless that's only a code. */
    fun words(c: JsonObject): String? = Fhir.concept(c)?.trim()?.takeUnless { CODE.matches(it) }?.ifBlank { null }

    /** "99213", "J45.909", "A1234": a code, not words. */
    private val CODE = Regex("^[A-Za-z]?[0-9][0-9A-Za-z.\\-]{1,9}$")

    /** Said when the insurer marks a denial but gives no reason in words. */
    const val NO_WORDS = "The insurer didn't say why in words. You can call them and ask about this claim"

    /** The usual reasons claims are denied (X12 claim adjustment reason codes), in plain words. */
    private val REASONS = mapOf(
        "16" to "Some information was missing from the claim",
        "18" to "It's a copy of a claim already sent",
        "22" to "Another insurer may need to pay first",
        "26" to "The care was before your coverage started",
        "27" to "The care was after your coverage ended",
        "29" to "It reached the insurer too late",
        "31" to "The insurer couldn't match it to you",
        "50" to "The plan didn't consider it medically necessary",
        "55" to "The plan considers it experimental",
        "96" to "The plan doesn't cover it",
        "97" to "It's part of another service, paid already",
        "109" to "It should go to another insurer",
        "119" to "You've reached the plan's limit for it",
        "167" to "The plan doesn't cover it for this diagnosis",
        "197" to "It needed the insurer's approval first (prior authorization)",
        "198" to "It went past what the insurer approved",
        "204" to "Your plan doesn't cover it",
        "242" to "The provider isn't in your plan's network",
    )
}
