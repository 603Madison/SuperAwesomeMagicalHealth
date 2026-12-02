package com.health.server

import com.health.api.ApiJson
import com.health.api.Claim
import com.health.api.ClaimStatus
import com.health.api.ClaimType
import com.health.api.CoverageSummary
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.DoseLog
import com.health.api.Drink
import com.health.api.DrinkKind
import com.health.api.FoodEntryInput
import com.health.api.IngestBatch
import com.health.api.Meal
import com.health.api.Medication
import com.health.api.MedSchedule
import com.health.api.Metric
import com.health.api.Module
import com.health.api.MoodEntry
import com.health.api.Nutrients
import com.health.api.Profile
import com.health.api.RecordItem
import com.health.api.RecordKind
import com.health.api.RecordProvider
import com.health.api.Sample
import com.health.api.SleepSession
import com.health.api.SleepStage
import com.health.api.StageSpan
import com.health.api.SymptomEntry
import com.health.api.Workout
import com.health.api.WorkoutType
import com.health.server.records.Carin
import com.health.server.records.Fhir
import com.health.server.records.RecordStore
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.CookieManager
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.sin
import kotlin.random.Random

/*
 * The server's benchmark (docs/performance.md): one person with two years of a ring's minute-by-
 * minute heart rate, nights with stages, steps, food, weights, medications, moods, symptoms,
 * drinks, medical records and insurance claims, in an encrypted database on disk as a real server
 * keeps it, served by Netty on a local port. Then the hot endpoints, each timed cold (nothing kept
 * in day_cache) and warm, with how many statements each ran, its size plain and gzipped, the
 * day_cache's hit rate over a day of syncs, a large upload from the phone, start-up, and the query
 * plans of the busiest queries.
 *
 *   ./gradlew :server:benchmark                       (seeds a new data folder: about a minute)
 *   ./gradlew :server:benchmark -Pdir=/tmp/samh-bench (keeps the seeded folder there, and reuses it)
 *   -Pdays=730                                         (how much history; 730 by default)
 *
 * Timings run on a copy of the seeded folder, so one seeded folder serves any server version (a
 * newer one migrates its copy). Not part of `:server:test`: it takes minutes and ~300 MB of disk.
 */

private const val MIN = 60_000L
private const val HOUR = 60 * MIN
private const val DAY = 24 * HOUR
private const val ZONE = "America/New_York"
private const val PASSWORD = "bench-password-1"

