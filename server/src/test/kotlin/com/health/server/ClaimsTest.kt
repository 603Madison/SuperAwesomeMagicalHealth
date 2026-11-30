package com.health.server

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.health.api.ApiJson
import com.health.api.ClaimStatus
import com.health.api.ClaimType
import com.health.api.DataPath
import com.health.api.Module
import com.health.api.RecordProvider
import com.health.server.ai.AiTools
import com.health.server.auth.OidcClient
import com.health.server.care.SharedView
import com.health.server.db.Database
import com.health.server.db.Schema
import com.health.server.food.OpenFoodFacts
import com.health.server.mcp.McpServer
import com.health.server.records.Carin
import com.health.server.records.ClaimsService
import com.health.server.records.RecordsService
import com.health.server.util.Days
import com.health.server.util.Passwords
import com.health.server.util.Random
import com.health.server.util.SecretBox
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.slf4j.LoggerFactory
import java.net.URLDecoder
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Claims from an insurer (a stand-in for Anthem's Patient Access API: SMART on FHIR with CARIN Blue
 * Button shapes), through the medical records machinery: connecting, reading every profile into
 * plain claims, paging, new denials in Today, sealing, and who never sees them.
 */
class ClaimsTest {
    private var now = Instant.parse("2026-11-18T15:00:00Z").toEpochMilli()

