package com.health.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.health.api.LayoutPrefs
import com.health.api.Module
import com.health.api.QuickAction
import com.health.api.Units
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.components.Backdrop
import com.health.app.ui.components.LocalLayoutStore
import com.health.app.ui.components.MemoryLayoutStore
import com.health.app.ui.log.LogSheetActions
import com.health.app.ui.log.LogSheetContent
import com.health.app.ui.log.TemperatureDialog
import com.health.app.ui.theme.HealthTheme
import com.health.app.ui.today.TodayLayout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * + › Temperature, drawn to PNGs with sample data in °F: the + sheet with its Temperature tile
 * (offered by the day feed, Vitals off), and the entry with a reading typed in, and with °C typed
 * where °F is expected.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class TemperatureScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val zone = ZoneId.of("America/New_York")
    private val now = LocalDate.of(2026, 12, 4).atTime(9, 41).atZone(zone).toInstant().toEpochMilli()

    private fun render(dark: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent {
            HealthTheme(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, palette = Palette.AURORA) {
                CompositionLocalProvider(LocalLayoutStore provides remember { MemoryLayoutStore(LayoutPrefs()) }, LocalReadOnly provides false) {
                    AppFrame(selected = "today", snackbar = remember { SnackbarHostState() }, onTab = {}, canLog = true, content = content)
                }
            }
        }
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(bitmap)) }
        val dir = File("build/outputs/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The screen with the dialog open over it (a window of its own), as the phone shows it. */
    private fun saveWithDialog(name: String) {
        repeat(5) { ShadowLooper.idleMainLooper() }
        val view = compose.activity.window.decorView
        val dialog = checkNotNull(ShadowDialog.getLatestDialog()?.window?.decorView) { "No dialog is open" }
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread {
            val canvas = Canvas(bitmap)
            view.draw(canvas)
            canvas.drawColor(android.graphics.Color.argb(82, 0, 0, 0))
            canvas.save()
            canvas.translate((view.width - dialog.width) / 2f, (view.height - dialog.height) / 2f)
            dialog.draw(canvas)
            canvas.restore()
        }
        val dir = File("build/outputs/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Sleep and activity from a ring, Symptoms on, Vitals off: the day feed offers a temperature (a ring's likely body temperature). */
    private val modules = Module.DEFAULT + Module.SYMPTOMS

    @Composable
    private fun Plus(actions: LogSheetActions) {
        Backdrop {
            Column(Modifier.fillMaxSize().padding(top = 160.dp), verticalArrangement = Arrangement.Bottom) {
                Surface(shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        LogSheetContent(
                            emptyList(), "9:41 AM", null, "", TodayLayout.grid(TodayLayout.quickActions(modules, temperature = true), null), Units.IMPERIAL, actions,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun plusSheetOffersTemperature() {
        val quick = mutableListOf<QuickAction>()
        render { Plus(LogSheetActions(quick = { quick += it })) }
        compose.onNode(hasContentDescription("Log a temperature")).assertExists()
        save("plus_temperature")
        compose.onNode(hasContentDescription("Log a temperature")).performClick()
        assertEquals(listOf(QuickAction.TEMPERATURE), quick)
    }

    /**
     * The entry open over the + sheet, [text] typed in. Its number field never lets Compose settle
     * under Robolectric (on a phone it's fine; MealieScreenshotTest's servings are the same): set and
     * drawn without waiting for idle. What it reads and saves is TemperatureEntryTest's.
     */
    private fun entry(name: String, text: String, dark: Boolean = false) {
        compose.mainClock.autoAdvance = false
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                HealthTheme(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, palette = Palette.AURORA) {
                    CompositionLocalProvider(LocalLayoutStore provides remember { MemoryLayoutStore(LayoutPrefs()) }, LocalReadOnly provides false) {
                        AppFrame(selected = "today", snackbar = remember { SnackbarHostState() }, onTab = {}, canLog = true) {
                            Plus(LogSheetActions())
                            TemperatureDialog(Units.IMPERIAL, zone, onDismiss = {}, initialText = text, now = now) { _, _ -> }
                        }
                    }
                }
            }
        }
        saveWithDialog(name)
    }

    /** 100.4 typed in, in °F, taken now ("Today, 9:41 AM"). */
    @Test
    fun entryInFahrenheit() = entry("temperature_entry_f", "100.4")

    /** 37.8 typed where °F is expected: "That looks like °C. Your units are °F: 100.0 °F is the same." */
    @Test
    fun celsiusTypedWhereFahrenheitIsExpected() = entry("temperature_entry_celsius_dark", "37.8", dark = true)
}