fun main(args: Array<String>) {
    val days = args.firstOrNull { it.startsWith("--days=") }?.substringAfter('=')?.toInt() ?: 730
    val dirArg = args.firstOrNull { it.startsWith("--dir=") }?.substringAfter('=')?.ifBlank { null }
    val dir = dirArg?.let(::File) ?: java.nio.file.Files.createTempDirectory("samh-bench").toFile()
    val out = Report()

    if (!File(dir, "samh.db").exists()) {
        val t = System.nanoTime()
        val services = Services.open(ServerConfig(dataDir = dir, adminPassword = PASSWORD), serving = true)
        runBlocking { services.bootstrap() }
        out.line("Opened a new data folder in ${ms(t)} ms")
        serve(services) { http -> seed(services, http, days, out) }
        // Nothing kept, so every run starts from the same place.
        runBlocking { services.days.changedAll(services.users.byUsername("admin")!!.id) }
        services.close()
    } else {
        out.line("Reusing the seeded data folder $dir")
    }
    val work = java.nio.file.Files.createTempDirectory("samh-bench-run").toFile()
    dir.copyRecursively(work, overwrite = true)
    val config = ServerConfig(dataDir = work, adminPassword = PASSWORD)

    // Start-up on the seeded folder: the key, the at-rest checks and migrations, then bootstrap.
    val t0 = System.nanoTime()
    val services = Services.open(config, serving = true)
    val opened = ms(t0)
    runBlocking { services.bootstrap() }
    val booted = ms(t0)
    out.line("Start-up: open $opened ms, with bootstrap $booted ms (database ${File(work, "samh.db").length() / 1_048_576} MB)")

    serve(services) { http ->
        http.post("/api/auth/login", """{"username":"admin","password":"$PASSWORD"}""").also { check(it.statusCode() == 200) { "Couldn't sign in: ${it.statusCode()}" } }
        val userId = runBlocking { services.users.byUsername("admin")!!.id }
        runBlocking { services.days.changedAll(userId) }
        val first = System.nanoTime()
        http.get("/api/day/today")
        out.line("First /api/day after start-up, nothing kept: ${ms(first)} ms")

        val now = System.currentTimeMillis()
        // `-Pprofile=/api/trends?days=365`: only that endpoint, warm, 20 times, recorded for Java Flight
        // Recorder in server/build/benchmark.jfr (`jfr print --events jdk.ExecutionSample` reads it).
        // With `-Pcold`, nothing kept in day_cache before each time.
        args.firstOrNull { it.startsWith("--profile=") }?.substringAfter('=')?.let { path ->
            val cold = "--cold" in args
            repeat(3) { http.get(path, gzip = true) }
            val recording = jdk.jfr.Recording(jdk.jfr.Configuration.getConfiguration("profile")).apply { start() }
            val runs = (1..20).map {
                if (cold) runBlocking { services.days.changedAll(userId) }
                timed { http.get(path, gzip = true) }.first
            }.sorted()
            recording.stop()
            recording.dump(File(System.getProperty("samh.bench.out") ?: "build/benchmark.md").resolveSibling("benchmark.jfr").toPath())
            out.line("$path warm: median ${fmt(runs[10])} ms, best ${fmt(runs[0])} ms")
            return@serve
        }
        val endpoints = listOf(
            "/api/feed?date=today",
            "/api/day/today",
            "/api/trends?days=30",
            "/api/trends?days=365",
            "/api/recent",
            "/api/series?metric=HEART_RATE&from=${now - DAY}&to=$now&points=400",
            "/api/series?metric=HEART_RATE&from=${now - 7 * DAY}&to=$now&points=400",
            "/api/series?metric=HEART_RATE&from=${now - 365 * DAY}&to=$now&points=400",
            "/api/series?metric=STEPS&from=${now - 30 * DAY}&to=$now&points=400",
            "/api/sleep?days=365",
            "/api/workouts?days=365",
            "/api/devices",
            "/api/measurements?metric=WEIGHT&days=365",
            "/api/claims?days=730",
            "/api/claims/summary",
            "/api/records/items",
            "/api/meditations",
        )
        out.line("")
        out.line("| Endpoint | cold ms | warm ms (median of 5) | statements (warm) | bytes | gzip bytes |")
        out.line("|---|---:|---:|---:|---:|---:|")
        for (path in endpoints) {
            // Cold: nothing kept in day_cache (as after an upgrade that raises DayStats.VERSION, or a new time zone).
            runBlocking { services.days.changedAll(userId) }
            val cold = timed { http.get(path, gzip = true) }
            check(cold.second.statusCode() == 200) { "$path: ${cold.second.statusCode()}" }
            val runs = (1..5).map {
                val before = services.db.statements.get()
                val (t, r) = timed { http.get(path, gzip = true) }
                Triple(t, r, services.db.statements.get() - before)
            }
            val warm = runs.map { it.first }.sorted()[2]
            val gz = runs.last().second
            val gzSize = gz.body().size.takeIf { gz.headers().firstValue("Content-Encoding").isPresent }
            val size = http.get(path).body().size
            out.line("| `${label(path, now)}` | ${fmt(cold.first)} | ${fmt(warm)} | ${runs.last().third} | $size | ${gzSize ?: "-"} |")
        }

        // Warm as it was before days were kept decoded in memory: only day_cache, read and decoded each time.
        out.line("")
        out.line("Warm with nothing decoded in memory (day_cache only), median of 5:")
        for (path in listOf("/api/feed?date=today", "/api/day/today", "/api/trends?days=30", "/api/trends?days=365")) {
            http.get(path, gzip = true)
            val runs = (1..5).map {
                services.days.forgetDecoded()
                timed { http.get(path, gzip = true) }.first
            }.sorted()
            out.line("  ${label(path, now)}: ${fmt(runs[2])} ms")
        }
        // What the decoded days cost in memory: two years of them, the heap before and after they go.
        http.get("/api/trends?days=730")
        fun used(): Long {
            repeat(3) { System.gc(); Thread.sleep(100) }
            return Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        }
        val kept = services.days.decodedCount()
        val with = used()
        services.days.forgetDecoded()
        val without = used()
        out.line("Days kept decoded after two years of trends: $kept, about ${(with - without) / 1024 / maxOf(kept, 1)} kB each (${(with - without) / 1_048_576} MB)")

        // day_cache: a day's steady state (a sync, then Today and Body), from the counters.
        out.line("")
        runBlocking { services.days.changedAll(userId) }
        http.get("/api/trends?days=365")
        val hits0 = services.days.cacheHits.get()
        val misses0 = services.days.cacheMisses.get()
        val memory0 = services.days.memoryHits.get()
        val phone = DeviceInfo(DeviceKind.HEALTH_CONNECT, "com.android.healthconnect.phone", "Pixel")
        repeat(10) { i ->
            // A sync every 15 minutes: a few readings, then the app opens Today and Body.
            val at = now - (10 - i) * 15 * MIN
            http.post("/api/ingest", ApiJson.encodeToString(IngestBatch.serializer(), IngestBatch(phone, samples = listOf(Sample(Metric.STEPS, at, at + 10 * MIN, 120.0)))))
            http.get("/api/day/today")
            http.get("/api/feed?date=today")
            http.get("/api/trends?days=30")
        }
        val hits = services.days.cacheHits.get() - hits0
        val misses = services.days.cacheMisses.get() - misses0
        out.line("day_cache over 10 syncs, each followed by Today and Body: $hits kept, $misses worked out (${"%.1f".format(100.0 * hits / (hits + misses))}% hits)")
        out.line("  of the days kept, ${services.days.memoryHits.get() - memory0} were already decoded in memory")

        // A large batch from the phone: two weeks of a watch's heart rate, every minute (20,000 readings).
        val batchStart = now - 14 * DAY
        val big = IngestBatch(
            DeviceInfo(DeviceKind.HEALTH_CONNECT, "com.example.watch", "Watch"),
            samples = (0 until 20_000).map { i -> Sample(Metric.HEART_RATE, batchStart + i * MIN, value = 60.0 + (i % 30)) },
        )
        val body = ApiJson.encodeToString(IngestBatch.serializer(), big)
        val (ingestNew, r1) = timed { http.post("/api/ingest", body) }
        check(r1.statusCode() == 200) { "ingest: ${r1.statusCode()}" }
        val (ingestAgain, _) = timed { http.post("/api/ingest", body) }
        out.line("POST /api/ingest, 20,000 readings (${body.length / 1024} KB): new ${fmt(ingestNew)} ms, sent again ${fmt(ingestAgain)} ms")
        val after = timed { http.get("/api/day/today", gzip = true) }
        out.line("/api/day right after that upload (two weeks to work out again): ${fmt(after.first)} ms")

        out.line("")
        out.line("Query plans:")
        val plans = listOf(
            "SELECT s.id FROM samples s JOIN devices d ON d.id = s.device_id WHERE s.user_id = ? AND s.start >= ? AND s.start < ? ORDER BY s.start" to arrayOf<Any?>(userId, now - DAY, now),
            "SELECT s.id FROM samples s JOIN devices d ON d.id = s.device_id WHERE s.user_id = ? AND s.start >= ? AND s.start < ? AND s.metric IN ('HEART_RATE') ORDER BY s.start" to arrayOf<Any?>(userId, now - DAY, now),
            "SELECT s.id FROM samples s JOIN devices d ON d.id = s.device_id WHERE s.user_id = ? AND s.metric = ? AND s.start < ? ORDER BY s.start DESC LIMIT 1" to arrayOf<Any?>(userId, "WEIGHT", now),
            "SELECT d.id, (SELECT COUNT(*) FROM samples s WHERE s.device_id = d.id) FROM devices d WHERE d.user_id = ?" to arrayOf<Any?>(userId),
            "SELECT s.id FROM sleep_sessions s JOIN devices d ON d.id = s.device_id WHERE s.user_id = ? AND s.end >= ? AND s.end < ? ORDER BY s.end" to arrayOf<Any?>(userId, now - DAY, now),
            "SELECT date, data FROM day_cache WHERE user_id = ? AND date >= ? AND date <= ?" to arrayOf<Any?>(userId, "2025-01-01", "2026-01-01"),
            "SELECT id FROM entries WHERE user_id = ? AND kind = ? AND date >= ? AND date <= ?" to arrayOf<Any?>(userId, "MOOD", "2025-01-01", "2026-01-01"),
            "SELECT id FROM record_claims WHERE user_id = ? AND kind = ? AND (date IS NULL OR date >= ?)" to arrayOf<Any?>(userId, "CLAIM", "2025-01-01"),
            "SELECT id FROM food_entries WHERE user_id = ? AND date = ?" to arrayOf<Any?>(userId, "2026-01-01"),
        )
        runBlocking {
            services.db.tx {
                plans.forEach { (sql, params) ->
                    out.line("  $sql")
                    query("EXPLAIN QUERY PLAN $sql", *params) { it.string("detail") }.forEach { out.line("    -> $it") }
                }
            }
        }
    }
    services.close()
    work.deleteRecursively()
    if (dirArg == null) dir.deleteRecursively()
    out.save(File(System.getProperty("samh.bench.out") ?: "build/benchmark.md"))
}

