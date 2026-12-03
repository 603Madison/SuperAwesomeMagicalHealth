package com.health.app.net

import com.health.api.CrisisResource
import com.health.api.OrchestratorSignIn
import com.health.api.CycleDay
import com.health.api.CycleOverview
import com.health.api.ContinenceEntry
import com.health.api.ContinenceSummary
import com.health.api.DoseLog
import com.health.api.JournalEntry
import com.health.api.LabResult
import com.health.api.Medication
import com.health.api.MedsDay
import com.health.api.MedsHistory
import com.health.api.MindSummary
import com.health.api.MindfulnessSession
import com.health.api.MoodEntry
import com.health.api.ScreenerDefinition
import com.health.api.ScreenerResult
import com.health.api.ApiJson
import com.health.api.AppTokenRequest
import com.health.api.AuthConfig
import com.health.api.CheckIn
import com.health.api.DaySummary
import com.health.api.Device
import com.health.api.ErrorBody
import com.health.api.Food
import com.health.api.FoodDay
import com.health.api.FoodEntry
import com.health.api.FoodEntryChange
import com.health.api.FoodEntryInput
import com.health.api.FoodSearch
import com.health.api.IngestBatch
import com.health.api.IngestResult
import com.health.api.LoginRequest
import com.health.api.Meal
import com.health.api.MeasurementInput
import com.health.api.Me
import com.health.api.Metric
import com.health.api.Profile
import com.health.api.Sample
import com.health.api.SignedIn
import com.health.api.SleepSession
import com.health.api.SleepSummary
import com.health.api.Trends
import com.health.api.WaterEntry
import com.health.api.Workout
import com.health.app.attempt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * An error from the server, with a message meant for people; [code] 0 means it wasn't reached.
 * [fromServer] says the answer was the server's own JSON error (`{"error": …}`), not a page from
 * something in between (a proxy's 404 or 413, a captive portal, a sign-in gateway's 401): only
 * the server's own word signs the app out or makes it drop something waiting to be sent.
 */
open class ServerException(
    val code: Int,
    message: String,
    val fromServer: Boolean = false,
    val body: String? = null,
    /** The server's [ErrorBody.code], where it gives one ("locked", "locked_share"). */
    val errorCode: String? = null,
) : IOException(message)

/**
 * A sealed area that can't be opened here (423, docs/API.md "Your own key"): this sign-in doesn't
 * have the person's own key yet ([share] false), or a share's owner locked theirs with their own
 * key and the viewer has none ([share] true). Screens show the locked card in its place, never an
 * empty list as if it were real; what's waiting to be sent keeps waiting (it isn't refused as wrong).
 */
class LockedException(val share: Boolean, message: String, body: String? = null) :
    ServerException(423, message, fromServer = true, body = body, errorCode = if (share) LOCKED_SHARE else LOCKED) {
    companion object {
        const val LOCKED = "locked"
        const val LOCKED_SHARE = "locked_share"
    }
}

/**
 * The server's API (docs/API.md), as the app uses it. [base] is the server's address and [token]
 * the app's sign-in; [onSignedOut] is told when the server says the sign-in is no longer good (its
 * own 401, never a proxy's).
 * With [viewAs] (an owner's account id, from a share), reads show that person's data
 * (`X-SAMH-View`) and nothing can be changed: writes are refused here, before they leave.
 */
