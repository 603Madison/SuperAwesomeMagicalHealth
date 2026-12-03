package com.health.app.net

import com.health.api.ApiJson
import com.health.api.LikelyTemperature
import com.health.api.LikelyTemperatureInput

/*
 * Likely body temperature (GET/PUT /api/temperature/likely, shared/…/Health.kt): the ring's skin
 * temperature adjusted by the person's own thermometer readings, an estimate the server works out on
 * each look and keeps nowhere. Reading it works while viewing a share (Container.ui: the server
 * answers with nothing unless Sleep and Vitals are both shared); changing it is the person's own.
 */

/** The estimate over the last [hours], from [device]'s skin or (null) the ring the latest reading came from. */
suspend fun ServerApi.likelyTemperature(hours: Int = 24, device: String? = null): LikelyTemperature =
    get("${base()}/api/temperature/likely?hours=$hours" + (device?.let { "&device=${enc(it)}" } ?: ""), LikelyTemperature.serializer())

/** Shows it or not, or keeps (or lets go of) an earlier ring's adjustment; answers with it as it now is. */
suspend fun ServerApi.saveLikelyTemperature(input: LikelyTemperatureInput): LikelyTemperature =
    send("PUT", "${base()}/api/temperature/likely", ApiJson.encodeToString(LikelyTemperatureInput.serializer(), input), LikelyTemperature.serializer())