    private inner class Payer : Dispatcher() {
        val asked = CopyOnWriteArrayList<RecordedRequest>()
        val tokenRequests = CopyOnWriteArrayList<Pair<Map<String, String>, String?>>()
        val validTokens = mutableSetOf<String>()
        var issued = 0
        var expectedChallenge: String? = null
        var version = 1
        var rejectClient = false
        /** An insurer that doesn't take `service-date`: everything comes, and the server keeps its years itself. */
        var rejectServiceDate = false

        lateinit var origin: String
        val anthem get() = "$origin/anthem/fhir"

        override fun dispatch(request: RecordedRequest): MockResponse {
            asked += request
            val url = request.requestUrl!!
            val path = url.encodedPath
            return when {
                // As Anthem's: no revocation endpoint.
                path == "/anthem/fhir/.well-known/smart-configuration" -> json(
                    """{"authorization_endpoint":"$origin/anthem/oauth2/authorize","token_endpoint":"$origin/anthem/oauth2/token",
                    "token_endpoint_auth_methods_supported":["client_secret_post","client_secret_basic","private_key_jwt"],
                    "capabilities":["launch-standalone","client-public","context-standalone-patient","permission-offline","permission-patient"],"code_challenge_methods_supported":["S256"]}""",
                )
                path == "/anthem/oauth2/token" -> token(form(request), request.getHeader("Authorization"))
                path.startsWith("/anthem/fhir/") -> fhir(request, path.removePrefix("/anthem/fhir/"), url)
                else -> MockResponse().setResponseCode(404)
            }
        }

        private fun json(body: String, type: String = "application/json") = MockResponse().setHeader("Content-Type", type).setBody(body)

        private fun form(request: RecordedRequest): Map<String, String> = request.body.readUtf8().split('&').filter { it.contains('=') }
            .associate { URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }

        private fun token(form: Map<String, String>, auth: String?): MockResponse {
            tokenRequests += form to auth
            if (rejectClient) return MockResponse().setResponseCode(401).setHeader("Content-Type", "application/json").setBody("""{"error":"invalid_client","error_description":"secret-upstream-words"}""")
            val bad = MockResponse().setResponseCode(400).setHeader("Content-Type", "application/json").setBody("""{"error":"invalid_grant"}""")
            return when (form["grant_type"]) {
                "authorization_code" -> {
                    if (form["code"] != "good-code") return bad
                    if (OidcClient.challengeOf(form["code_verifier"].orEmpty()) != expectedChallenge) return bad
                    val access = "AT-anthem-${++issued}"
                    validTokens += access
                    json("""{"access_token":"$access","token_type":"Bearer","expires_in":3600,"scope":"launch/patient patient/ExplanationOfBenefit.read","refresh_token":"RT-anthem","patient":"M-1"}""")
                }
                "refresh_token" -> {
                    if (form["refresh_token"] != "RT-anthem") return bad
                    val access = "AT-anthem-${++issued}"
                    validTokens += access
                    json("""{"access_token":"$access","token_type":"Bearer","expires_in":3600}""")
                }
                else -> bad
            }
        }

        private fun fhir(request: RecordedRequest, rest: String, url: HttpUrl): MockResponse {
            val bearer = request.getHeader("Authorization")?.removePrefix("Bearer ")
            if (bearer !in validTokens) return MockResponse().setResponseCode(401)
            if (url.queryParameter("patient")?.let { it != "M-1" } == true) return MockResponse().setResponseCode(403)
            val fhirJson = "application/fhir+json"
            return when (rest) {
                "Patient/M-1" -> json("""{"resourceType":"Patient","id":"M-1"}""", fhirJson)
                "Organization/org-ortho" -> json("""{"resourceType":"Organization","id":"org-ortho","name":"Concord Orthopaedics"}""", fhirJson)
                "Coverage" -> json(bundle(listOf(coverage("cov-1", "M-1"), coverage("cov-other", "other"))), fhirJson)
                "ExplanationOfBenefit" -> {
                    val since = url.queryParameter("service-date")
                    if (since != null && rejectServiceDate) return MockResponse().setResponseCode(400).setBody("""{"resourceType":"OperationOutcome"}""")
                    if (since != null) assertEquals("ge2024-11-18", since)
                    json(if (url.queryParameter("page") == "2") page2(ancient = since == null) else page1(), fhirJson)
                }
                else -> MockResponse().setResponseCode(404)
            }
        }

        fun bundle(resources: List<String>, next: String? = null) = """{"resourceType":"Bundle","type":"searchset",
            "link":[{"relation":"self","url":"$anthem/x"}${next?.let { """,{"relation":"next","url":"$it"}""" }.orEmpty()}],
            "entry":[${resources.joinToString(",") { """{"fullUrl":"$anthem/x","resource":$it,"search":{"mode":"match"}}""" }}]}"""

        fun page1() = bundle(
            listOf(paid(), partial(), denied()),
            next = "$anthem/ExplanationOfBenefit?patient=M-1&page=2",
        )

        fun page2(ancient: Boolean) = bundle(
            listOfNotNull(
                pending(), pharmacy(), stay(), dental(),
                eob("eob-error", "professional", "2026-09-09", """{"display":"Somewhere"}""", listOf(item(1, """{"text":"Mistake"}""", "2026-09-09")), total("submitted", 10.0), status = "entered-in-error"),
                eob("eob-theirs", "professional", "2026-09-09", """{"display":"Somewhere"}""", listOf(item(1, """{"text":"Not mine"}""", "2026-09-09")), total("submitted", 10.0), patient = "other"),
                if (version >= 2) eob(
                    "eob-new", "professional", "2026-11-16", """{"display":"Seacoast Lab"}""",
                    listOf(item(1, """{"text":"Allergy test"}""", "2026-11-16", adj("submitted", 120.0), adj("benefit", 0.0), denial("""{"text":"Not covered by your plan"}"""))),
                    total("submitted", 120.0) + "," + total("benefit", 0.0) + "," + total("memberliability", 120.0), created = "2026-11-17",
                ) else null,
                if (ancient) eob("eob-ancient", "professional", "2023-01-01", """{"display":"Long Ago Clinic"}""", listOf(item(1, """{"text":"Old visit"}""", "2023-01-01")), total("submitted", 50.0)) else null,
            ),
        )

        // ---- CARIN-like samples

        fun cat(system: String, code: String) = """{"coding":[{"system":"$system","code":"$code"}]}"""
        fun adj(code: String, value: Double) = """{"category":${cat("http://terminology.hl7.org/CodeSystem/adjudication", code)},"amount":{"value":$value,"currency":"USD"}}"""
        fun total(code: String, value: Double) = adj(code, value)
        fun denial(reason: String) = """{"category":${cat("http://hl7.org/fhir/us/carin-bb/CodeSystem/C4BBAdjudicationDiscriminator", "denialreason")},"reason":$reason}"""
        fun item(seq: Int, what: String, date: String, vararg adjudications: String) =
            """{"sequence":$seq,"productOrService":$what,"servicedDate":"$date","adjudication":[${adjudications.joinToString(",")}]}"""

        fun eob(
            id: String, type: String, start: String, provider: String, items: List<String>, totals: String,
            outcome: String = "complete", extra: String = "", patient: String = "M-1", status: String = "active", created: String = start,
            profile: String = "C4BB-ExplanationOfBenefit-Professional-NonClinician", subType: String? = null, end: String? = null,
        ) = """{"resourceType":"ExplanationOfBenefit","id":"$id","meta":{"profile":["http://hl7.org/fhir/us/carin-bb/StructureDefinition/$profile"]},
            "status":"$status","type":${cat("http://terminology.hl7.org/CodeSystem/claim-type", type)},${subType?.let { """"subType":${cat("http://hl7.org/fhir/us/carin-bb/CodeSystem/C4BBInstitutionalClaimSubType", it)},""" }.orEmpty()}
            "use":"claim","patient":{"reference":"Patient/$patient"},"billablePeriod":{"start":"$start"${end?.let { ""","end":"$it"""" }.orEmpty()}},
            "created":"${created}T12:00:00-05:00","insurer":{"display":"Anthem Blue Cross and Blue Shield"},"provider":$provider,"outcome":"$outcome",
            "identifier":[{"type":${cat("http://hl7.org/fhir/us/carin-bb/CodeSystem/C4BBIdentifierType", "uc")},"value":"CLM-$id"}],
            "item":[${items.joinToString(",")}],"total":[$totals]$extra}"""

        /** Paid: an office visit named only by its code (so it's called by its diagnosis). */
        fun paid() = eob(
            "eob-paid", "professional", "2026-10-02", """{"display":"Dover Family Practice"}""",
            listOf(item(1, """{"coding":[{"system":"http://www.ama-assn.org/go/cpt","code":"99213"}]}""", "2026-10-02", adj("submitted", 200.0), adj("eligible", 120.0), adj("benefit", 96.0))),
            listOf(total("submitted", 200.0), total("eligible", 120.0), total("benefit", 96.0), total("memberliability", 24.0)).joinToString(","),
            extra = ""","diagnosis":[{"sequence":1,"diagnosisCodeableConcept":{"coding":[{"system":"http://hl7.org/fhir/sid/icd-10-cm","code":"E03.9","display":"Hypothyroidism"}]},"type":[${cat("http://terminology.hl7.org/CodeSystem/ex-diagnosistype", "principal")}]}]""",
        )

        /** Partly paid: a hospital's outpatient claim, one line not covered (a reason code alone), its provider named only by reference. */
        fun partial() = eob(
            "eob-partial", "institutional", "2026-09-15", """{"reference":"Organization/org-ortho"}""",
            listOf(
                item(1, """{"text":"MRI of the knee"}""", "2026-09-15", adj("submitted", 1200.0), adj("eligible", 800.0), adj("benefit", 700.0), adj("memberliability", 100.0)),
                item(2, """{"text":"Knee brace"}""", "2026-09-15", adj("submitted", 300.0), adj("eligible", 100.0), adj("benefit", 0.0), adj("memberliability", 100.0),
                    denial("""{"coding":[{"system":"https://x12.org/codes/claim-adjustment-reason-codes","code":"96"}]}""")),
            ),
            listOf(total("submitted", 1500.0), total("eligible", 900.0), total("benefit", 700.0), total("memberliability", 200.0)).joinToString(","),
            profile = "C4BB-ExplanationOfBenefit-Outpatient-Institutional", subType = "outpatient",
        )

        /** Denied, with a reason in words, a diagnosis by its code and display, and the insurer's note. */
        fun denied() = eob(
            "eob-denied", "professional", "2026-11-03", """{"display":"Concord Hospital"}""",
            listOf(item(1, """{"text":"Physical therapy"}""", "2026-11-03", adj("submitted", 300.0), adj("benefit", 0.0), denial("""{"text":"This service needed approval before your visit"}"""))),
            listOf(total("submitted", 300.0), total("benefit", 0.0), total("memberliability", 300.0)).joinToString(","),
            created = "2026-11-10",
            extra = ""","diagnosis":[{"sequence":1,"diagnosisCodeableConcept":{"coding":[{"system":"http://hl7.org/fhir/sid/icd-10-cm","code":"M25.561","display":"Pain in right knee"}]}}],
                "processNote":[{"text":"You can appeal within 180 days."}]""",
        )

        /** Pending (queued); on a later read, denied. */
        fun pending() = if (version >= 2) {
            eob(
                "eob-pending", "professional", "2026-11-15", """{"display":"Seacoast Lab"}""",
                listOf(item(1, """{"text":"Blood test"}""", "2026-11-15", adj("submitted", 80.0), adj("benefit", 0.0), denial("""{"text":"Your plan needs a referral for this"}"""))),
                total("submitted", 80.0) + "," + total("benefit", 0.0) + "," + total("memberliability", 80.0), created = "2026-11-18",
            )
        } else {
            eob("eob-pending", "professional", "2026-11-15", """{"display":"Seacoast Lab"}""", listOf(item(1, """{"text":"Blood test"}""", "2026-11-15", adj("submitted", 80.0))), total("submitted", 80.0), outcome = "queued")
        }

        /** A prescription: the drug by its display (never its NDC code), days' supply, what was paid and the copay. */
        fun pharmacy() = eob(
            "eob-rx", "pharmacy", "2026-10-20", """{"display":"CVS Pharmacy"}""",
            listOf(item(1, """{"coding":[{"system":"http://hl7.org/fhir/sid/ndc","code":"00093-1054-01","display":"Estradiol 2 MG Oral Tablet"}]}""", "2026-10-20", adj("submitted", 25.0))),
            listOf(total("submitted", 25.0), total("benefit", 15.0), total("copay", 10.0)).joinToString(","),
            profile = "C4BB-ExplanationOfBenefit-Pharmacy",
            extra = ""","supportingInfo":[{"sequence":1,"category":${cat("http://hl7.org/fhir/us/carin-bb/CodeSystem/C4BBSupportingInfoType", "dayssupply")},"valueQuantity":{"value":30}}]""",
        )

        /** A hospital stay (inpatient institutional), over four days. */
        fun stay() = eob(
            "eob-stay", "institutional", "2026-06-01", """{"display":"Concord Hospital"}""",
            listOf(item(1, """{"text":"Room and board"}""", "2026-06-01")),
            listOf(total("submitted", 20000.0), total("eligible", 12000.0), total("benefit", 11000.0), total("memberliability", 1000.0)).joinToString(","),
            profile = "C4BB-ExplanationOfBenefit-Inpatient-Institutional", subType = "inpatient", end = "2026-06-04",
        )

        /** Dental, denied last year (old news at the first import), with a reason code alone. */
        fun dental() = eob(
            "eob-dental", "oral", "2025-03-01", """{"display":"Bright Smiles Dental"}""",
            listOf(item(1, """{"text":"Teeth cleaning"}""", "2025-03-01", adj("submitted", 150.0), adj("benefit", 0.0), denial("""{"coding":[{"system":"https://x12.org/codes/claim-adjustment-reason-codes","code":"119"}]}"""))),
            listOf(total("submitted", 150.0), total("benefit", 0.0), total("memberliability", 150.0)).joinToString(","),
            profile = "C4BB-ExplanationOfBenefit-Oral", created = "2025-03-20",
        )

        fun coverage(id: String, patient: String) = """{"resourceType":"Coverage","id":"$id","status":"active",
            "type":{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/v3-ActCode","code":"HIP","display":"health insurance plan policy"}]},
            "beneficiary":{"reference":"Patient/$patient"},"period":{"start":"2024-01-01"},"payor":[{"display":"Anthem Blue Cross and Blue Shield"}],
            "class":[{"type":${cat("http://terminology.hl7.org/CodeSystem/coverage-class", "group")},"value":"G123","name":"Acme Employees"},
                     {"type":${cat("http://terminology.hl7.org/CodeSystem/coverage-class", "plan")},"value":"P9","name":"Blue Access PPO"}]}"""
    }

