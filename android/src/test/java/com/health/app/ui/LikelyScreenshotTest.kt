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
import androidx.compose.ui.test.performScrollTo
import com.health.api.LikelyTemperatureInput
import com.health.api.Metric
import com.health.api.Units
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.ui.body.BodyActions
import com.health.app.ui.body.BodyDetail
import com.health.app.ui.body.BodyDetailActions
import com.health.app.ui.body.BodyDetailScreen
import com.health.app.ui.body.BodyDetailState
import com.health.app.ui.body.BodyScreen
import com.health.app.ui.body.BodySpan
import com.health.app.ui.body.BodyState
import com.health.app.ui.body.LikelyLogicTest
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.modules.LocalArrangements
import com.health.app.ui.recent.Recent
import com.health.app.ui.recent.RecentFixtures
import com.health.app.ui.theme.HealthTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Locale

/**
 * Likely body temperature, with sample data: Body's temperature tile and the temperature details
 * with the estimate (and its dashed line) in °F, the switch once it's ready, and the quiet line
 * before then. PNGs in android/build/outputs/screenshots as likely_*.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h1500dp-xxhdpi")
class LikelyScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val f = RecentFixtures

    /** The ring's skin overnight, and nothing against the usual: the tile and the details show the skin's own. */
    private val readings = f.all.copy(series = f.all.series + f.series(Metric.SKIN_TEMPERATURE, f.skin))

    private fun render(dark: Boolean = false, readOnly: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent {
            HealthTheme(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, palette = Palette.AURORA) {
                CompositionLocalProvider(LocalArrangements provides null, LocalReadOnly provides readOnly) {
                    AppFrame(selected = "body", snackbar = remember { SnackbarHostState() }, onTab = {}, content = content)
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
    private fun hides(text: String) = assertEquals("Hides $text", 0, compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size)

    private fun ctx(units: Units) = BodyDetail.Ctx(units, f.zone, f.today)

    @Test
    fun theTileSaysTheLikelyBodyTemperature() {
        render {
            BodyScreen(
                BodyState(readings = readings, likely = LikelyLogicTest.readyAt98(f.skin), loading = false), Units.IMPERIAL, f.zone, BodyActions(), now = f.now,
            )
        }
        compose.onNodeWithText("Likely body temperature: 98.1 °F").performScrollTo()
        save("likely_tile_imperial")
    }

    @Test
    fun theDetailsShowTheEstimateDashedAndTheSwitch() {
        val changes = mutableListOf<LikelyTemperatureInput>()
        render {
            BodyDetailScreen(
                Recent.TEMPERATURE, BodyDetailState(BodySpan.DAY, readings = readings, likely = LikelyLogicTest.readyAt98(f.skin), loading = false),
                ctx(Units.IMPERIAL), BodyDetailActions(likely = { changes += it }),
            )
        }
        listOf("Likely body temperature", "98.1 °F", "An estimate, from your ring's 94.6 °F at ${Format.timeOfDay(f.skin.last().at, f.zone)}", "using 6 of your thermometer readings (±0.4 °F)", "(an estimate)").forEach(::shows)
        save("likely_detail_imperial")
        compose.onNodeWithText("Show likely body temperature").performScrollTo().performClick()
        assertEquals(listOf(LikelyTemperatureInput(show = false)), changes)
    }

    @Test
    fun readyButNotOnOffersTheSwitch() {
        render(dark = true) {
            BodyDetailScreen(
                Recent.TEMPERATURE, BodyDetailState(BodySpan.DAY, readings = readings, likely = LikelyLogicTest.readyAt98(f.skin).copy(show = false), loading = false),
                ctx(Units.METRIC), BodyDetailActions(),
            )
        }
        shows("Show likely body temperature")
        shows("runs cooler than the rest of you")
        hides("Likely body temperature: ")
        hides("(an estimate)")
        save("likely_detail_offered_dark")
    }

    @Test
    fun beforeItsReadyAQuietLine() {
        render {
            BodyDetailScreen(
                Recent.TEMPERATURE, BodyDetailState(BodySpan.DAY, readings = readings, likely = LikelyLogicTest.pending, loading = false),
                ctx(Units.IMPERIAL), BodyDetailActions(),
            )
        }
        shows("Take 3 more thermometer readings, on different days, to see your likely body temperature.")
        hides("Show likely body temperature")
        save("likely_detail_not_ready")
    }

    @Test
    fun viewingAShareShowsOnlyWhatThePersonShows() {
        render(readOnly = true) {
            BodyDetailScreen(
                Recent.TEMPERATURE, BodyDetailState(BodySpan.WEEK, likely = LikelyLogicTest.pending, loading = false), ctx(Units.METRIC), BodyDetailActions(),
            )
        }
        hides("Take 3 more")
        hides("Show likely body temperature")
    }
}
