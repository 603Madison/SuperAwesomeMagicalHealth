package com.health.app.net

import com.health.api.ApiJson
import com.health.api.IllnessCheckIn
import com.health.api.IllnessEnd
import com.health.api.IllnessEpisode
import com.health.api.IllnessOverview
import com.health.api.IllnessStart
import com.health.api.IllnessTest
import com.health.api.IllnessView

/*
 * Feeling ill: a cold, flu or COVID (docs/API.md "Feeling ill"). An older server doesn't know it:
 * that reads as "the server needs updating", not an error.
 */

private const val WHAT = "for feeling ill"

/** The one going on (if any) and the ones before. */
suspend fun ServerApi.illness(): IllnessOverview = ServerVersion.plain(WHAT) { get("${base()}/api/illness", IllnessOverview.serializer()) }

suspend fun ServerApi.illnessEpisode(id: String): IllnessView = ServerVersion.plain(WHAT) { get("${base()}/api/illness/${enc(id)}", IllnessView.serializer()) }

suspend fun ServerApi.startIllness(start: IllnessStart): IllnessView = ServerVersion.plain(WHAT, badRequestToo = true) {
    send("POST", "${base()}/api/illness", ApiJson.encodeToString(IllnessStart.serializer(), start), IllnessView.serializer())
}

suspend fun ServerApi.updateIllness(episode: IllnessEpisode): IllnessView =
    send("PUT", "${base()}/api/illness/${enc(episode.id!!)}", ApiJson.encodeToString(IllnessEpisode.serializer(), episode), IllnessView.serializer())

/** "I feel better": now, or [at]. */
suspend fun ServerApi.endIllness(id: String, at: Long? = null): IllnessView =
    send("POST", "${base()}/api/illness/${enc(id)}/end", ApiJson.encodeToString(IllnessEnd.serializer(), IllnessEnd(at)), IllnessView.serializer())

suspend fun ServerApi.deleteIllness(id: String) = delete("/api/illness/${enc(id)}")

/** A new check-in, or a change to one (with its id). */
suspend fun ServerApi.saveIllnessCheckIn(episodeId: String, checkIn: IllnessCheckIn): IllnessCheckIn {
    val body = ApiJson.encodeToString(IllnessCheckIn.serializer(), checkIn)
    return if (checkIn.id == null) send("POST", "${base()}/api/illness/${enc(episodeId)}/checkins", body, IllnessCheckIn.serializer())
    else send("PUT", "${base()}/api/illness/${enc(episodeId)}/checkins/${enc(checkIn.id!!)}", body, IllnessCheckIn.serializer())
}

suspend fun ServerApi.deleteIllnessCheckIn(episodeId: String, id: String) = delete("/api/illness/${enc(episodeId)}/checkins/${enc(id)}")

suspend fun ServerApi.addIllnessTest(episodeId: String, test: IllnessTest): IllnessView =
    send("POST", "${base()}/api/illness/${enc(episodeId)}/tests", ApiJson.encodeToString(IllnessTest.serializer(), test), IllnessView.serializer())

suspend fun ServerApi.deleteIllnessTest(episodeId: String, id: String): IllnessView =
    send("DELETE", "${base()}/api/illness/${enc(episodeId)}/tests/${enc(id)}", null, IllnessView.serializer())