    private val payer = Payer()
    private val server = MockWebServer().apply {
        dispatcher = payer
        start()
        payer.origin = url("/").toString().trimEnd('/')
    }

    private val logs = ListAppender<ILoggingEvent>().apply { start() }
    private val root = (LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger).also { it.addAppender(logs) }

    @After fun stop() {
        runCatching { server.shutdown() }
        root.detachAppender(logs)
    }

    private fun services(): Services {
        val db = Database.inMemory()
        Schema.migrate(db)
        return Services(
            ServerConfig(dataDir = Files.createTempDirectory("samh-test").toFile(), adminPassword = "break-glass-pw", outboundLoopback = true),
            db, SecretBox(Random.bytes(32)), passwords = Passwords(iterations = 1_000), clock = { now },
            foodDatabaseUrls = OpenFoodFacts.Urls("http://127.0.0.1:9/search", "http://127.0.0.1:9/product/"),
            recordsUrls = RecordsService.Urls("${payer.origin}/Endpoints/R4", "${payer.origin}/athena/fhir/r4", httpsOnly = false),
        ).also { it.medicalRecords.firstImportWaitMs = 30_000 }
    }

    private suspend fun setUp(s: Services, auth: ClientAuth = ClientAuth.SECRET) {
        s.settings.update { it.copy(records = RecordsSettings(anthem = PortalApp(true, "anthem-client-id", auth, fhirBaseUrl = payer.anthem))) }
    }

    private val answers = CopyOnWriteArrayList<String>()

    private suspend fun HttpResponse.seen(): HttpResponse = also { answers += bodyAsText() + " " + headers.entries().joinToString() }

    private fun ApplicationTestBuilder.noRedirects(): HttpClient = createClient { install(HttpCookies); followRedirects = false }

    private suspend fun HttpClient.login(username: String, password: String) = post("/api/auth/login") { json("""{"username":"$username","password":"$password"}""") }

