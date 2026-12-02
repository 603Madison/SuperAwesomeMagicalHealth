package com.health.app.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.health.api.AuthConfig
import com.health.api.DisclaimerStatus
import com.health.api.IdleSettings
import com.health.api.Passkey
import com.health.api.PasskeyList
import com.health.api.SecurityOverview
import com.health.api.TwoFactorStatus
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.net.SignIn
import com.health.app.ui.security.SecurityActions
import com.health.app.ui.security.SecurityScreen
import com.health.app.ui.security.SecurityState
import com.health.app.ui.signin.SignInActions
import com.health.app.ui.signin.SignInScreen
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
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * Passkeys on the phone: "Sign in with a passkey" on the sign-in screen (only where the server and
 * the phone both can), and You › Security › Passkeys. PNGs in android/build/outputs/screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class PasskeysScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 11, 30)
    private fun at(day: LocalDate, h: Int) = day.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()
    private val now = at(today, 15)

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
    private fun hides(text: String) = assertEquals("Hides $text", 0, compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().size)

    // ---- Signing in

    private val config = AuthConfig("Health at home", "0.18.0", localLogin = true, passkeyRpId = "health.example.com")
    private fun actions(phoneCan: Boolean) = SignInActions(
        checkServer = { config }, browserSignIn = { "123 456" }, passwordSignIn = { _, _, _ -> SignIn.PasswordResult.Done },
        passkeySignIn = if (phoneCan) { _, _ -> true } else null,
    )

    @Test
    fun signInWithPasskey() {
        render { SignInScreen("health.example.com", finishing = false, error = null, actions = actions(true), initialConfig = "https://health.example.com" to config) }
        shows("Sign in with a passkey")
        shows("Password")
        save("passkeys_sign_in")
    }

    @Test
    fun signInWithPasskeyDark() {
        render(dark = true) { SignInScreen("health.example.com", finishing = false, error = null, actions = actions(true), initialConfig = "https://health.example.com" to config) }
        save("passkeys_sign_in_dark")
    }

    @Test
    fun noPasskeyWithoutCredentialManagerOrServer() {
        render { SignInScreen("health.example.com", finishing = false, error = null, actions = actions(false), initialConfig = "https://health.example.com" to config) }
        hides("Sign in with a passkey")
    }

    @Test
    fun noPasskeyWhereTheServerOffersNone() {
        render { SignInScreen("health.example.com", finishing = false, error = null, actions = actions(true), initialConfig = "https://health.example.com" to config.copy(passkeyRpId = null)) }
        hides("Sign in with a passkey")
    }

    // ---- You › Security › Passkeys

    private val overview = SecurityOverview(
        twoFactor = TwoFactorStatus(available = true, enabled = true, enabledAt = at(LocalDate.of(2026, 11, 3), 10), recoveryCodesLeft = 8),
        idle = IdleSettings(),
        disclaimer = DisclaimerStatus(show = false),
    )
    private val passkeys = PasskeyList(
        available = true, rpId = "health.example.com", confirmNeedsCode = true,
        passkeys = listOf(
            Passkey("p1", "Google Pixel 8", createdAt = at(today.minusDays(8), 10), lastUsedAt = at(today, 9), transports = listOf("hybrid", "internal"), synced = true),
            Passkey("p2", "YubiKey 5C", createdAt = at(LocalDate.of(2026, 10, 12), 8), transports = listOf("nfc", "usb")),
        ),
    )
    private val security = SecurityState(overview, emptyList(), null, overview.idle, loading = false, passkeys = passkeys, phonePasskeys = true)

    @Test
    @Config(qualifiers = "w411dp-h1400dp-xxhdpi")
    fun securityPasskeys() {
        render { Frame("security") { SecurityScreen(security, SecurityActions(), now = now, zone = zone) } }
        shows("Passkeys")
        shows("Google Pixel 8")
        shows("Synced passkey · added 22 Nov · used today")
        shows("Security key · added 12 Oct · not used yet")
        shows("Add a passkey")
        save("passkeys_security")
    }

    @Test
    @Config(qualifiers = "w411dp-h1400dp-xxhdpi")
    fun securityPasskeysDark() {
        render(dark = true) { Frame("security") { SecurityScreen(security, SecurityActions(), now = now, zone = zone) } }
        save("passkeys_security_dark")
    }

    @Test
    fun hiddenWhereThePhoneCant() {
        render { Frame("security") { SecurityScreen(security.copy(phonePasskeys = false), SecurityActions(), now = now, zone = zone) } }
        hides("Add a passkey")
    }
}
