package com.health.app.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.health.api.AppPage
import com.health.api.DayFeed
import com.health.api.DaySummary
import com.health.api.Food
import com.health.api.FoodSearch
import com.health.api.LayoutPrefs
import com.health.api.Meal
import com.health.api.Module
import com.health.api.Nutrients
import com.health.api.Point
import com.health.api.Score
import com.health.api.TimelineItem
import com.health.api.TimelineKind
import com.health.api.Units
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.net.LowDataReason
import com.health.app.net.NetState
import com.health.app.sync.QueuedLog
import com.health.app.ui.body.BodyActions
import com.health.app.ui.body.BodySpan
import com.health.app.ui.body.BodyScreen
import com.health.app.ui.body.BodyState
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.components.LocalLayoutStore
import com.health.app.ui.components.MemoryLayoutStore
import com.health.app.ui.food.AddFoodActions
import com.health.app.ui.food.AddFoodScreen
import com.health.app.ui.food.AddFoodState
import com.health.app.ui.theme.HealthTheme
import com.health.app.ui.today.TodayActions
import com.health.app.ui.today.TodayScreen
import com.health.app.ui.today.TodayState
import com.health.app.ui.you.YouActions
import com.health.app.ui.you.YouScreen
import com.health.app.ui.you.YouState
import org.junit.Assert.assertEquals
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
 * With no connection, and on a satellite link: Today from the phone's kept copy ("Offline · as of
 * 2:14 PM") with what was logged here in the day, waiting to send; You's low-data note; Body's year
 * and food search waiting, each with "Do it anyway". PNGs in android/build/outputs/screenshots as
 * offline_* and lowdata_*.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h1600dp-xxhdpi")
class OfflineScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val zone: ZoneId = ZoneId.of("America/New_York")
    private val today: LocalDate = LocalDate.of(2026, 11, 17)
    private fun at(h: Int, m: Int = 0): Long = today.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
    private val now = at(15, 5)
    private val satellite = NetState(online = true, lowData = LowDataReason.SATELLITE)

    private val summary = DaySummary(
        date = today.toString(),
        readiness = Score(84, "Good", emptyList()), sleep = Score(81, "Good", emptyList()), activity = Score(62, "Fair", emptyList()),
        steps = 5120, heartRate = listOf(Point(at(14, 10), 71.0)), hasData = true,
    )

    private val feed = DayFeed(
        today.toString(),
        items = listOf(
            TimelineItem("meal:lunch", TimelineKind.MEAL, at(12, 40), title = "Lunch", detail = "Lentil soup, bread · 540 kcal", module = Module.NUTRITION, page = AppPage.FOOD),
            TimelineItem("workout:w1", TimelineKind.WORKOUT, at(10, 5), end = at(10, 50), title = "Hike", detail = "45 min · 5,010 steps", page = AppPage.ACTIVITY, ref = "w1"),
            TimelineItem("meal:breakfast", TimelineKind.MEAL, at(7, 30), title = "Breakfast", detail = "Oatmeal, coffee · 420 kcal", module = Module.NUTRITION, page = AppPage.FOOD),
        ),
    )

    /** Logged at the trailhead with no signal: kept on the phone, in order. */
    private val waiting = listOf(
        QueuedLog(method = "POST", path = "/api/water", kind = TimelineKind.DRINK, title = "Water", detail = "500 ml", at = at(14, 40), date = today.toString()),
        QueuedLog(method = "POST", path = "/api/mind/moods", kind = TimelineKind.MOOD, title = "Mood", at = at(14, 52), date = today.toString()),
        QueuedLog(method = "POST", path = "/api/measurements", kind = TimelineKind.BLOOD_PRESSURE, title = "Blood pressure", detail = "128/82", at = at(14, 58), date = today.toString()),
    )

    private fun render(dark: Boolean = false, palette: Palette = Palette.AURORA, selected: String = "today", content: @Composable () -> Unit) {
        compose.setContent {
            HealthTheme(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, palette = palette) {
                CompositionLocalProvider(LocalLayoutStore provides remember { MemoryLayoutStore(LayoutPrefs()) }, LocalReadOnly provides false) {
                    AppFrame(selected = selected, snackbar = remember { SnackbarHostState() }, onTab = {}, content = content)
                }
            }
        }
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

    private fun count(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size

    @Composable
    private fun OfflineToday() = TodayScreen(
        TodayState(today, today, summary, feed = feed, loading = false), Units.METRIC, zone, TodayActions(),
        now = now, offlineAsOf = at(14, 14), waiting = waiting,
    )

    @Test
    fun offlineToday() {
        render { OfflineToday() }
        shows("Offline · as of 2:14")
        shows("What you log is kept on this phone and sent when you're back.")
        listOf("Water", "500 ml · Waiting to send", "Mood", "Blood pressure", "128/82 · Waiting to send", "Lunch", "Hike", "Breakfast").forEach(::shows)
        assertEquals(3, count("Waiting to send"))
        // No error in place of the day.
        assertEquals(0, count("Couldn't load"))
        save("offline_today")
    }

    @Test
    fun offlineTodayDark() {
        render(dark = true, palette = Palette.OCEAN) { OfflineToday() }
        save("offline_today_dark")
    }

    @Test
    @Config(qualifiers = "w411dp-h1300dp-xxhdpi")
    fun lowDataYou() {
        render(selected = "you") { YouScreen(YouState(privacy = "2 ways out on", net = satellite), YouActions(), now = now, zone = zone) }
        shows("Low-data mode (satellite)")
        shows("Sending only what matters, compressed")
        save("lowdata_you")
    }

    @Test
    fun lowDataBodyYear() {
        var asked = 0
        render(selected = "body") {
            BodyScreen(
                BodyState(span = BodySpan.YEAR, loading = false, deferred = true), Units.METRIC, zone, BodyActions(loadAnyway = { asked++ }),
                net = satellite, now = now,
            )
        }
        shows("Low-data mode (satellite): the year's chart waits for a faster connection.")
        compose.onNodeWithText("Do it anyway").performClick()
        assertEquals(1, asked)
        save("lowdata_body_year")
    }

    @Test
    fun lowDataFoodSearch() {
        val mine = listOf(Food(name = "Lentil soup", serving = "1 bowl", nutrients = Nutrients(320.0, 18.0)))
        var anyway = 0
        render {
            AddFoodScreen(
                Meal.DINNER, AddFoodState(query = "lentil", results = FoodSearch(mine, emptyList()), recent = mine, searchedMine = true),
                AddFoodActions(searchAnyway = { anyway++ }), net = satellite,
            )
        }
        shows("searching your own foods only")
        shows("Lentil soup")
        compose.onNodeWithText("Do it anyway").performClick()
        assertEquals(1, anyway)
        save("lowdata_food_search")
    }
}