    /** Signs in to the insurer and confirms it, as the app does: the connection's id, or the error said. */
    private suspend fun HttpClient.connectAnthem(): Pair<String?, String?> {
        val r = postJson("/api/records/connect", """{"organization":"Anthem","fhirBaseUrl":"${payer.anthem}","provider":"ANTHEM","app":true}""").seen()
        assertEquals(r.bodyAsText(), HttpStatusCode.OK, r.status)
        val authorize = r.obj().str("url").toHttpUrl().also { payer.expectedChallenge = it.queryParameter("code_challenge") }
        val back = get("/api/records/callback?code=good-code&state=${authorize.queryParameter("state")}").seen()
        assertEquals(HttpStatusCode.Found, back.status)
        val location = back.headers[HttpHeaders.Location]!!
        assertTrue(location, location.startsWith("samhealth://records?confirm="))
        val token = URLDecoder.decode(location.substringAfter("confirm="), Charsets.UTF_8)
        val confirmed = postJson("/api/records/confirm", """{"token":"$token"}""").seen()
        return if (confirmed.status == HttpStatusCode.OK) confirmed.obj().str("id") to null else null to confirmed.obj().str("error")
    }

    private suspend fun HttpClient.claims(query: String = "") = get("/api/claims$query").seen().json().jsonArray.map { it.jsonObject }

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()
    private fun JsonObject.texts(key: String): List<String> = this[key]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