/** The server on a local port while [block] runs, with a signed-in client. */
private fun serve(services: Services, block: (Http) -> Unit) {
    val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { module(services) }.start(wait = false)
    try {
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        block(Http("http://127.0.0.1:$port"))
    } finally {
        server.stop(100, 1_000)
    }
}

/** A browser of sorts: keeps the session cookie, sends what the web app sends with a change. */
private class Http(private val base: String) {
    private val client = HttpClient.newBuilder().cookieHandler(CookieManager()).connectTimeout(Duration.ofSeconds(10)).build()

    fun get(path: String, gzip: Boolean = false): HttpResponse<ByteArray> = client.send(
        HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofMinutes(10)).apply { if (gzip) header("Accept-Encoding", "gzip") }.GET().build(),
        HttpResponse.BodyHandlers.ofByteArray(),
    )

    fun post(path: String, json: String): HttpResponse<ByteArray> = client.send(
        HttpRequest.newBuilder(URI("$base$path")).timeout(Duration.ofMinutes(10)).header("Content-Type", "application/json").header("X-SAMH", "1")
            .POST(HttpRequest.BodyPublishers.ofString(json)).build(),
        HttpResponse.BodyHandlers.ofByteArray(),
    )
}

private class Report {
    private val lines = mutableListOf<String>()
    fun line(s: String) { println(s); lines += s }
    fun save(file: File) { file.parentFile?.mkdirs(); file.writeText(lines.joinToString("\n", postfix = "\n")); println("Saved to $file") }
}

