package com.health.app.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.health.api.AccessEvent
import com.health.api.AccessHistory
import com.health.api.AccessKind
import com.health.api.AuthConfig
import com.health.api.DisclaimerStatus
import com.health.api.IdleSettings
import com.health.api.IdleSignOut
import com.health.api.SecondStep
import com.health.api.SecurityOverview
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.api.SignInSession
import com.health.api.TwoFactorSetup
import com.health.api.TwoFactorStatus
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.net.SignIn
import com.health.app.ui.security.AppLockScreen
import com.health.app.ui.security.DisclaimerScreen
import com.health.app.ui.security.RecoveryCodesView
import com.health.app.ui.security.RequiredFrame
import com.health.app.ui.security.SecurityActions
import com.health.app.ui.security.SecurityScreen
import com.health.app.ui.security.SecurityState
import com.health.app.ui.security.SetupActions
import com.health.app.ui.security.SetupState
import com.health.app.ui.security.TwoFactorSetupContent
import com.health.app.ui.security.TwoFactorSetupScreen
import com.health.app.ui.signin.CodeStep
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
 * Signing in safely, as Maddie would see it: the code step of a password sign-in, setting up
 * two-factor (and when the server asks for it first), her recovery codes, You › Security, the
 * first-run notice and the app's lock. PNGs in android/build/outputs/screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class SecurityScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 11, 30)
    private fun at(day: LocalDate, h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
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

    // ---- The code step

    private val config = AuthConfig("Health at home", "0.16.0", localLogin = true)
    private val step = CodeStep("https://health.home.arpa", SecondStep("tok", Long.MAX_VALUE), "Health at home")
    private val actions = SignInActions(checkServer = { config }, browserSignIn = { "123 456" }, passwordSignIn = { _, _, _ -> SignIn.PasswordResult.Done })

    @Test
    fun codeStep() {
        render { SignInScreen("health.home.arpa", finishing = false, error = null, actions = actions, initialConfig = "https://health.home.arpa" to config, initialCode = step) }
        shows("Enter your code")
        shows("Use a recovery code instead")
        shows("Back to your password")
        hides("Password")
        save("security_code_step")
    }

    @Test
    fun codeStepDark() {
        render(dark = true) { SignInScreen("health.home.arpa", finishing = false, error = null, actions = actions, initialConfig = "https://health.home.arpa" to config, initialCode = step) }
        save("security_code_step_dark")
    }

    // ---- Setting up two-factor

    private val setup = TwoFactorSetup(
        secret = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP",
        otpauthUri = "otpauth://totp/Health%20at%20home:maddie?secret=JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP&issuer=Health%20at%20home&algorithm=SHA1&digits=6&period=30",
        issuer = "Health at home", accountName = "maddie", expiresAt = Long.MAX_VALUE,
    )
    private val codes = listOf("abcde-fghjk", "mnpqr-stuvw", "xyz23-45678", "9abcd-efghj", "kmnpq-rstuv", "wxyz2-34567", "89abc-defgh", "jkmnp-qrstu", "vwxyz-23456", "789ab-cdefg")

    @Test
    fun twoFactorSetup() {
        render { Frame("security/two-factor") { TwoFactorSetupScreen(SetupState(setup, loading = false, code = "12345"), SetupActions(), onBack = {}) } }
        shows("Open in your authenticator app")
        shows("JBSW Y3DP")
        shows("Then type the 6-digit code")
        save("security_two_factor_setup")
    }

    @Test
    fun twoFactorSetupDark() {
        render(dark = true) { Frame("security/two-factor") { TwoFactorSetupScreen(SetupState(setup, loading = false), SetupActions(), onBack = {}) } }
        save("security_two_factor_setup_dark")
    }

    @Test
    fun twoFactorRequired() {
        render { RequiredFrame(onSignOut = {}) { TwoFactorSetupContent(SetupState(setup, loading = false), SetupActions(), required = true) } }
        shows("Your server asks everyone")
        shows("Sign out")
        save("security_two_factor_required")
    }

    @Test
    fun recoveryCodes() {
        render { Frame("security/two-factor") { TwoFactorSetupScreen(SetupState(setup, loading = false, codes = codes), SetupActions(), onBack = {}) } }
        shows("Your recovery codes")
        shows("abcde-fghjk")
        shows("789ab-cdefg")
        shows("I've saved them")
        save("security_recovery_codes")
    }

    @Test
    fun recoveryCodesDark() {
        render(dark = true) { Frame("security") { Column(Modifier.padding(16.dp)) { RecoveryCodesView(codes, {}, {}, {}, heading = "New codes: the old ones no longer work") } } }
        save("security_recovery_codes_dark")
    }

    // ---- You › Security

    private val overview = SecurityOverview(
        twoFactor = TwoFactorStatus(available = true, enabled = true, enabledAt = at(LocalDate.of(2026, 11, 3), 10), recoveryCodesLeft = 8),
        idle = IdleSettings(IdleSignOut.HOUR_1, 60, adminMaximum = IdleSignOut.DAY_1, choices = listOf(IdleSignOut.MINUTES_15, IdleSignOut.HOUR_1, IdleSignOut.HOURS_8, IdleSignOut.DAY_1)),
        disclaimer = DisclaimerStatus(show = false),
    )
    private val sessions = listOf(
        SignInSession("s1", SessionKind.APP, "Google Pixel 8", createdAt = at(LocalDate.of(2026, 11, 3), 10), lastSeenAt = now, expiresAt = 0, current = true, signedInFrom = "192.168.1.31", method = SignInMethod.TWO_FACTOR),
        SignInSession("s2", SessionKind.WEB, "Firefox on Windows", createdAt = at(today.minusDays(1), 19), lastSeenAt = now - 12 * 60_000, expiresAt = 0, signedInFrom = "192.168.1.20", method = SignInMethod.TWO_FACTOR),
        SignInSession("s3", SessionKind.WEB, "Safari on iPad", createdAt = at(LocalDate.of(2026, 10, 12), 8), lastSeenAt = now - 6 * 86_400_000L, expiresAt = 0, signedInFrom = "100.64.3.9", method = SignInMethod.PASSWORD),
    )
    private val history = AccessHistory(
        listOf(
            AccessEvent("h1", at(today, 9, 14), AccessKind.SIGN_IN, "Signed in with a password and a code", method = SignInMethod.TWO_FACTOR, ip = "192.168.1.31", device = "Google Pixel 8"),
            AccessEvent("h2", at(today, 3, 2), AccessKind.SIGN_IN_FAILED, "Wrong password", until = at(today, 3, 40), count = 6, ip = "203.0.113.77", device = "A browser", attention = true),
            AccessEvent("h3", at(today.minusDays(1), 19, 5), AccessKind.SIGN_IN, "Signed in with a password and a code", ip = "192.168.1.20", device = "Firefox on Windows", newDevice = true),
            AccessEvent("h4", at(today.minusDays(1), 12), AccessKind.SHARE_VIEWED, "Sam looked at what you share", until = at(today.minusDays(1), 18)),
            AccessEvent("h5", at(today.minusDays(3), 8, 30), AccessKind.RECORDS_SYNCED, "Anthem brought your claims up to date"),
        ),
        days = 30,
    )
    private val security = SecurityState(overview, sessions, history, overview.idle, loading = false)

    @Test
    @Config(qualifiers = "w411dp-h1900dp-xxhdpi")
    fun securityPage() {
        render { Frame("security") { SecurityScreen(security, SecurityActions(), now = now, zone = zone) } }
        shows("Two-factor sign-in")
        shows("On since 3 November 2026 · 8 recovery codes left")
        shows("Google Pixel 8 · this phone")
        shows("Sign out everywhere else")
        shows("Was this you?")
        shows("Your server allows up to 1 day.")
        save("security_page")
    }

    @Test
    fun securityPageDark() {
        render(dark = true) { Frame("security") { SecurityScreen(security, SecurityActions(), now = now, zone = zone) } }
        save("security_page_dark")
    }

    @Test
    fun securityPageOffWithoutScreenLock() {
        val off = security.copy(
            overview = overview.copy(twoFactor = TwoFactorStatus(available = true, enabled = false, clearedByAdminAt = now - 2 * 86_400_000L), passwordSetByAdminAt = now - 2 * 86_400_000L),
            canLock = false,
        )
        render { Frame("security") { SecurityScreen(off, SecurityActions(), now = now, zone = zone) } }
        shows("Set up")
        shows("An admin turned two-factor off")
        save("security_page_off")
    }

    // ---- The first-run notice, and the lock

    @Test
    fun disclaimer() {
        render { DisclaimerScreen(onGotIt = {}) }
        shows("isn't covered by HIPAA")
        shows("Got it")
        save("security_disclaimer")
    }

    @Test
    fun lockScreen() {
        render { AppLockScreen(canAsk = true, onUnlock = {}, onSettings = {}) }
        shows("SuperAwesomeMagicalHealth is locked")
        shows("Unlock")
        save("security_lock")
    }

    @Test
    fun lockScreenDarkWithoutScreenLock() {
        render(dark = true) { AppLockScreen(canAsk = false, onUnlock = {}, onSettings = {}) }
        shows("Open security settings")
        save("security_lock_no_screen_lock_dark")
    }
}