    @Test
    fun `connect Anthem, read every kind of claim in plain words, page through them, and keep them sealed`() = serverTest(services()) { s ->
        setUp(s)
        s.settings.setRecordSecret(RecordProvider.ANTHEM, "anthem-client-secret")
        val me = noRedirects().also { it.login("admin", "break-glass-pw") }

        // Offered where people connect, at the admin's address alone.
        assertEquals(listOf("ANTHEM"), me.get("/api/records").obj()["providers"]!!.jsonArray.map { it.jsonPrimitive.content })
        val offered = me.get("/api/records/organizations?q=").seen().json().jsonArray.single().jsonObject
        assertEquals("Anthem", offered.str("name"))
        assertEquals(payer.anthem, offered.str("fhirBaseUrl"))
        assertEquals("ANTHEM", offered.str("provider"))
        assertEquals(HttpStatusCode.BadRequest, me.postJson("/api/records/connect", """{"organization":"x","fhirBaseUrl":"https://evil.example/fhir","provider":"ANTHEM"}""").status)

        // The sign-in: only what claims need.
        val start = me.postJson("/api/records/connect", """{"organization":"Anthem","fhirBaseUrl":"${payer.anthem}","provider":"ANTHEM"}""").obj().str("url").toHttpUrl()
        assertEquals("${payer.origin}/anthem/oauth2/authorize", start.newBuilder().query(null).build().toString())
        assertEquals(
            "launch/patient offline_access patient/Patient.read patient/Coverage.read patient/ExplanationOfBenefit.read patient/Organization.read patient/Practitioner.read",
            start.queryParameter("scope"),
        )
        assertEquals(payer.anthem, start.queryParameter("aud"))
        assertEquals("S256", start.queryParameter("code_challenge_method"))

        val (id, error) = me.connectAnthem()
        assertNull(error)
        assertNotNull(id)
        // The secret as HTTP Basic.
        val (exchange, auth) = payer.tokenRequests.single()
        assertEquals(Credentials.basic("anthem-client-id", "anthem-client-secret"), auth)
        assertNull(exchange["client_assertion"])

        val connection = me.get("/api/records").obj()["connections"]!!.jsonArray.single().jsonObject
        assertEquals("ANTHEM", connection.str("provider"))
        assertEquals("Anthem", connection.str("organization"))
        assertNull(connection["problem"])
        assertEquals(7, connection["claims"]!!.jsonPrimitive.content.toInt())
        assertTrue(connection["counts"]!!.jsonObject.isEmpty())
        // Paged, two years back, and the provider named only by reference read once; nothing clinical asked.
        assertTrue(payer.asked.any { it.requestUrl!!.encodedPath.endsWith("/ExplanationOfBenefit") && it.requestUrl!!.queryParameter("page") == "2" })
        assertEquals(1, payer.asked.count { it.requestUrl!!.encodedPath.endsWith("/Organization/org-ortho") })
        assertTrue(payer.asked.none { it.requestUrl!!.encodedPath.endsWith("/Observation") || it.requestUrl!!.encodedPath.endsWith("/MedicationRequest") })

        val all = me.claims()
        assertEquals(listOf("eob-pending", "eob-denied", "eob-rx", "eob-paid", "eob-partial", "eob-stay", "eob-dental").map { "CLM-$it" }, all.map { it.str("claimNumber") })
        fun claim(n: String) = all.first { it.str("claimNumber") == "CLM-$n" }

        claim("eob-paid").let {
            assertEquals("MEDICAL", it.str("type"))
            assertEquals("PAID", it.str("status"))
            assertEquals("Paid", it.str("statusText"))
            assertEquals("2026-10-02", it.str("serviceDate"))
            assertEquals("Dover Family Practice", it.str("provider"))
            // Called by its diagnosis: the code alone isn't words.
            assertEquals("Hypothyroidism", it.str("what"))
            assertEquals(20000L, it.long("billedCents"))
            assertEquals(12000L, it.long("allowedCents"))
            assertEquals(9600L, it.long("planPaidCents"))
            assertEquals(2400L, it.long("youOweCents"))
            assertEquals("Anthem Blue Cross and Blue Shield", it.str("insurer"))
            assertNull(it["deniedSeenAt"])
        }
        claim("eob-partial").let {
            assertEquals("PARTLY_PAID", it.str("status"))
            assertEquals("Concord Orthopaedics", it.str("provider"))
            assertEquals("MRI of the knee and Knee brace", it.str("what"))
            assertEquals(listOf("The plan doesn't cover it"), it.texts("denialReasons"))
            assertEquals(150000L, it.long("billedCents"))
            assertEquals(70000L, it.long("planPaidCents"))
            assertEquals(20000L, it.long("youOweCents"))
            val lines = it["lines"]!!.jsonArray.map { l -> l.jsonObject }
            assertEquals(listOf("MRI of the knee", "Knee brace"), lines.map { l -> l.str("what") })
            assertEquals(listOf("The plan doesn't cover it"), lines[1].texts("denialReasons"))
        }
        val deniedId = claim("eob-denied").let {
            assertEquals("DENIED", it.str("status"))
            assertEquals("Concord Hospital", it.str("provider"))
            assertEquals("Physical therapy", it.str("what"))
            assertEquals(listOf("Pain in right knee"), it.texts("diagnoses"))
            assertEquals(listOf("This service needed approval before your visit"), it.texts("denialReasons"))
            assertEquals(listOf("You can appeal within 180 days."), it.texts("notes"))
            assertEquals(30000L, it.long("youOweCents"))
            assertEquals(0L, it.long("planPaidCents"))
            assertEquals("2026-11-10", it.str("processedOn"))
            // Recent: news at the first import.
            assertEquals(now, it.long("deniedSeenAt"))
            it.str("id")
        }
        claim("eob-pending").let {
            assertEquals("PENDING", it.str("status"))
            assertEquals("Pending", it.str("statusText"))
            assertNull(it["planPaidCents"])
        }
        claim("eob-rx").let {
            assertEquals("PHARMACY", it.str("type"))
            assertEquals("PAID", it.str("status"))
            assertEquals("CVS Pharmacy", it.str("provider"))
            assertEquals("Estradiol 2 MG Oral Tablet", it.str("drug"))
            assertEquals("Estradiol 2 MG Oral Tablet", it.str("what"))
            assertEquals(30, it["daysSupply"]!!.jsonPrimitive.content.toInt())
            assertEquals("2026-10-20", it.str("fillDate"))
            assertEquals(1500L, it.long("planPaidCents"))
            assertEquals(1000L, it.long("youOweCents"))
        }
        claim("eob-stay").let {
            assertEquals("HOSPITAL_STAY", it.str("type"))
            assertEquals("2026-06-01", it.str("serviceDate"))
            assertEquals("2026-06-04", it.str("serviceEnd"))
        }
        claim("eob-dental").let {
            assertEquals("DENTAL", it.str("type"))
            assertEquals("DENIED", it.str("status"))
            assertEquals(listOf("You've reached the plan's limit for it"), it.texts("denialReasons"))
            // Old news at the first import: no Right now, no notification.
            assertNull(it["deniedSeenAt"])
        }
        // No billing codes in anything the apps get.
        val text = all.joinToString(" ") { it.toString() }
        for (code in listOf("99213", "E03.9", "M25.561", "00093-1054-01", "denialreason", "\"96\"", "\"119\"")) assertFalse(code, text.contains(code))

        // Filters: by status, by days.
        assertEquals(listOf("CLM-eob-denied", "CLM-eob-dental"), me.claims("?status=denied").map { it.str("claimNumber") })
        assertEquals(listOf("CLM-eob-pending", "CLM-eob-denied", "CLM-eob-rx"), me.claims("?days=30").map { it.str("claimNumber") })
        assertEquals(HttpStatusCode.BadRequest, me.get("/api/claims?status=NOPE").status)
        assertEquals(HttpStatusCode.NotFound, me.get("/api/claims/nope").status)

        // This year at a glance.
        val summary = me.get("/api/claims/summary").seen().obj()
        assertEquals(2026, summary["year"]!!.jsonPrimitive.content.toInt())
        assertEquals(6, summary["claims"]!!.jsonPrimitive.content.toInt())
        assertEquals(2210500L, summary.long("billedCents"))
        assertEquals(1181100L, summary.long("planPaidCents"))
        assertEquals(153400L, summary.long("youOwedCents"))
        assertEquals(1, summary["denied"]!!.jsonPrimitive.content.toInt())
        assertEquals(listOf("CLM-eob-denied", "CLM-eob-dental"), summary["newestDenials"]!!.jsonArray.map { it.jsonObject.str("claimNumber") })
        assertEquals(listOf(deniedId), summary["newDenials"]!!.jsonArray.map { it.jsonObject.str("id") })
        assertTrue(summary["connected"]!!.jsonPrimitive.boolean)
        assertEquals(now, summary.long("lastSyncAt"))
        val plan = summary["coverage"]!!.jsonArray.single().jsonObject
        assertEquals("Blue Access PPO", plan.str("plan"))
        assertEquals("2024-01-01", plan.str("memberSince"))
        assertEquals("Medical", plan.str("kind"))
        assertEquals("Anthem Blue Cross and Blue Shield", plan.str("insurer"))

        // Sealed: nothing of a claim, a plan or the access in the clear.
        val stored = s.db.tx { query("SELECT data FROM record_claims UNION ALL SELECT data FROM record_connections") { it.string("data") } }
        assertEquals(9, stored.size)
        for (d in stored) for (w in listOf("Concord", "Physical therapy", "CLM-", "Blue Access", "Estradiol", "AT-anthem", "RT-anthem", "DENIED")) assertFalse(w, d.contains(w))
        // No access, code, secret or upstream words reached an app or the log, nor what a claim says the log.
        val logged = logs.list.map { it.formattedMessage + " " + it.throwableProxy?.message } + com.health.server.util.RecentLog.latest()
        for (t in answers) for (w in listOf("AT-anthem", "RT-anthem", "good-code", "anthem-client-secret")) assertFalse("$w in $t", t.contains(w))
        for (t in logged) for (w in listOf("AT-anthem", "RT-anthem", "good-code", "anthem-client-secret", "Concord", "Physical therapy", "Estradiol", "CLM-")) assertFalse("$w in $t", t.contains(w))
    }