private fun ms(start: Long) = (System.nanoTime() - start) / 1_000_000
private fun fmt(ms: Double) = if (ms >= 100) "%.0f".format(ms) else "%.1f".format(ms)

private fun <T> timed(block: () -> T): Pair<Double, T> {
    val t = System.nanoTime()
    val r = block()
    return (System.nanoTime() - t) / 1e6 to r
}

private fun label(path: String, now: Long): String = Regex("from=(\\d+)&to=(\\d+)").find(path)?.let { m ->
    val span = (m.groupValues[2].toLong() - m.groupValues[1].toLong()) / DAY
    path.replace(m.value, "span=${span}d")
} ?: path

/** Two years of one person's life, through the same paths the phone and the apps use. */
private fun seed(services: Services, http: Http, days: Int, out: Report) {
    http.post("/api/auth/login", """{"username":"admin","password":"$PASSWORD"}""")
    val userId = runBlocking { services.users.byUsername("admin")!!.id }
    val zone = ZoneId.of(ZONE)
    runBlocking { services.profiles.put(userId, Profile(birthYear = 1985, heightCm = 172.0, timezone = ZONE, modules = Module.entries.toSet())) }
    val random = Random(42)
    val today = LocalDate.now(zone)
    val first = today.minusDays(days.toLong() - 1)
    val ring = DeviceInfo(DeviceKind.COLMI_RING, "30:36:43:34:C3:01", "COLMI R02_C301")
    val phone = DeviceInfo(DeviceKind.HEALTH_CONNECT, "com.android.healthconnect.phone", "Pixel")
    val scale = DeviceInfo(DeviceKind.HEALTH_CONNECT, "com.example.scale", "Scale")
    val now = System.currentTimeMillis()

    var ingested = 0L
    val t = System.nanoTime()
    var date = first
    while (!date.isAfter(today)) {
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val bed = date.minusDays(1).atTime(LocalTime.of(23, random.nextInt(0, 50))).atZone(zone).toInstant().toEpochMilli()
        val wake = bed + 7 * HOUR + random.nextLong(0, 90 * MIN)
        val end = minOf(start + DAY, now)
        val samples = ArrayList<Sample>(2000)
        // The ring: heart rate every minute (and through the night before), HRV and stress every half hour, SpO2 hourly at night.
        var at = bed
        while (at < end) {
            val asleep = at in bed until wake
            val base = if (asleep) 55.0 else 72.0
            samples += Sample(Metric.HEART_RATE, at, value = (base + 8 * sin(at / 3_600_000.0) + random.nextDouble(-4.0, 4.0)).coerceIn(40.0, 180.0))
            if ((at - bed) % (30 * MIN) == 0L) {
                samples += Sample(Metric.HRV, at, value = 30.0 + random.nextDouble(0.0, 40.0))
                if (!asleep) samples += Sample(Metric.STRESS, at, value = random.nextDouble(10.0, 70.0))
            }
            if (asleep && (at - bed) % HOUR == 0L) samples += Sample(Metric.SPO2, at, value = 94.0 + random.nextDouble(0.0, 5.0))
            at += MIN
        }
        // Steps from the ring every quarter hour while awake.
        var q = maxOf(start, wake)
        while (q + 15 * MIN <= end) {
            samples += Sample(Metric.STEPS, q, q + 15 * MIN, random.nextInt(0, 900).toDouble())
            q += 15 * MIN
        }
        val stages = buildList {
            var s = bed
            var i = 0
            while (s < wake) {
                val len = random.nextLong(10, 50) * MIN
                val stage = listOf(SleepStage.LIGHT, SleepStage.DEEP, SleepStage.LIGHT, SleepStage.REM, SleepStage.AWAKE)[i % 5]
                add(StageSpan(stage, s, minOf(wake, s + len)))
                s += len
                i++
            }
        }
        val workouts = if (date.dayOfWeek.value % 2 == 1 && start + 18 * HOUR < now) {
            listOf(Workout(WorkoutType.RUN, start + 17 * HOUR, start + 17 * HOUR + 40 * MIN, distanceM = 6000.0, activeCalories = 420.0, avgHeartRate = 150.0))
        } else {
            emptyList()
        }
        runBlocking {
            services.ingest.ingest(userId, IngestBatch(ring, samples = samples.filter { it.start <= now }, sleep = if (wake <= now) listOf(SleepSession(bed, wake, stages)) else emptyList(), workouts = workouts))
            // The phone's steps (Health Connect), and a weigh-in most mornings.
            val phoneSteps = (8 until 20).map { h -> Sample(Metric.STEPS, start + h * HOUR, start + h * HOUR + 50 * MIN, random.nextInt(100, 1200).toDouble()) }.filter { it.end!! <= now }
            val weigh = if (random.nextInt(10) < 8 && start + 7 * HOUR < now) listOf(Sample(Metric.WEIGHT, start + 7 * HOUR, value = 70.0 + random.nextDouble(-1.5, 1.5)), Sample(Metric.BODY_FAT, start + 7 * HOUR, value = 24.0)) else emptyList()
            services.ingest.ingest(userId, IngestBatch(phone, samples = phoneSteps))
            if (weigh.isNotEmpty()) services.ingest.ingest(userId, IngestBatch(scale, samples = weigh))
        }
        ingested += samples.size
        date = date.plusDays(1)
    }
    out.line("Seeded ${"%,d".format(ingested)} ring readings over $days days in ${ms(t) / 1000} s")

    // Food (four a day), moods, medications and their doses, symptoms and drinks: through the API.
    val t2 = System.nanoTime()
    val med = ApiJson.decodeFromString(
        Medication.serializer(),
        String(http.post("/api/meds", ApiJson.encodeToString(Medication.serializer(), Medication("Estradiol", "2 mg", schedule = MedSchedule(times = listOf("09:00", "21:00"))))).body()),
    )
    http.post("/api/meds", ApiJson.encodeToString(Medication.serializer(), Medication("Vitamin D", "1000 IU")))
    var posts = 0
    date = first
    while (!date.isAfter(today)) {
        val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
        listOf(Meal.BREAKFAST, Meal.LUNCH, Meal.DINNER, Meal.SNACK).forEach { meal ->
            val n = Nutrients(calories = random.nextDouble(200.0, 800.0), protein = random.nextDouble(5.0, 40.0), carbs = random.nextDouble(20.0, 90.0), fat = random.nextDouble(5.0, 30.0), fiber = 4.0)
            http.post("/api/food/entries", ApiJson.encodeToString(FoodEntryInput.serializer(), FoodEntryInput(date.toString(), meal, name = "Meal ${meal.name.lowercase()}", nutrients = n)))
            posts++
        }
        val nine = start + 9 * HOUR
        if (nine < now) {
            http.post("/api/meds/doses", ApiJson.encodeToString(DoseLog.serializer(), DoseLog(med.id!!, nine + 5 * MIN, scheduledFor = nine)))
            http.post("/api/mind/moods", ApiJson.encodeToString(MoodEntry.serializer(), MoodEntry(nine + HOUR, random.nextInt(1, 6), energy = random.nextInt(1, 6), feelings = listOf("calm"))))
            http.post("/api/drinks", ApiJson.encodeToString(Drink.serializer(), Drink(nine - HOUR, DrinkKind.COFFEE, 240, caffeineMg = 96.0)))
            posts += 3
            if (date.dayOfWeek.value == 3) {
                http.post("/api/symptoms/entries", ApiJson.encodeToString(SymptomEntry.serializer(), SymptomEntry(nine + 3 * HOUR, "headache", random.nextInt(2, 8))))
                posts++
            }
        }
        val evening = start + 21 * HOUR
        if (evening < now) {
            http.post("/api/meds/doses", ApiJson.encodeToString(DoseLog.serializer(), DoseLog(med.id!!, evening + 5 * MIN, scheduledFor = evening)))
            posts++
        }
        date = date.plusDays(1)
    }
    out.line("Seeded $posts food, dose, mood, drink and symptom entries through the API in ${ms(t2) / 1000} s")

    // Medical records and an insurer's claims (as a sync keeps them: sealed).
    val store = RecordStore(services.db, services.personal, services.clock)
    runBlocking {
        val access = RecordStore.Access(organization = "Clinic", fhirBaseUrl = "https://fhir.example.org/api/FHIR/R4", tokenEndpoint = "https://fhir.example.org/oauth2/token", patient = "p1")
        val portal = store.insert(userId, RecordProvider.EPIC, access)
        val items = (0 until 600).map { i ->
            val d = first.plusDays((i % days).toLong())
            val kind = listOf(RecordKind.LAB, RecordKind.LAB, RecordKind.LAB, RecordKind.VITAL, RecordKind.MEDICATION, RecordKind.CONDITION)[i % 6]
            Fhir.Mapped("item-$i", RecordItem("", "", kind, "Item $i", "142 pg/mL (usual 30–400)", d.toString(), organization = "Clinic"))
        }
        store.replace(userId, portal.id, items, emptySet())
        val insurer = store.insert(userId, RecordProvider.ANTHEM, access.copy(organization = "Anthem"))
        val claims = (0 until 400).map { i ->
            val d = first.plusDays((i * days / 400).toLong())
            val status = if (i % 25 == 0) ClaimStatus.DENIED else ClaimStatus.PAID
            Carin.MappedClaim(
                "claim-$i",
                Claim(
                    "", "", if (i % 3 == 0) ClaimType.PHARMACY else ClaimType.MEDICAL, status, status.label, serviceDate = d.toString(),
                    provider = "Concord Hospital", what = "Office visit", billedCents = 25_000, allowedCents = 12_000, planPaidCents = 10_000, youOweCents = 2_000,
                    insurer = "Anthem Blue Cross and Blue Shield", claimNumber = "C$i", processedOn = d.plusDays(14).toString(),
                ),
            )
        }
        store.replaceClaims(userId, insurer.id, claims, listOf(Carin.MappedCoverage("cov", CoverageSummary("", "", "Anthem", plan = "Blue Access PPO", active = true))), true, true, firstImport = true, recentSince = today.minusDays(30).toString())
    }
    out.line("Seeded 600 record items and 400 claims")
}
