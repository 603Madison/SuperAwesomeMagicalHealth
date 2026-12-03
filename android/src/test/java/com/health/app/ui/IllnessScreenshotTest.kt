package com.health.app.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.health.api.IllnessCheckIn
import com.health.api.IllnessCourse
import com.health.api.IllnessEpisode
import com.health.api.IllnessHelp
import com.health.api.IllnessLike
import com.health.api.IllnessOnset
import com.health.api.IllnessOverview
import com.health.api.IllnessPast
import com.health.api.IllnessPicture
import com.health.api.IllnessReason
import com.health.api.IllnessSignDay
import com.health.api.IllnessTest
import com.health.api.IllnessTestKind
import com.health.api.IllnessTestResult
import com.health.api.IllnessTrend
import com.health.api.IllnessUsual
import com.health.api.IllnessView
import com.health.api.Module
import com.health.api.Units
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.ui.care.CareActions
import com.health.app.ui.care.CareContext
import com.health.app.ui.care.CareData
import com.health.app.ui.care.CareScreen
import com.health.app.ui.care.CareState
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.theme.HealthTheme
import com.health.app.ui.tracking.IllnessActions
import com.health.app.ui.tracking.IllnessCheckInForm
import com.health.app.ui.tracking.IllnessScreen
import com.health.app.ui.tracking.IllnessState
import com.health.app.ui.tracking.IllnessText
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
 * Feeling ill, with sample data only: Care's Symptoms card while it's going on, the page (light,
 * dark and viewing a share), and today's check-in. PNGs in android/build/outputs/screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class IllnessScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 12, 3)
    private fun at(day: LocalDate, h: Int, m: Int = 0): Long = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
    private val now = at(today, 15, 0)
    private val onset = at(today.minusDays(3), 8)

    private fun render(dark: Boolean = false, readOnly: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent {
            HealthTheme(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, palette = Palette.AURORA) {
                CompositionLocalProvider(LocalReadOnly provides readOnly) { content() }
            }
        }
    }

    @Composable
    private fun Frame(route: String, content: @Composable () -> Unit) {
        AppFrame(selected = tabOf(route), snackbar = remember { SnackbarHostState() }, onTab = {}, content = content)
    }

    @Composable
    private fun Sheet(content: @Composable () -> Unit) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxSize()) { content() }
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

    // ---- Sample data: flu-like, day 4, one negative home test, easing.

    private val checkIns = listOf(
        IllnessCheckIn(at(today.minusDays(3), 18), mapOf("FEVER" to 2, "BODY_ACHES" to 3, "HEADACHE" to 2, "TIREDNESS" to 3, "CHILLS" to 2), feeling = 1, temperatureC = 38.9, helps = listOf("rest"), id = "c1"),
        IllnessCheckIn(at(today.minusDays(2), 9), mapOf("FEVER" to 2, "BODY_ACHES" to 3, "COUGH" to 1, "TIREDNESS" to 3, "HEADACHE" to 2), feeling = 1, helps = listOf("rest", "fluids"), id = "c2"),
        IllnessCheckIn(at(today.minusDays(1), 10), mapOf("FEVER" to 1, "BODY_ACHES" to 2, "COUGH" to 2, "TIREDNESS" to 2, "SORE_THROAT" to 1), feeling = 2, helps = listOf("rest", "fluids", "honey"), id = "c3"),
    )
    private val episode = IllnessEpisode(
        onset, onsetKind = IllnessOnset.SUDDEN, id = "i1", date = today.minusDays(3).toString(),
        tests = listOf(IllnessTest(at(today.minusDays(2), 10), IllnessTestKind.COVID_HOME, IllnessTestResult.NEGATIVE, "t1")),
    )
    private val help = IllnessHelp(
        "Call your local emergency number now if you have:",
        listOf(
            "Trouble breathing, or you're very short of breath",
            "Pain or pressure in your chest that doesn't go away",
            "New confusion, or you can't wake up or stay awake",
            "Lips, nails or skin that look pale, grey or blue",
            "A seizure",
            "Signs of severe dehydration: hardly peeing, or very dizzy when you stand",
        ),
        "Call a doctor today if:",
        listOf(
            "A fever or cough gets better, then comes back or gets worse",
            "A fever lasts more than 3 days, or a thermometer reads 39.4 °C or more",
            "You feel very unwell, or you're worried",
        ),
    )
    private val view = IllnessView(
        episode = episode,
        checkIns = checkIns,
        picture = IllnessPicture(
            mostLike = IllnessLike.FLU, alsoPossible = listOf(IllnessLike.COVID), headline = "Most like flu",
            reasons = listOf(
                IllnessReason(IllnessLike.FLU, "It came on suddenly, within a few hours"),
                IllnessReason(IllnessLike.FLU, "A fever, with aches and chills"),
                IllnessReason(IllnessLike.COVID, "A fever and aches can come with COVID too"),
                IllnessReason(IllnessLike.COLD, "A cold rarely brings a fever or bad aches", supports = false),
            ),
            testAdvice = "One negative home test isn't the final word: test again 48 hours after it (from Thu 3 Dec) to be surer.",
        ),
        course = IllnessCourse(
            day = 4, stage = "Usually past the worst by now; the fever often goes after 3 or 4 days",
            trend = IllnessTrend.EASING, trendText = "Easing",
            betterBy = "Most people with flu feel better within about a week (by about Sun 6 Dec).",
            next = listOf("A cough and tiredness can hang on for a week or two after the rest clears", "The fever often goes after 3 or 4 days"),
            feverDays = 3, lastFeverAt = at(today.minusDays(1), 10),
            aroundOthers = "Stay home and away from others until you've had no fever for 24 hours (without medicine for it) and you're feeling better; then take extra care for 5 days.",
        ),
        help = help,
        days = listOf(
            IllnessSignDay(today.minusDays(3).toString(), temperatureC = 38.9, restingHr = 68.0, load = 16),
            IllnessSignDay(today.minusDays(2).toString(), temperatureC = 38.6, restingHr = 70.0, load = 15),
            IllnessSignDay(today.minusDays(1).toString(), temperatureC = 38.1, restingHr = 65.0, load = 11),
            IllnessSignDay(today.toString(), restingHr = 62.0),
        ),
        usual = IllnessUsual(restingHr = 58.0),
        signs = listOf("Resting heart rate 12 bpm above your usual on day 2"),
        medicines = listOf("Paracetamol × 4"),
        line = "Feeling ill · day 4 · most like flu · easing",
    )
    private val past = listOf(IllnessPast("p1", at(LocalDate.of(2026, 3, 9), 9), at(LocalDate.of(2026, 3, 15), 9), 7, IllnessLike.COLD, line = "Felt ill for 7 days · most like a cold"))

    @Test
    fun careCard() {
        val ctx = CareContext(now = now, zone = zone, today = today, modules = setOf(Module.SYMPTOMS), clock = { Format.timeOfDay(it, zone) })
        val care = CareState(today, CareData(illness = IllnessOverview(open = view, past = past), day = null))
        render { Frame("care") { CareScreen(care, ctx, CareActions()) } }
        shows("Feeling ill · day 4")
        shows("most like flu · easing")
        shows("Check in")
        save("illness_care_card")
    }

    @Test
    @Config(qualifiers = "w411dp-h2600dp-xhdpi")
    fun page() {
        render { Frame(IllnessText.ROUTE) { IllnessScreen(IllnessState(IllnessOverview(view, past), view, loading = false), zone, Units.METRIC, IllnessActions(), now) } }
        shows("When to get help")
        shows("Call your local emergency number now")
        shows("Most like flu")
        shows("Only a test can tell COVID and flu apart")
        shows("How are you feeling today?")
        shows("Before")
        save("illness_page")
    }

    @Test
    @Config(qualifiers = "w411dp-h2600dp-xhdpi")
    fun pageDarkWithAnEarlyCall() {
        val early = view.copy(
            help = help.copy(
                earlyCall = "You may be more likely to get very ill with flu or COVID, so call your doctor early, even if you feel all right: for flu, treatment works best started within 2 days of the first symptoms, and can still help later; for COVID, it has to start within 5 to 7 days (by about Sat 5 Dec). Your doctor can say whether a treatment is right for you.",
                earlyReasons = listOf("asthma"),
                doctor = help.doctor.map { it.replace("39.4 °C", "103 °F") },
            ),
            checkedInToday = true,
        )
        render(dark = true) { Frame(IllnessText.ROUTE) { IllnessScreen(IllnessState(IllnessOverview(early, past), early, loading = false), zone, Units.IMPERIAL, IllnessActions(), now) } }
        shows("call your doctor early")
        shows("Checked in today")
        save("illness_page_dark")
    }

    @Test
    fun longerThanUsual() {
        val long = view.copy(
            course = view.course.copy(day = 9, trend = IllnessTrend.WORSE_AGAIN, trendText = "Worse again after getting better",
                callDoctor = "It got better, then worse again. That can mean a second infection, like a chest infection, so it's worth a call to your doctor today. If it's hard to breathe, call your local emergency number now."),
            line = "Feeling ill · day 9 · most like flu · worse again",
        )
        render { Frame(IllnessText.ROUTE) { IllnessScreen(IllnessState(IllnessOverview(long), long, loading = false), zone, Units.METRIC, IllnessActions(), now) } }
        shows("Worth a call to your doctor")
        save("illness_call_doctor")
    }

    @Test
    fun nothingGoingOn() {
        render { Frame(IllnessText.ROUTE) { IllnessScreen(IllnessState(IllnessOverview(past = past), loading = false), zone, Units.METRIC, IllnessActions(), now) } }
        shows("Not feeling well?")
        shows("I'm feeling ill")
        save("illness_none")
    }

    @Test
    @Config(qualifiers = "w411dp-h1400dp-xxhdpi")
    fun checkIn() {
        render { Sheet { IllnessCheckInForm(IllnessText.startFrom(checkIns.last(), now), 4, false, onSave = {}) } }
        shows("How are you feeling?")
        shows("Body aches · quite bad")
        shows("What helped")
        save("illness_check_in")
    }
}