    @Test
    fun `a new denial is a Right now item until it's opened or put away, and on the timeline only on its day`() = serverTest(services()) { s ->
        setUp(s)
        val me = noRedirects().also { it.login("admin", "break-glass-pw") }
        val id = me.connectAnthem().first!!
        val denied = me.claims("?status=DENIED").first { it.str("claimNumber") == "CLM-eob-denied" }.str("id")

        suspend fun rightNow() = me.get("/api/feed").seen().obj()["now"]!!.jsonArray.map { it.jsonObject }.filter { it.str("kind") == "CLAIM_DENIED" }
        val item = rightNow().single()
        assertEquals("claim:$denied", item.str("id"))
        assertEquals("A claim was denied", item.str("title"))
        assertEquals("Concord Hospital, Nov 3", item.str("detail"))
        assertEquals("CLAIMS", item.str("page"))
        assertEquals(ClaimsService.PRIORITY, item["priority"]!!.jsonPrimitive.content.toInt())
        val action = item["action"]!!.jsonObject
        assertEquals("Open", action.str("label"))
        assertEquals("claim.open", action.str("action"))
        assertEquals(mapOf("claimId" to denied), action["ids"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })

        // On the timeline only on the day of the care, and only denials.
        suspend fun timeline(date: String) = me.get("/api/feed?date=$date").obj()["items"]!!.jsonArray.map { it.jsonObject }.filter { it.str("kind") == "CLAIM" }
        val onTheDay = timeline("2026-11-03").single()
        assertEquals("claim:$denied", onTheDay.str("id"))
        assertEquals("A claim was denied", onTheDay.str("title"))
        assertEquals("Concord Hospital · Physical therapy", onTheDay.str("detail"))
        assertTrue(onTheDay["allDay"]!!.jsonPrimitive.boolean)
        assertEquals(denied, onTheDay.str("ref"))
        assertEquals("CLAIMS", onTheDay.str("page"))
        for (day in listOf("2026-10-02", "2026-09-15", "2026-10-20", "2026-11-15", "2026-11-10")) assertTrue(day, timeline(day).isEmpty())
        assertEquals(1, timeline("2025-03-01").size)

        // Opened: seen, and Right now lets it go (it stays on its day).
        val opened = me.get("/api/claims/$denied").seen().obj()
        assertEquals(now, opened.long("seenAt"))
        assertTrue(rightNow().isEmpty())
        assertEquals(1, timeline("2026-11-03").size)
        assertTrue(me.get("/api/claims/summary").obj()["newDenials"]!!.jsonArray.isEmpty())

        // A later read: a pending claim now denied, and a new one denied. Both are news.
        payer.version = 2
        now += RecordsService.SYNC_GAP_MS
        assertEquals(HttpStatusCode.OK, me.post("/api/records/$id/sync") { csrf() }.status)
        val news = me.get("/api/claims/summary").obj()["newDenials"]!!.jsonArray.map { it.jsonObject }
        assertEquals(setOf("CLM-eob-pending", "CLM-eob-new"), news.map { it.str("claimNumber") }.toSet())
        assertEquals(listOf("Your plan needs a referral for this"), news.first { it.str("claimNumber") == "CLM-eob-pending" }.texts("denialReasons"))
        assertEquals(2, rightNow().size)
        // Put away: gone from Right now.
        val pendingId = news.first { it.str("claimNumber") == "CLM-eob-pending" }.str("id")
        val dismissed = me.post("/api/claims/$pendingId/dismiss") { csrf() }.obj()
        assertEquals(now, dismissed.long("dismissedAt"))
        assertEquals(listOf("CLM-eob-new"), rightNow().map { r -> me.claims().first { it.str("id") == r["action"]!!.jsonObject["ids"]!!.jsonObject.str("claimId") }.str("claimNumber") })
        // Read again without change: no news again; the one opened stays seen.
        now += RecordsService.SYNC_GAP_MS
        me.post("/api/records/$id/sync") { csrf() }
        assertEquals(1, rightNow().size)
        assertEquals(now - RecordsService.SYNC_GAP_MS * 2, me.claims().first { it.str("id") == denied }.long("seenAt"))
        // All seen, as the list does: none left.
        assertEquals(HttpStatusCode.OK, me.post("/api/claims/seen") { csrf() }.status)
        assertTrue(rightNow().isEmpty())
        assertEquals(HttpStatusCode.NotFound, me.post("/api/claims/nope/dismiss") { csrf() }.status)
    }

    @Test
    fun `never shared, never offered to the assistant or connector links`() = serverTest(services()) { s ->
        setUp(s)
        val me = noRedirects().also { it.login("admin", "break-glass-pw") }
        me.connectAnthem()
        val meId = s.users.list().first { it.username == "admin" }.id
        s.users.create("sam", "Sam", password = "sam-password-123")
        val sam = noRedirects().also { it.login("sam", "sam-password-123") }

        // Sam's own: nothing. Mine through a share of everything: refused, and nothing in the feed.
        assertTrue(sam.claims().isEmpty())
        assertEquals(HttpStatusCode.NotFound, sam.get("/api/claims/${me.claims().first().str("id")}").status)
        assertEquals(HttpStatusCode.OK, me.postJson("/api/shares", """{"username":"sam","modules":[${Module.entries.joinToString(",") { "\"${it.name}\"" }}]}""").status)
        assertEquals(SharedView.Need.Never, SharedView.requirement("/api/claims", null))
        assertEquals(SharedView.Need.Never, SharedView.requirement("/api/claims/summary", null))
        for (path in listOf("/api/claims", "/api/claims/summary", "/api/claims/x", "/api/records")) {
            assertEquals(path, HttpStatusCode.Forbidden, sam.get(path) { header(SharedView.HEADER, meId) }.status)
        }
        val viewed = sam.get("/api/feed?date=2026-11-03") { header(SharedView.HEADER, meId) }
        assertEquals(HttpStatusCode.OK, viewed.status)
        val body = viewed.bodyAsText()
        assertFalse(body, body.contains("CLAIM") || body.contains("denied") || body.contains("Concord"))

        // Not one of the assistant's tools, whatever it's allowed, and no connector tool mentions claims or says them.
        assertTrue(AiTools.MODULES.keys.none { "claim" in it || "insur" in it || "record" in it })
        val user = s.users.list().first { it.username == "admin" }
        val mcp = McpServer(s)
        val caller = McpServer.Caller(user, canLog = false, scope = Module.entries.toSet())
        val tools = mcp.assistantTools(caller)
        assertTrue(tools.isNotEmpty())
        for (t in tools) {
            for (w in listOf("claim", "insurer", "explanation of benefit", "anthem")) assertFalse("${t.name}: $w", (t.name + " " + t.description).lowercase().contains(w))
        }
        assertTrue(AiTools.allowed(tools, Module.entries.toSet()).none { "claim" in it.name })
        for (t in tools) {
            val out = try {
                mcp.runAssistantTool(caller, t.name, JsonObject(emptyMap()))
            } catch (e: Exception) {
                ""
            }
            for (w in listOf("Concord", "Physical therapy", "CLM-", "Blue Access", "Anthem")) assertFalse("${t.name} said $w", out.contains(w))
        }
    }

