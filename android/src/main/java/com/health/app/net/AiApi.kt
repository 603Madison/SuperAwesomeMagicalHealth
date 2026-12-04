package com.health.app.net

import com.health.api.AiAuditEntry
import com.health.api.AiChatReply
import com.health.api.AiChatRequest
import com.health.api.AiConsent
import com.health.api.AiInsight
import com.health.api.AiInsightAction
import com.health.api.AiInsightSettings
import com.health.api.AiInsights
import com.health.api.AiModelGuide
import com.health.api.AiModelTestResult
import com.health.api.AiOwnModel
import com.health.api.AiOwnModelInput
import com.health.api.AiStatus
import com.health.api.ApiJson
import com.health.api.FoodPhotoEstimate
import com.health.api.Meal
import com.health.api.PortionEstimate
import com.health.api.PortionFood
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/*
 * The optional AI assistant (docs/API.md, "The AI assistant"): whether it's on, the person's own
 * choice, questions (the conversation stays on the phone and goes with each one) and the log.
 */

suspend fun ServerApi.aiStatus(): AiStatus = get("${base()}/api/ai/status", AiStatus.serializer())

suspend fun ServerApi.saveAiConsent(consent: AiConsent): AiConsent =
    send("PUT", "${base()}/api/ai/consent", ApiJson.encodeToString(AiConsent.serializer(), consent), AiConsent.serializer())

/** Stops the assistant for this person and forgets their choice. */
suspend fun ServerApi.deleteAiConsent() = send("DELETE", "${base()}/api/ai/consent", null, Unit.serializer())

suspend fun ServerApi.aiChat(request: AiChatRequest): AiChatReply = send(
    "POST", "${base()}/api/ai/chat", ApiJson.encodeToString(AiChatRequest.serializer(), request), AiChatReply.serializer(),
)

suspend fun ServerApi.aiAudit(days: Int = 30): List<AiAuditEntry> = get("${base()}/api/ai/audit?days=$days", ListSerializer(AiAuditEntry.serializer()))

/** The parts of a food photo: the picture (already shrunk and stripped of its details) as `photo`, the meal and a note. */
internal fun foodPhotoParts(jpeg: ByteArray, meal: Meal?, note: String?): List<ServerApi.Part> = listOfNotNull(
    meal?.let { ServerApi.Part("meal", text = it.name) },
    note?.trim()?.takeIf { it.isNotEmpty() }?.let { ServerApi.Part("note", text = it.take(200)) },
    ServerApi.Part("photo", bytes = jpeg, fileName = "meal.jpg", type = "image/jpeg"),
)

/** A photo of a meal, estimated by the assistant (never kept by the server). Can take a while. */
suspend fun ServerApi.foodPhoto(jpeg: ByteArray, meal: Meal?, note: String?): FoodPhotoEstimate =
    multipart("/api/ai/food-photo", foodPhotoParts(jpeg, meal, note), FoodPhotoEstimate.serializer(), readTimeoutSeconds = 180)

/** The parts of "How much did I have?": the food's words as `food`, a note, the photo, and the package's if taken (both already shrunk). */
internal fun portionParts(jpeg: ByteArray, pack: ByteArray?, food: PortionFood, note: String?): List<ServerApi.Part> = listOfNotNull(
    ServerApi.Part("food", text = ApiJson.encodeToString(PortionFood.serializer(), food)),
    note?.trim()?.takeIf { it.isNotEmpty() }?.let { ServerApi.Part("note", text = it.take(200)) },
    ServerApi.Part("photo", bytes = jpeg, fileName = "food.jpg", type = "image/jpeg"),
    pack?.let { ServerApi.Part("package", bytes = it, fileName = "package.jpg", type = "image/jpeg") },
)

/** How many servings of a food a photo shows, estimated by the assistant (the photos are never kept). Nothing is logged. */
suspend fun ServerApi.portion(jpeg: ByteArray, pack: ByteArray?, food: PortionFood, note: String?): PortionEstimate =
    multipart("/api/ai/portion", portionParts(jpeg, pack, food, note), PortionEstimate.serializer(), readTimeoutSeconds = 180)

// ---- A person's own self-hosted model (where the admin allows it), and the suggested models ----

/** The person's own model, or null where they haven't set one up. The key is never returned. */
suspend fun ServerApi.aiOwnModel(): AiOwnModel? = try {
    get("${base()}/api/ai/own-model", AiOwnModel.serializer())
} catch (e: ServerException) {
    if (e.code == 404) null else throw e
}

suspend fun ServerApi.saveAiOwnModel(input: AiOwnModelInput): AiOwnModel =
    send("PUT", "${base()}/api/ai/own-model", ApiJson.encodeToString(AiOwnModelInput.serializer(), input), AiOwnModel.serializer())

suspend fun ServerApi.deleteAiOwnModel() = delete("/api/ai/own-model")

/** Tries the person's own model on a made-up month (never their data). Can take a while. */
suspend fun ServerApi.testAiOwnModel(): AiModelTestResult = send("POST", "${base()}/api/ai/own-model/test", "{}", AiModelTestResult.serializer(), readTimeoutSeconds = 180)

suspend fun ServerApi.aiModels(): AiModelGuide = get("${base()}/api/ai/models", AiModelGuide.serializer())

// ---- What your assistant noticed, and the app's own checks on the data (never through a share) ----

suspend fun ServerApi.aiInsights(): AiInsights = get("${base()}/api/ai/insights", AiInsights.serializer())

suspend fun ServerApi.saveAiInsightSettings(settings: AiInsightSettings): AiInsightSettings = send(
    "PUT", "${base()}/api/ai/insights/settings", ApiJson.encodeToString(AiInsightSettings.serializer(), settings), AiInsightSettings.serializer(),
)

/** Puts one away, or says whether it helped. */
suspend fun ServerApi.aiInsightAct(id: String, action: AiInsightAction): AiInsight = send(
    "POST", "${base()}/api/ai/insights/${enc(id)}", ApiJson.encodeToString(AiInsightAction.serializer(), action), AiInsight.serializer(),
)

/** Everything shown has been seen: Right now moves on. */
suspend fun ServerApi.aiInsightsSeen() = send("POST", "${base()}/api/ai/insights/seen", "{}", Unit.serializer())

/** Looks again now (at most every few minutes). */
suspend fun ServerApi.aiInsightsRun(): AiInsights = send("POST", "${base()}/api/ai/insights/run", "{}", AiInsights.serializer(), readTimeoutSeconds = 180)

/** A data check's fixes: deleting a night or a workout entered by hand (a reading is [ServerApi.deleteMeasurement]). */
suspend fun ServerApi.deleteSleepEntry(id: String) = delete("/api/sleep/${enc(id)}")

suspend fun ServerApi.deleteWorkoutEntry(id: String) = delete("/api/workouts/${enc(id)}")