class ServerApi(
    private val http: OkHttpClient,
    internal val base: () -> String,
    private val token: () -> String?,
    private val onSignedOut: () -> Unit = {},
    private val viewAs: () -> String? = { null },
    /** Told when the server says this sign-in doesn't have the person's own key (its own 423 "locked"). */
    private val onLocked: () -> Unit = {},
    /**
     * The phone's sealed copies of Today, Body, Care and the medications (data/OfflineCache.kt): a
     * read in its list that can't reach the server is answered from it (marking pages "as of"), and
     * each fresh answer is kept. Never used while viewing a share.
     */
    private val offline: com.health.app.data.OfflineCache? = null,
    /** Whether the server takes gzipped device data (`features` in `/api/health`). */
    private val gzipIngest: () -> Boolean = { false },
) {
    // ---- Accounts ----

    suspend fun authConfig(server: String = base()): AuthConfig = get("$server/api/auth/config", AuthConfig.serializer(), auth = false)

    suspend fun login(server: String, username: String, password: String, deviceName: String): SignedIn = send(
        "POST", "$server/api/auth/login",
        ApiJson.encodeToString(LoginRequest.serializer(), LoginRequest(username, password, app = true, deviceName = deviceName)),
        SignedIn.serializer(), auth = false,
    )

    /**
     * The second step of a password sign-in with two-factor on: [token] from the first step's
     * `SecondStepNeeded`, and the authenticator app's code or a recovery code (docs/API.md, "Security").
     */
    suspend fun loginCode(server: String, token: String, code: String): SignedIn = send(
        "POST", "$server/api/auth/login/code",
        ApiJson.encodeToString(com.health.api.SecondStepRequest.serializer(), com.health.api.SecondStepRequest(token, code)),
        SignedIn.serializer(), auth = false,
    )

    suspend fun exchangeCode(server: String, code: String, verifier: String, deviceName: String): SignedIn = send(
        "POST", "$server/api/auth/app/token",
        ApiJson.encodeToString(AppTokenRequest.serializer(), AppTokenRequest(code, verifier, deviceName)),
        SignedIn.serializer(), auth = false,
    )

    /** Hands a sign-in ticket from SuperAwesomeMagicalOrchestrator to the server at [server], for the app's own token. */
    suspend fun orchestratorSignIn(server: String, ticket: String, deviceName: String): SignedIn = send(
        "POST", "$server/api/auth/orchestrator",
        ApiJson.encodeToString(OrchestratorSignIn.serializer(), OrchestratorSignIn(ticket, deviceName)),
        SignedIn.serializer(), auth = false,
    )

    suspend fun logout() = attempt { send("POST", "${base()}/api/auth/logout", "{}", Unit.serializer()) }

    suspend fun me(): Me = get("${base()}/api/me", Me.serializer())

    /** Changes the person's own password (which also ends a temporary one an admin set). */
    suspend fun changePassword(current: String, new: String) {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("current", kotlinx.serialization.json.JsonPrimitive(current))
            put("new", kotlinx.serialization.json.JsonPrimitive(new))
        }
        send("POST", "${base()}/api/me/password", body.toString(), Unit.serializer())
    }

    // ---- Profile and days ----

    suspend fun profile(): Profile = get("${base()}/api/profile", Profile.serializer())

    suspend fun saveProfile(profile: Profile): Profile =
        send("PUT", "${base()}/api/profile", ApiJson.encodeToString(Profile.serializer(), profile), Profile.serializer())

    suspend fun day(date: String): DaySummary = get("${base()}/api/day/${enc(date)}", DaySummary.serializer())

    suspend fun trends(days: Int): Trends = get("${base()}/api/trends?days=$days", Trends.serializer())

    // ---- Food ----

    suspend fun foodDay(date: String): FoodDay = get("${base()}/api/food/${enc(date)}", FoodDay.serializer())

    suspend fun addFood(input: FoodEntryInput): FoodEntry =
        send("POST", "${base()}/api/food/entries", ApiJson.encodeToString(FoodEntryInput.serializer(), input), FoodEntry.serializer())

    suspend fun changeFood(id: String, change: FoodEntryChange): FoodEntry =
        send("PATCH", "${base()}/api/food/entries/${enc(id)}", ApiJson.encodeToString(FoodEntryChange.serializer(), change), FoodEntry.serializer())

    suspend fun deleteFood(id: String) = send("DELETE", "${base()}/api/food/entries/${enc(id)}", null, Unit.serializer())

    suspend fun copyFood(from: String, to: String, meal: Meal?) =
        send("POST", "${base()}/api/food/copy", ApiJson.encodeToString(CopyRequest.serializer(), CopyRequest(from, to, meal)), Unit.serializer())

    suspend fun searchFoods(query: String): FoodSearch = get("${base()}/api/foods/search?q=${enc(query)}", FoodSearch.serializer())

    /** The food with [code] on its packaging, or null when nobody knows it. */
    suspend fun barcode(code: String): Food? = try {
        get("${base()}/api/foods/barcode/${enc(code)}", Food.serializer())
    } catch (e: ServerException) {
        if (e.code == 404) null else throw e
    }

    suspend fun recentFoods(): List<Food> = get("${base()}/api/foods/recent", ListSerializer(Food.serializer()))

    suspend fun createFood(food: Food): Food =
        send("POST", "${base()}/api/foods", ApiJson.encodeToString(Food.serializer(), food), Food.serializer())

    suspend fun deleteSavedFood(id: String) = send("DELETE", "${base()}/api/foods/${enc(id)}", null, Unit.serializer())

    suspend fun addWater(entry: WaterEntry): WaterEntry =
        send("POST", "${base()}/api/water", ApiJson.encodeToString(WaterEntry.serializer(), entry), WaterEntry.serializer())

    suspend fun deleteWater(id: String) = send("DELETE", "${base()}/api/water/${enc(id)}", null, Unit.serializer())

    // ---- Body, workouts, sleep, check-ins ----

    suspend fun measurements(metric: Metric, days: Int): List<Sample> =
        get("${base()}/api/measurements?metric=${metric.name}&days=$days", ListSerializer(Sample.serializer()))

    suspend fun addMeasurement(input: MeasurementInput): Sample =
        send("POST", "${base()}/api/measurements", ApiJson.encodeToString(MeasurementInput.serializer(), input), Sample.serializer())

    suspend fun deleteMeasurement(id: Long) = send("DELETE", "${base()}/api/measurements/$id", null, Unit.serializer())

    suspend fun workouts(days: Int): List<Workout> = get("${base()}/api/workouts?days=$days", ListSerializer(Workout.serializer()))

    suspend fun addWorkout(workout: Workout): Workout =
        send("POST", "${base()}/api/workouts", ApiJson.encodeToString(Workout.serializer(), workout), Workout.serializer())

    suspend fun sleep(days: Int): List<SleepSummary> = get("${base()}/api/sleep?days=$days", ListSerializer(SleepSummary.serializer()))

    suspend fun addSleep(session: SleepSession): SleepSession =
        send("POST", "${base()}/api/sleep", ApiJson.encodeToString(SleepSession.serializer(), session), SleepSession.serializer())

    suspend fun checkIn(date: String): CheckIn = get("${base()}/api/checkins/${enc(date)}", CheckIn.serializer())

    suspend fun saveCheckIn(checkIn: CheckIn): CheckIn =
        send("PUT", "${base()}/api/checkins/${enc(checkIn.date)}", ApiJson.encodeToString(CheckIn.serializer(), checkIn), CheckIn.serializer())

    // ---- Devices and data in ----

    suspend fun devices(): List<Device> = get("${base()}/api/devices", ListSerializer(Device.serializer()))

    suspend fun renameDevice(id: String, name: String): Device =
        send("PATCH", "${base()}/api/devices/${enc(id)}", ApiJson.encodeToString(NameBody.serializer(), NameBody(name)), Device.serializer())

    suspend fun forgetDevice(id: String, deleteData: Boolean) =
        send("DELETE", "${base()}/api/devices/${enc(id)}?data=$deleteData", null, Unit.serializer())

    suspend fun ingest(batch: IngestBatch): IngestResult = ingestJson(ApiJson.encodeToString(IngestBatch.serializer(), batch))

    /**
     * Sends a batch already turned into JSON (from the outbox): gzipped where the server takes it
     * (a few times smaller: what matters on a satellite link), plain otherwise.
     */
    suspend fun ingestJson(json: String): IngestResult =
        send("POST", "${base()}/api/ingest", json, IngestResult.serializer(), gzip = gzipIngest())

    // ---- Mind ----

    suspend fun moods(days: Int): List<MoodEntry> = get("${base()}/api/mind/moods?days=$days", ListSerializer(MoodEntry.serializer()))

    suspend fun addMood(entry: MoodEntry): MoodEntry = post("/api/mind/moods", entry, MoodEntry.serializer())

    suspend fun deleteMood(id: String) = delete("/api/mind/moods/${enc(id)}")

    suspend fun journal(days: Int): List<JournalEntry> = get("${base()}/api/mind/journal?days=$days", ListSerializer(JournalEntry.serializer()))

    suspend fun addJournal(entry: JournalEntry): JournalEntry = post("/api/mind/journal", entry, JournalEntry.serializer())

    suspend fun updateJournal(entry: JournalEntry): JournalEntry =
        send("PUT", "${base()}/api/mind/journal/${enc(entry.id!!)}", ApiJson.encodeToString(JournalEntry.serializer(), entry), JournalEntry.serializer())

    suspend fun deleteJournal(id: String) = delete("/api/mind/journal/${enc(id)}")

    suspend fun screeners(): List<ScreenerDefinition> = get("${base()}/api/mind/screeners", ListSerializer(ScreenerDefinition.serializer()))

    suspend fun screenerResults(days: Int): List<ScreenerResult> =
        get("${base()}/api/mind/screeners/results?days=$days", ListSerializer(ScreenerResult.serializer()))

    suspend fun submitScreener(result: ScreenerResult): ScreenerResult = post("/api/mind/screeners/results", result, ScreenerResult.serializer())

    suspend fun mindSessions(days: Int): List<MindfulnessSession> =
        get("${base()}/api/mind/sessions?days=$days", ListSerializer(MindfulnessSession.serializer()))

    suspend fun addMindSession(session: MindfulnessSession): MindfulnessSession = post("/api/mind/sessions", session, MindfulnessSession.serializer())

    suspend fun mindSummary(days: Int): MindSummary = get("${base()}/api/mind/summary?days=$days", MindSummary.serializer())

    suspend fun crisisResources(): List<CrisisResource> = get("${base()}/api/mind/resources", ListSerializer(CrisisResource.serializer()))

    // ---- Cycle ----

    suspend fun cycle(months: Int = 12): CycleOverview = get("${base()}/api/cycle?months=$months", CycleOverview.serializer())

    suspend fun saveCycleDay(day: CycleDay): CycleDay =
        send("PUT", "${base()}/api/cycle/days/${enc(day.date)}", ApiJson.encodeToString(CycleDay.serializer(), day), CycleDay.serializer())

    suspend fun deleteCycleDay(date: String) = delete("/api/cycle/days/${enc(date)}")

    // ---- Bladder and bowel ----

    suspend fun continence(days: Int): List<ContinenceEntry> =
        get("${base()}/api/continence/entries?days=$days", ListSerializer(ContinenceEntry.serializer()))

    suspend fun addContinence(entry: ContinenceEntry): ContinenceEntry = post("/api/continence/entries", entry, ContinenceEntry.serializer())

    suspend fun updateContinence(entry: ContinenceEntry): ContinenceEntry =
        send("PUT", "${base()}/api/continence/entries/${enc(entry.id!!)}", ApiJson.encodeToString(ContinenceEntry.serializer(), entry), ContinenceEntry.serializer())

    suspend fun deleteContinence(id: String) = delete("/api/continence/entries/${enc(id)}")

    suspend fun continenceSummary(days: Int): ContinenceSummary = get("${base()}/api/continence/summary?days=$days", ContinenceSummary.serializer())

    // ---- Medications ----

    suspend fun medications(all: Boolean = false): List<Medication> =
        get("${base()}/api/meds${if (all) "?all=true" else ""}", ListSerializer(Medication.serializer()))

    suspend fun addMedication(med: Medication): Medication = post("/api/meds", med, Medication.serializer())

    suspend fun updateMedication(med: Medication): Medication =
        send("PUT", "${base()}/api/meds/${enc(med.id!!)}", ApiJson.encodeToString(Medication.serializer(), med), Medication.serializer())

    suspend fun deleteMedication(id: String) = delete("/api/meds/${enc(id)}")

    suspend fun medsDay(date: String): MedsDay = get("${base()}/api/meds/day/${enc(date)}", MedsDay.serializer())

    /** Each day from [from] to [to] (both "YYYY-MM-DD"): what happened to its doses. */
    suspend fun medsHistory(from: String, to: String): MedsHistory =
        get("${base()}/api/meds/history?from=${enc(from)}&to=${enc(to)}", MedsHistory.serializer())

    suspend fun doses(days: Int): List<DoseLog> = get("${base()}/api/meds/doses?days=$days", ListSerializer(DoseLog.serializer()))

    suspend fun logDose(dose: DoseLog): DoseLog = post("/api/meds/doses", dose, DoseLog.serializer())

    /**
     * Logs [dose] with [key] as its Idempotency-Key: if the answer is lost and it waits in the
     * outbox with the same key, the server still makes it once.
     */
    suspend fun logDose(dose: DoseLog, key: String): DoseLog =
        send("POST", "${base()}/api/meds/doses", ApiJson.encodeToString(DoseLog.serializer(), dose), DoseLog.serializer(), idempotencyKey = key)

    /** Sends a dose already turned into JSON (from the reminders' outbox). */
    suspend fun logDoseJson(json: String): DoseLog = send("POST", "${base()}/api/meds/doses", json, DoseLog.serializer())

    suspend fun deleteDose(id: String) = delete("/api/meds/doses/${enc(id)}")

    suspend fun labs(days: Int = 3650): List<LabResult> = get("${base()}/api/labs?days=$days", ListSerializer(LabResult.serializer()))

    suspend fun addLab(lab: LabResult): LabResult = post("/api/labs", lab, LabResult.serializer())

    suspend fun deleteLab(id: String) = delete("/api/labs/${enc(id)}")

    // ---- Plumbing (internal, so each feature's calls can live in its own file as extensions) ----

    internal suspend fun <T> get(url: String, serializer: KSerializer<T>, auth: Boolean = true): T = send("GET", url, null, serializer, auth)

    internal suspend fun <T> post(path: String, body: T, serializer: KSerializer<T>): T =
        send("POST", "${base()}$path", ApiJson.encodeToString(serializer, body), serializer)

    internal suspend fun delete(path: String) = send("DELETE", "${base()}$path", null, Unit.serializer())

    internal suspend fun <T> send(
        method: String, url: String, body: String?, serializer: KSerializer<T>, auth: Boolean = true, gzip: Boolean = false, idempotencyKey: String? = null,
        /** A slow answer (the assistant's) gets longer than the usual read timeout. */
        readTimeoutSeconds: Long? = null,
    ): T =
        withContext(Dispatchers.IO) {
            if (method != "GET" && viewAs() != null) throw ServerException(403, VIEWING_MESSAGE)
            // A read the phone keeps a copy of (the person's own, signed in): kept fresh, and shown when the server can't be reached.
            val cache = offline?.takeIf { method == "GET" && auth && viewAs() == null }
            val key = cache?.keyOf(url, base())
            val response = try {
                val client = readTimeoutSeconds?.let { http.newBuilder().readTimeout(it, java.util.concurrent.TimeUnit.SECONDS).build() } ?: http
                client.newCall(request(method, url, body, auth, gzip = gzip, idempotencyKey = idempotencyKey)).execute()
            } catch (e: IOException) {
                if (key != null) cache.load(key)?.let { copy -> return@withContext fromCopy(cache, copy, serializer) }
                throw ServerException(0, "Can't reach the server (${e.message ?: e.javaClass.simpleName})")
            }
            response.use {
                // A gateway saying the server is down (not the server's own word): as good as unreachable.
                if (key != null && it.code in 502..504) {
                    cache.load(key)?.let { copy -> return@withContext fromCopy(cache, copy, serializer) }
                }
                parse(it, serializer, auth) { text ->
                    if (key != null) {
                        cache.save(key, text)
                        cache.reached()
                    }
                }
            }
        }

    /** [copy], kept on the phone, read as [serializer]; pages say "as of" its time. */
    private fun <T> fromCopy(cache: com.health.app.data.OfflineCache, copy: com.health.app.data.OfflineCache.Copy, serializer: KSerializer<T>): T {
        @Suppress("UNCHECKED_CAST")
        if (serializer == Unit.serializer()) return Unit as T
        val value = try {
            AppJson.decodeFromString(serializer, copy.body)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw ServerException(0, "Can't reach the server")
        }
        cache.served(copy.savedAt)
        return value
    }

    /**
     * Sends one thing from the outbox ([com.health.app.sync.LogOutbox]): [path] on the server, with
     * [key] as its Idempotency-Key (the server does it once however often it arrives), through the
     * same client (so the HA router sends it to the main). The answer isn't read: only whether it
     * was taken. Refused while viewing a share.
     */
    internal suspend fun sendQueued(method: String, path: String, body: String?, key: String): Unit = withContext(Dispatchers.IO) {
        if (viewAs() != null) throw ServerException(403, VIEWING_MESSAGE)
        val request = request(method, "${base()}$path", body, auth = true, idempotencyKey = key)
        val response = try {
            http.newCall(request).execute()
        } catch (e: IOException) {
            throw ServerException(0, "Can't reach the server (${e.message ?: e.javaClass.simpleName})")
        }
        response.use { parse(it, Unit.serializer(), auth = true) }
    }

    private fun request(method: String, url: String, body: String?, auth: Boolean, gzip: Boolean = false, idempotencyKey: String? = null): Request {
        val requestBody = when {
            body != null && gzip -> gzipped(body).toRequestBody(JSON)
            body != null -> body.toRequestBody(JSON)
            method == "GET" || method == "DELETE" -> null
            else -> "{}".toRequestBody(JSON)
        }
        return Request.Builder().url(url).method(method, requestBody).apply {
            if (auth) token()?.let { header("Authorization", "Bearer $it") }
            if (body != null && gzip) header("Content-Encoding", "gzip")
            idempotencyKey?.let { header(IDEMPOTENCY_HEADER, it) }
            // Only reads ever carry the owner's id.
            if (method == "GET") viewAs()?.let { header(VIEW_HEADER, it) }
        }.build()
    }

    /** A file from the server (a PDF report, an export), as bytes. */
    internal suspend fun bytes(path: String): ByteArray = withContext(Dispatchers.IO) {
        val response = try {
            http.newCall(request("GET", "${base()}$path", null, auth = true)).execute()
        } catch (e: IOException) {
            throw ServerException(0, "Can't reach the server (${e.message ?: e.javaClass.simpleName})")
        }
        response.use {
            if (!it.isSuccessful) throw failure(it.code, it.body.string(), auth = true, viaOther = it.header(HaRouting.VIA_OTHER) != null)
            it.body.bytes()
        }
    }

    // ---- Multipart uploads (progress photos, in net/PhotosApi.kt) ----

    /** One part of a multipart request: a form field ([text]), or a file ([bytes] of [type], named [fileName]). */
    internal class Part(val name: String, val text: String? = null, val bytes: ByteArray? = null, val fileName: String? = null, val type: String? = null)

    /** The body for [parts], in their order (apart from sending, so tests can read it). */
    internal fun multipartBody(parts: List<Part>): okhttp3.MultipartBody = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM).apply {
        parts.forEach { p ->
            val bytes = p.bytes
            if (bytes != null) addFormDataPart(p.name, p.fileName ?: p.name, bytes.toRequestBody((p.type ?: "application/octet-stream").toMediaType()))
            else addFormDataPart(p.name, p.text.orEmpty())
        }
    }.build()

    /**
     * POSTs [parts] to [path] as multipart/form-data and reads the answer as [serializer]; refused
     * while viewing a share. [readTimeoutSeconds] gives a slow answer (the assistant's) longer.
     */
    internal suspend fun <T> multipart(path: String, parts: List<Part>, serializer: KSerializer<T>, readTimeoutSeconds: Long? = null): T = withContext(Dispatchers.IO) {
        if (viewAs() != null) throw ServerException(403, VIEWING_MESSAGE)
        val request = Request.Builder().url("${base()}$path").post(multipartBody(parts)).apply {
            token()?.let { header("Authorization", "Bearer $it") }
        }.build()
        val client = readTimeoutSeconds?.let { http.newBuilder().readTimeout(it, java.util.concurrent.TimeUnit.SECONDS).build() } ?: http
        val response = try {
            client.newCall(request).execute()
        } catch (e: IOException) {
            throw ServerException(0, "Can't reach the server (${e.message ?: e.javaClass.simpleName})")
        }
        response.use { parse(it, serializer, auth = true) }
    }

    private fun <T> parse(response: okhttp3.Response, serializer: KSerializer<T>, auth: Boolean, fresh: (String) -> Unit = {}): T {
        val text = response.body.string()
        if (!response.isSuccessful) throw failure(response.code, text, auth, viaOther = response.header(HaRouting.VIA_OTHER) != null)
        @Suppress("UNCHECKED_CAST")
        if (serializer == Unit.serializer()) return Unit as T
        val value = try {
            AppJson.decodeFromString(serializer, text)
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            throw ServerException(response.code, "The server's answer didn't make sense (${e.message?.substringBefore('\n')})")
        }
        // Only an answer that made sense is kept (never a captive portal's page that said 200).
        fresh(text)
        return value
    }

    /**
     * The error for an answer that isn't a success. Only the server's own "sign in first" (a 401
     * with its JSON error) signs the app out: a sign-in gateway, a proxy or a captive portal in
     * between answers with a page of its own, and that's no reason to forget the sign-in. Nor is
     * the other server's 401 while the main can't be reached ([viaOther]): a sign-in made just now
     * may not have been copied there yet.
     */
    private fun failure(code: Int, text: String, auth: Boolean, viaOther: Boolean = false): ServerException {
        val error = attempt { ApiJson.decodeFromString(ErrorBody.serializer(), text) }.getOrNull()
        val message = error?.error
        if (code == 401 && auth && token() != null && message != null && !viaOther) onSignedOut()
        // Locked with the person's own key: typed, so screens show the locked card, never empty data.
        if (code == 423 && error != null && error.code in setOf(LockedException.LOCKED, LockedException.LOCKED_SHARE)) {
            val share = error.code == LockedException.LOCKED_SHARE
            if (!share && auth && token() != null) onLocked()
            return LockedException(share, error.error, text)
        }
        return ServerException(code, message ?: "The server answered HTTP $code", fromServer = message != null, body = text.takeIf { message != null }, errorCode = error?.code)
    }

    internal fun enc(value: String) = java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    @Serializable
    private data class NameBody(val name: String)

    @Serializable
    private data class CopyRequest(val from: String, val to: String, val meal: Meal? = null)

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /**
         * How the app reads the server's answers: [ApiJson], and a value this app doesn't know (a
         * newer server's feature, page or supply kind) falls back to the field's default, or null,
         * instead of the whole profile or day failing to load.
         */
        internal val AppJson: Json = Json(ApiJson) { coerceInputValues = true }

        /** The header that asks for a shared account's data (GET only). */
        const val VIEW_HEADER = "X-SAMH-View"

        /** The outbox's key for each thing it sends, so a resend is done once (docs/API.md, "Sending again safely"). */
        const val IDEMPOTENCY_HEADER = "Idempotency-Key"

        /** [text] gzipped (device batches, for a server that takes them). */
        fun gzipped(text: String): ByteArray = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()

        const val VIEWING_MESSAGE = "You're viewing someone else's data, which you can't change"

        /** A server address as typed ("health.local", "http://10.0.0.5:8080/") made whole, or null. */
        fun normalize(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty() || trimmed.contains(' ')) return null
            val withScheme = if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) trimmed else "https://$trimmed"
            return withScheme.toHttpUrlOrNull()?.let { withScheme }
        }

        /** Adds the app's sign-in to requests for the server (and nothing else). */
        fun authInterceptor(base: () -> String, token: () -> String?) = Interceptor { chain ->
            val request = chain.request()
            val server = base().toHttpUrlOrNull()
            val sameServer = server != null && request.url.host == server.host && request.url.port == server.port
            val tokenValue = token()
            if (sameServer && tokenValue != null && request.header("Authorization") == null) {
                chain.proceed(request.newBuilder().header("Authorization", "Bearer $tokenValue").build())
            } else {
                chain.proceed(request)
            }
        }
    }
}
