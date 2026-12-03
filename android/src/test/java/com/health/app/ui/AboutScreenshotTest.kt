package com.health.app.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performScrollTo
import com.health.api.DataDestination
import com.health.api.DataMap
import com.health.api.DataPath
import com.health.api.DataPathState
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.ui.theme.HealthTheme
import com.health.app.ui.you.AboutActions
import com.health.app.ui.you.AboutScreen
import com.health.app.ui.you.AboutState
import com.health.app.ui.you.AboutText
import com.health.app.ui.you.HeartMomentContent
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
 * You › About, and the little heart seven taps on the version open (beating, light and dark; still,
 * for less motion; a resting heart without a reading). PNGs in android/build/outputs/screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class AboutScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val privacy = DataMap(listOf(DataDestination(DataPath.FOOD_DATABASE, "Open Food Facts", "", what = "", whenSent = "", state = DataPathState.ON)), "")

    private fun render(dark: Boolean, bold: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent { HealthTheme(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, bold = bold, palette = Palette.AURORA) { content() } }
    }

    @Composable
    private fun Frame(content: @Composable () -> Unit) {
        AppFrame(selected = tabOf(AboutText.ROUTE), snackbar = remember { SnackbarHostState() }, onTab = {}, content = content)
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

    private fun about(dark: Boolean, bold: Boolean = false) = render(dark, bold) {
        Frame { AboutScreen(AboutState(appVersion = "0.19.1", serverVersion = "0.19.1", privacy = privacy), AboutActions()) }
    }

    @Test
    fun aboutLight() {
        about(dark = false)
        shows("SuperAwesomeMagicalHealth")
        shows("Version 0.19.1")
        shows("Open source, GPL-3.0")
        shows("Privacy")
        shows("Terms of use")
        shows("Lexend")
        save("about-light")
    }

    @Test
    fun aboutDark() {
        about(dark = true)
        shows("Kokoro-82M")
        save("about-dark")
    }

    @Test
    fun aboutDarkBoldText() {
        about(dark = true, bold = true)
        save("about-dark-bold")
    }

    @Test
    fun aboutCreditsAtTheBottom() {
        about(dark = false)
        shows("Open Food Facts")
        compose.onAllNodesWithText("Built with", substring = true)[0].performScrollTo()
        save("about-light-bottom")
    }

    private fun heart(dark: Boolean, still: Boolean, line: String?, name: String) {
        compose.mainClock.autoAdvance = false
        render(dark) { HeartMomentContent(line, AboutText.beatInterval(64.0), still) {} }
        // At the first beat's peak (or, still, any moment).
        compose.mainClock.advanceTimeBy(110)
        shows("Live free and be well.")
        save(name)
    }

    @Test
    fun heartLight() = heart(dark = false, still = false, line = "Your heart's at 64 bpm right now", name = "about-heart-light")

    @Test
    fun heartDark() = heart(dark = true, still = false, line = "Your heart's at 64 bpm right now", name = "about-heart-dark")

    @Test
    fun heartStillForLessMotion() = heart(dark = false, still = true, line = "Your heart's at 64 bpm right now", name = "about-heart-still")

    @Test
    fun heartRestingWithoutAReading() = heart(dark = true, still = true, line = AboutText.heartLine(null, 0), name = "about-heart-resting")
}
