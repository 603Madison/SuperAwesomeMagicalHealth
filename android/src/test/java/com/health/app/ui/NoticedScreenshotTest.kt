package com.health.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.health.api.AiFix
import com.health.api.AiFixKind
import com.health.api.AiInsight
import com.health.api.AiInsightFeedback
import com.health.api.AiInsightKind
import com.health.api.AiInsightSettings
import com.health.api.AiInsights
import com.health.api.AiModelCheck
import com.health.api.AiModelGuide
import com.health.api.AiModelSuggestion
import com.health.api.AiModelTestResult
import com.health.api.AiModelTier
import com.health.api.AiOwnModel
import com.health.api.AiProviderKind
import com.health.api.AiStatus
import com.health.api.AppPage
import com.health.api.Module
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.ui.ai.AiConsentScreen
import com.health.app.ui.ai.NoticedActions
import com.health.app.ui.ai.NoticedScreen
import com.health.app.ui.ai.NoticedState
import com.health.app.ui.ai.OwnModelActions
import com.health.app.ui.ai.OwnModelScreen
import com.health.app.ui.ai.OwnModelState
import com.health.app.ui.theme.HealthTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.ZoneId
import java.util.Locale

/** What your assistant noticed, a self-hosted assistant's notice, and one's own model, drawn to PNGs with sample data. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class NoticedScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val zone = ZoneId.of("America/New_York")
    private val now = 1_764_770_400_000L // 3 Dec 2025, 09:00 in New York

    private fun render(dark: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent {
            HealthTheme(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, palette = Palette.AURORA) {
                AppFrame(selected = "body", snackbar = remember { SnackbarHostState() }, onTab = {}, content = content)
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

    private val insights = AiInsights(
        insights = listOf(
            AiInsight(
                "data:dup", AiInsightKind.DATA, "A weight entered twice", "Two weights of 72.4 kg were entered by hand 2 minutes apart on 1 Dec.",
                module = Module.BODY, createdAt = now - 3_600_000,
                fix = AiFix(AiFixKind.DELETE_MEASUREMENT, "Delete the second one", "Delete the weight you entered on 1 Dec at 07:12 (72.4 kg)? This can't be undone.", ref = "41"),
            ),
            AiInsight(
                "ai:sleep", AiInsightKind.TREND, "Your nights are getting longer",
                "You slept 7 h 24 m a night this week, up from 6 h 51 m the week before. Bedtimes were steadier too.",
                module = Module.SLEEP, page = AppPage.SLEEP, model = "qwen3.5:9b on 192.168.1.20", createdAt = now - 7_200_000,
            ),
            AiInsight(
                "ai:steps", AiInsightKind.CELEBRATION, "Five days over your step goal",
                "You've been over 8,000 steps on five of the last seven days.",
                module = Module.ACTIVITY, model = "qwen3.5:9b on 192.168.1.20", createdAt = now - 10_800_000, feedback = AiInsightFeedback.HELPFUL,
            ),
        ),
        settings = AiInsightSettings(enabled = true, dataChecks = true, notify = true),
        lastRunAt = now - 3_600_000,
        model = "qwen3.5:9b on 192.168.1.20",
        cloud = false,
    )

    @Test
    fun noticed() {
        render { NoticedScreen(NoticedState(data = insights, loading = false), zone, Module.DEFAULT + Module.BODY, NoticedActions()) }
        save("noticed")
    }

    @Test
    fun noticedDark() {
        render(dark = true) { NoticedScreen(NoticedState(data = insights, loading = false), zone, Module.DEFAULT + Module.BODY, NoticedActions()) }
        save("noticed-dark")
    }

    @Test
    fun noticedOff() {
        render { NoticedScreen(NoticedState(data = AiInsights(), loading = false), zone, Module.DEFAULT, NoticedActions()) }
        save("noticed-off")
    }

    @Test
    fun selfHostedNotice() {
        val status = AiStatus(
            available = true, provider = "This server's own model", model = "qwen3.5:9b on 192.168.1.20", providerKind = AiProviderKind.SELF_HOSTED,
            cloud = false, host = "192.168.1.20", ownModelsAllowed = true, insightsAllowed = true, vision = true, dailyLimit = 40,
            dataNotice = "The assistant here runs on a model your server's admin runs on their own machines (at 192.168.1.20), not a company's cloud. " +
                "When you ask it something, your question and whatever health data it looks at go from this server to that machine, and nowhere else.",
            termsUrl = null, privacyUrl = null,
        )
        render { AiConsentScreen(status, setOf(Module.SLEEP, Module.ACTIVITY, Module.NUTRITION, Module.MIND), onBack = {}, onAgree = {}, onOwnModel = {}) }
        save("assistant-self-hosted")
    }

    @Test
    fun ownModel() {
        val guide = AiModelGuide(
            checked = "2026-12-03",
            tiers = listOf(
                AiModelTier("About 8 GB", "A laptop, or a small graphics card", listOf(AiModelSuggestion("qwen3.5:4b", "Qwen 3.5 4B", "3.4 GB", "Small and quick", vision = true, contextK = 256))),
                AiModelTier("12–16 GB", "Our first choice", listOf(AiModelSuggestion("qwen3.5:9b", "Qwen 3.5 9B", "6.6 GB", "Dependable tools and JSON", vision = true, contextK = 256))),
            ),
            notes = listOf("Run the model test after choosing one: it uses a made-up month, never anyone's real data."),
        )
        val test = AiModelTestResult(
            ok = true, model = "qwen3.5:9b", millis = 14_200,
            checks = listOf(
                AiModelCheck("Answers in JSON", true, "Its answer was the shape asked for."),
                AiModelCheck("Quotes only the numbers it was given", true, "Every number was in the summary."),
                AiModelCheck("Quick enough", true, "14 seconds."),
            ),
            summary = "This model works well here.",
        )
        render {
            OwnModelScreen(
                OwnModelState(loading = false, saved = AiOwnModel("http://192.168.1.20:11434/v1", "qwen3.5:9b", vision = true), guide = guide, test = test),
                OwnModelActions(),
            )
        }
        save("assistant-own-model")
    }
}
