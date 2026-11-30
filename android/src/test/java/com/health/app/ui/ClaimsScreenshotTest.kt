package com.health.app.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.health.api.Claim
import com.health.api.ClaimLine
import com.health.api.ClaimStatus
import com.health.api.ClaimType
import com.health.api.ClaimsSummary
import com.health.api.CoverageSummary
import com.health.api.HealthRecords
import com.health.api.RecordConnection
import com.health.api.RecordProvider
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.ui.care.CareActions
import com.health.app.ui.care.CareContext
import com.health.app.ui.care.CareData
import com.health.app.ui.care.CareScreen
import com.health.app.ui.care.CareState
import com.health.app.ui.claims.ClaimScreen
import com.health.app.ui.claims.ClaimState
import com.health.app.ui.claims.ClaimActions
import com.health.app.ui.claims.ClaimsActions
import com.health.app.ui.claims.ClaimsScreen
import com.health.app.ui.claims.ClaimsState
import com.health.app.ui.claims.ClaimsText
import com.health.app.ui.records.RecordsActions
import com.health.app.ui.records.RecordsScreen
import com.health.app.ui.records.RecordsState
import com.health.app.ui.theme.HealthTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Insurance claims from Anthem, as Maddie would see them: Care's Claims card, the Claims page (All
 * and Denied), a denied claim in full, a prescription, and Anthem in Medical records. PNGs in
 * android/build/outputs/screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class ClaimsScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 11, 30)
    private val now = today.atTime(15, 0).atZone(zone).toInstant().toEpochMilli()
    private val anthem = "Anthem Blue Cross and Blue Shield"

    private fun render(dark: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent { HealthTheme(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, palette = Palette.AURORA) { content() } }
    }

    @Composable
    private fun Frame(route: String, content: @Composable () -> Unit) {
        AppFrame(selected = tabOf(route), snackbar = remember { SnackbarHostState() }, onTab = {}, content = content)
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
        val dir = File("build/outputs/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun shows(text: String) = assertTrue("Shows $text", compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty())

    private val mri = Claim(
        "k1", "a1", ClaimType.MEDICAL, ClaimStatus.DENIED, "Denied", serviceDate = "2026-11-03", provider = "Concord Hospital",
        what = "MRI of the knee", diagnoses = listOf("Pain in right knee"), billedCents = 248_000, allowedCents = 182_000, planPaidCents = 0, youOweCents = 182_000,
        denialReasons = listOf("Your plan needed approval before this service (prior authorization), and it didn't have it."),
        notes = listOf("Provider may resubmit with authorization number."), insurer = anthem, claimNumber = "2026110300123", processedOn = "2026-11-18",
        lines = listOf(
            ClaimLine("MRI of the knee, without contrast", "2026-11-03", 210_000, 160_000, 0, 160_000, listOf("Prior authorization was needed")),
            ClaimLine("Reading the scan", "2026-11-03", 38_000, 22_000, 0, 22_000, listOf("Prior authorization was needed")),
        ),
        deniedSeenAt = now - 86_400_000L,
    )
    private val visit = Claim(
        "k2", "a1", ClaimType.MEDICAL, ClaimStatus.PAID, "Went toward your deductible", serviceDate = "2026-10-21", provider = "Dr Priya Shah",
        what = "Office visit", billedCents = 31_500, allowedCents = 18_900, planPaidCents = 0, youOweCents = 18_900, insurer = anthem, claimNumber = "2026102100456",
    )
    private val labs = Claim(
        "k3", "a1", ClaimType.MEDICAL, ClaimStatus.PAID, "Paid", serviceDate = "2026-10-02", provider = "Quest Diagnostics",
        what = "Comprehensive metabolic panel", billedCents = 21_400, allowedCents = 6_200, planPaidCents = 4_960, youOweCents = 1_240, insurer = anthem,
    )
    private val rx = Claim(
        "k4", "a1", ClaimType.PHARMACY, ClaimStatus.PAID, "Paid", serviceDate = "2026-11-04", provider = "CVS Pharmacy",
        what = "Estradiol 2 mg tablet", drug = "Estradiol 2 mg tablet", daysSupply = 30, fillDate = "2026-11-04",
        billedCents = 4_200, allowedCents = 1_800, planPaidCents = 800, youOweCents = 1_000, insurer = anthem, claimNumber = "RX55120931",
    )
    private val pending = Claim(
        "k5", "a1", ClaimType.HOSPITAL_STAY, ClaimStatus.PENDING, "Pending", serviceDate = "2026-11-24", serviceEnd = "2026-11-26",
        provider = "Dartmouth Hitchcock Medical Center", what = "Hospital stay", billedCents = 1_845_000, insurer = anthem,
    )
    private val partly = Claim(
        "k6", "a1", ClaimType.DENTAL, ClaimStatus.PARTLY_PAID, "Partly paid", serviceDate = "2026-09-15", provider = "Bright Smiles Dental",
        what = "Cleaning and X-rays", billedCents = 42_000, allowedCents = 30_000, planPaidCents = 18_000, youOweCents = 12_000, insurer = anthem,
        denialReasons = listOf("Your plan covers X-rays once a year, and you'd had them already."),
    )
    private val all = listOf(pending, rx, mri, visit, labs, partly)
    private val summary = ClaimsSummary(
        2026, claims = 23, billedCents = 3_245_000, planPaidCents = 412_350, youOwedCents = 98_420, denied = 2,
        newestDenials = listOf(mri), newDenials = listOf(mri),
        coverage = listOf(CoverageSummary("cv1", "a1", anthem, plan = "Blue Access PPO", kind = "Medical", memberSince = "2024-01-01")),
        connected = true, lastSyncAt = now - 3_600_000L,
    )
    private val state = ClaimsState(summary, all, loading = false)

    @Test
    fun claimsList() {
        render { Frame("claims") { ClaimsScreen(state, ClaimsActions(), today = today) } }
        shows("This year")
        shows("$4,123.50")
        shows("A new denial")
        shows("Blue Access PPO")
        save("claims_list")
    }

    @Test
    @Config(qualifiers = "w411dp-h1500dp-xxhdpi")
    fun claimsListDenied() {
        render(dark = true) { Frame("claims") { ClaimsScreen(state, ClaimsActions(), today = today, initialFilter = ClaimsText.Filter.DENIED) } }
        shows("Denied · 1")
        save("claims_list_denied_dark")
    }

    @Test
    @Config(qualifiers = "w411dp-h2200dp-xxhdpi")
    fun deniedClaim() {
        render { Frame("claims/k1") { ClaimScreen(ClaimState(mri, loading = false), ClaimActions(), today = today) } }
        shows("$1,820.00")
        shows("Why it wasn't paid")
        shows("prior authorization")
        shows("What you can do")
        shows("2026110300123")
        shows("Put away")
        save("claims_denied")
    }

    @Test
    fun deniedClaimDark() {
        render(dark = true) { Frame("claims/k1") { ClaimScreen(ClaimState(mri, loading = false), ClaimActions(), today = today) } }
        save("claims_denied_dark")
    }

    @Test
    @Config(qualifiers = "w411dp-h1500dp-xxhdpi")
    fun prescription() {
        render { Frame("claims/k4") { ClaimScreen(ClaimState(rx, loading = false), ClaimActions(), today = today) } }
        shows("The prescription")
        shows("30 days")
        save("claims_prescription")
    }

    @Test
    fun notConnected() {
        render { Frame("claims") { ClaimsScreen(ClaimsState(ClaimsSummary(2026), emptyList(), loading = false), ClaimsActions(), today = today) } }
        shows("No insurer connected")
        save("claims_not_connected")
    }

    @Test
    fun careCard() {
        val ctx = CareContext(now = now, zone = zone, today = today, modules = setOf(com.health.api.Module.APPOINTMENTS), claims = true, clock = { Format.timeOfDay(it, zone) })
        val care = CareState(today, CareData(claims = summary, appointments = emptyList(), day = null))
        render { Frame("care") { CareScreen(care, ctx, CareActions()) } }
        shows("Claims")
        shows("A new denial: Concord Hospital, 3 Nov")
        save("claims_care_card")
    }

    @Test
    fun anthemInRecords() {
        val connection = RecordConnection(
            "a1", anthem, "https://totalview.healthos.elevancehealth.com/resources/registered/Anthem/api/v1/fhir", RecordProvider.ANTHEM,
            connectedAt = now - 20 * 86_400_000L, lastSyncAt = now - 3_600_000L, keepsUpdating = true, claims = 23,
        )
        val records = RecordsState(HealthRecords(listOf(RecordProvider.EPIC, RecordProvider.ANTHEM), connections = listOf(connection)), loading = false)
        render { Frame("records") { RecordsScreen(records, RecordsActions(), now = now, zone = zone) } }
        shows("Anthem · your insurer")
        shows("sign in again every 90 days")
        shows("23 claims")
        shows("See your claims")
        shows("Your hospital, practice or insurer")
        save("claims_records_anthem")
    }

    @Test
    fun anthemPaused() {
        val connection = RecordConnection("a1", anthem, "https://x", RecordProvider.ANTHEM, connectedAt = now, lastSyncAt = now, keepsUpdating = true, claims = 23)
        val records = RecordsState(HealthRecords(listOf(RecordProvider.ANTHEM), connections = listOf(connection), insurerPaused = true), loading = false)
        render { Frame("records") { RecordsScreen(records, RecordsActions(), now = now, zone = zone) } }
        shows("Your insurer is paused")
        save("claims_records_anthem_paused")
    }
}