    @Test
    fun `paused, then disconnected keeping or deleting what came`() = serverTest(services()) { s ->
        setUp(s)
        val me = noRedirects().also { it.login("admin", "break-glass-pw") }
        val meId = s.users.list().first { it.username == "admin" }.id
        val id = me.connectAnthem().first!!

        // Where your data goes: the insurer, only while connected.
        val map = me.get("/api/privacy").obj()["destinations"]!!.jsonArray.map { it.jsonObject }
        val insurer = map.single { it.str("path") == "INSURER" }
        assertEquals("Your insurer", insurer.str("name"))
        assertEquals("Anthem, for your claims", insurer.str("who"))
        assertEquals("ON", insurer.str("state"))
        assertEquals(listOf(payer.anthem.toHttpUrl().host), insurer["hosts"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(map.none { it.str("path") == "HEALTH_RECORDS" })

        // Paused: nothing asked; records apart.
        s.privacy.set(meId, DataPath.INSURER, true)
        val asked = payer.asked.size
        assertTrue(me.get("/api/records").obj()["insurerPaused"]!!.jsonPrimitive.boolean)
        assertFalse(me.get("/api/records").obj()["paused"]!!.jsonPrimitive.boolean)
        val refused = me.post("/api/records/$id/sync") { csrf() }
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("Your insurer is paused in Settings › Where your data goes", refused.obj().str("error"))
        assertEquals(HttpStatusCode.Conflict, me.get("/api/records/organizations?q=").status)
        assertEquals(HttpStatusCode.Conflict, me.postJson("/api/records/connect", """{"organization":"Anthem","fhirBaseUrl":"${payer.anthem}","provider":"ANTHEM"}""").status)
        now += 24 * 3_600_000L
        s.medicalRecords.syncDue(now)
        assertEquals(asked, payer.asked.size)
        // What's here can still be read.
        assertEquals(7, me.claims().size)
        s.privacy.set(meId, DataPath.INSURER, false)

        // Disconnected, kept: the claims stay; nothing goes out any more (Anthem has no revoking).
        assertEquals(HttpStatusCode.OK, me.delete("/api/records/$id?keep=true") { csrf() }.status)
        assertEquals(RecordsService.DISCONNECTED, me.get("/api/records").obj()["connections"]!!.jsonArray.single().jsonObject.str("problem"))
        assertEquals(7, me.claims().size)
        assertTrue(me.get("/api/privacy").obj()["destinations"]!!.jsonArray.none { it.jsonObject.str("path") == "INSURER" })
        // And deleted: everything it brought goes.
        assertEquals(HttpStatusCode.OK, me.delete("/api/records/$id") { csrf() }.status)
        assertTrue(me.claims().isEmpty())
        assertFalse(me.get("/api/claims/summary").obj()["connected"]!!.jsonPrimitive.boolean)
        assertEquals(0L, s.db.tx { long("SELECT COUNT(*) FROM record_claims") })
    }

    @Test
    fun `with this server's key, Anthem gets a signed assertion, and an app it doesn't accept says so`() = serverTest(services()) { s ->
        setUp(s, ClientAuth.KEY)
        s.settings.setRecordSecret(RecordProvider.ANTHEM, "anthem-client-secret")
        val me = noRedirects().also { it.login("admin", "break-glass-pw") }
        assertNotNull(me.connectAnthem().first)
        val (exchange, auth) = payer.tokenRequests.single()
        assertNull(auth)
        assertEquals("anthem-client-id", exchange["client_id"])
        assertEquals(RecordsService.JWT_BEARER, exchange["client_assertion_type"])
        val keys = JWKSet.parse(client.get(RecordsService.JWKS_PATH).bodyAsText())
        val jwt = SignedJWT.parse(exchange["client_assertion"])
        assertEquals(JWSAlgorithm.RS384, jwt.header.algorithm)
        assertTrue(jwt.verify(RSASSAVerifier(keys.getKeyByKeyId(jwt.header.keyID).toRSAKey())))
        assertEquals("anthem-client-id", jwt.jwtClaimsSet.issuer)
        assertEquals(listOf("${payer.origin}/anthem/oauth2/token"), jwt.jwtClaimsSet.audience)

        // Not accepted (invalid_client): said plainly, nothing connected again.
        me.delete("/api/records/${me.get("/api/records").obj()["connections"]!!.jsonArray.single().jsonObject.str("id")}") { csrf() }
        payer.rejectClient = true
        val (none, said) = me.connectAnthem()
        assertNull(none)
        assertEquals(RecordsService.appRefused(RecordProvider.ANTHEM), said)
        assertEquals("Anthem hasn't accepted this server's app yet. Whoever runs this server can check Admin › Medical records", said)
        assertTrue(me.get("/api/records").obj()["connections"]!!.jsonArray.isEmpty())
    }

    @Test
    fun `an insurer that won't search by date gives everything, and only two years are kept`() = serverTest(services()) { s ->
        setUp(s)
        payer.rejectServiceDate = true
        val me = noRedirects().also { it.login("admin", "break-glass-pw") }
        assertNotNull(me.connectAnthem().first)
        val searches = payer.asked.filter { it.requestUrl!!.encodedPath.endsWith("/ExplanationOfBenefit") && it.requestUrl!!.queryParameter("page") == null }
        assertEquals(listOf("ge2024-11-18", null), searches.map { it.requestUrl!!.queryParameter("service-date") })
        val numbers = me.claims("?days=3650").map { it.str("claimNumber") }
        assertEquals(7, numbers.size)
        assertFalse(numbers.contains("CLM-eob-ancient"))
    }

    @Test
    fun `the admin page offers Anthem's addresses and checks the one chosen`() = serverTest(services()) { s ->
        val me = noRedirects().also { it.login("admin", "break-glass-pw") }
        val page = me.get("/api/admin/settings").obj()
        val presets = page["recordPresets"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("ANTHEM", "ANTHEM"), presets.map { it.str("provider") })
        assertEquals(
            listOf(
                "https://totalview.healthos.elevancehealth.com/resources/registered/AnthemBlueCrossBlueShield/api/v1/fhir",
                "https://sbx.totalview.healthos.elevancehealth.com/resources/registered/AnthemBlueCrossBlueShield/api/v1/fhir",
            ),
            presets.map { it.str("fhirBaseUrl") },
        )
        assertEquals("http://localhost/api/records/callback", page.str("recordsRedirectUri"))
        val settings = page["settings"]!!.jsonObject
        fun change(anthem: String) = """{"settings":${JsonObject(settings + ("records" to ApiJson.parseToJsonElement("""{"anthem":$anthem}""")))}}"""
        assertEquals(HttpStatusCode.BadRequest, me.putJson("/api/admin/settings", change("""{"enabled":true,"clientId":"x","fhirBaseUrl":"http://plain.example/fhir"}""")).status)
        assertEquals(HttpStatusCode.BadRequest, me.putJson("/api/admin/settings", change("""{"enabled":true,"clientId":"x"}""")).status)
        val saved = me.putJson("/api/admin/settings", change("""{"enabled":true,"clientId":" x ","auth":"SECRET","fhirBaseUrl":"${presets[1].str("fhirBaseUrl")}/"}"""))
        assertEquals(saved.bodyAsText(), HttpStatusCode.OK, saved.status)
        val anthem = s.settings.get().records.anthem
        assertEquals("x", anthem.clientId)
        assertEquals(presets[1].str("fhirBaseUrl"), anthem.fhirBaseUrl)
        assertEquals(listOf(RecordProvider.ANTHEM), s.settings.get().records.providers)
        // Named as its preset where people connect.
        assertEquals(listOf("Anthem (sandbox)"), me.get("/api/records/organizations?q=").json().jsonArray.map { it.jsonObject.str("name") })
        // A secret is set apart, like the others, and never sent back.
        me.putJson("/api/admin/settings", """{"settings":${me.get("/api/admin/settings").obj()["settings"]},"recordSecrets":{"ANTHEM":"anthem-client-secret"}}""")
        val afterPage = me.get("/api/admin/settings")
        val after = afterPage.bodyAsText()
        assertEquals(listOf("ANTHEM"), ApiJson.parseToJsonElement(after).jsonObject["recordSecretsSet"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(after.contains("anthem-client-secret"))
    }

    @Test
    fun `CARIN shapes in plain words`() {
        val zone = Days(ZoneOffset.UTC)
        val p = Payer().also { it.origin = "https://x.example" }
        fun obj(s: String) = ApiJson.parseToJsonElement(s).jsonObject
        // All toward the deductible: processed, said so.
        val deductible = Carin.claim(
            obj(p.eob("d", "professional", "2026-02-01", """{"display":"Clinic"}""", listOf(p.item(1, """{"text":"Visit"}""", "2026-02-01")),
                listOf(p.total("submitted", 150.0), p.total("benefit", 0.0), p.total("deductible", 150.0)).joinToString(","))),
            "Anthem", zone, "M-1",
        )!!.claim
        assertEquals(ClaimStatus.PAID, deductible.status)
        assertEquals("Went toward your deductible", deductible.statusText)
        assertEquals(15000L, deductible.youOweCents)
        // Every profile's type.
        assertEquals(ClaimType.VISION, Carin.typeOf(obj("""{"type":{"coding":[{"code":"vision"}]}}""")))
        assertEquals(ClaimType.HOSPITAL_STAY, Carin.typeOf(obj("""{"meta":{"profile":["http://hl7.org/fhir/us/carin-bb/StructureDefinition/C4BB-ExplanationOfBenefit-Inpatient-Institutional"]}}""")))
        assertEquals(ClaimType.MEDICAL, Carin.typeOf(obj("""{"type":{"coding":[{"code":"institutional"}]},"subType":{"coding":[{"code":"outpatient"}]}}""")))
        assertEquals(ClaimType.DENTAL, Carin.typeOf(obj("""{"type":{"coding":[{"code":"oral"}]}}""")))
        assertEquals(ClaimType.PHARMACY, Carin.typeOf(obj("""{"type":{"coding":[{"code":"pharmacy"}]}}""")))
        // A denial marked with a code nobody knows: no code shown, a plain sentence instead.
        val unknown = Carin.claim(
            obj(p.eob("u", "professional", "2026-02-01", """{"display":"Clinic"}""",
                listOf(p.item(1, """{"text":"Visit"}""", "2026-02-01", p.adj("benefit", 0.0), p.denial("""{"coding":[{"code":"Z9"}]}"""))), p.total("submitted", 10.0))),
            "Anthem", zone, "M-1",
        )!!.claim
        assertEquals(ClaimStatus.DENIED, unknown.status)
        assertEquals(listOf(Carin.NO_WORDS), unknown.denialReasons)
        // Someone else's, or entered in error: not shown.
        assertNull(Carin.claim(obj(p.eob("o", "professional", "2026-02-01", "{}", emptyList(), p.total("submitted", 1.0), patient = "other")), "Anthem", zone, "M-1"))
        assertNull(Carin.claim(obj(p.eob("e", "professional", "2026-02-01", "{}", emptyList(), p.total("submitted", 1.0), status = "entered-in-error")), "Anthem", zone, "M-1"))
        assertNull(Carin.coverage(obj(p.coverage("c", "other")), "Anthem", zone, "M-1"))
        // Another currency isn't counted as dollars.
        val euros = Carin.claim(obj(p.eob("x", "professional", "2026-02-01", "{}", emptyList(), p.total("submitted", 1.0).replace("USD", "EUR"))), "Anthem", zone, "M-1")!!.claim
        assertNull(euros.billedCents)
    }
}
