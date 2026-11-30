package com.health.app.net

import com.health.api.Claim
import com.health.api.ClaimStatus
import com.health.api.ClaimsSummary
import kotlinx.serialization.builtins.ListSerializer

/*
 * Insurance claims (docs/API.md, "Claims"): what a connected insurer (Anthem) says it was billed,
 * paid and what the person owes. The person's own alone, never shared: call these on
 * [com.health.app.Container.api].
 */

/** Claims for care in the last [days] days, newest care first; [status] narrows them. */
suspend fun ServerApi.claims(days: Int = 730, status: ClaimStatus? = null): List<Claim> =
    get("${base()}/api/claims?days=$days" + (status?.let { "&status=${it.name}" } ?: ""), ListSerializer(Claim.serializer()))

suspend fun ServerApi.claimsSummary(): ClaimsSummary = get("${base()}/api/claims/summary", ClaimsSummary.serializer())

/** One claim; opening it marks it seen, so a new denial's Right now item goes. */
suspend fun ServerApi.claim(id: String): Claim = get("${base()}/api/claims/${enc(id)}", Claim.serializer())

suspend fun ServerApi.markClaimsSeen() = send("POST", "${base()}/api/claims/seen", "{}", kotlinx.serialization.json.JsonObject.serializer())

/** Puts a claim away (and marks it seen). */
suspend fun ServerApi.dismissClaim(id: String): Claim = send("POST", "${base()}/api/claims/${enc(id)}/dismiss", "{}", Claim.serializer())
