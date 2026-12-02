package com.health.app.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.dp
import com.health.api.DisclaimerStatus
import com.health.api.IdleSettings
import com.health.api.IdleSignOut
import com.health.api.KeyDeviceRequest
import com.health.api.Module
import com.health.api.OwnKeyProgress
import com.health.api.OwnKeySetup
import com.health.api.OwnKeyState
import com.health.api.OwnKeyStatus
import com.health.api.OwnKeyText
import com.health.api.SecurityOverview
import com.health.api.SessionKind
import com.health.api.SignInMethod
import com.health.api.TwoFactorStatus
import com.health.app.data.Palette
import com.health.app.data.ThemeMode
import com.health.app.ui.care.CareActions
import com.health.app.ui.care.CareArea
import com.health.app.ui.care.CareContext
import com.health.app.ui.care.CareData
import com.health.app.ui.care.CareParts
import com.health.app.ui.care.CareScreen
import com.health.app.ui.care.CareState
import com.health.app.ui.modules.meds.MedsActions
import com.health.app.ui.modules.meds.MedsScreen
import com.health.app.ui.modules.meds.MedsState
import com.health.app.ui.security.KeyBanner
import com.health.app.ui.security.KeyLock
import com.health.app.ui.security.KeyNote
import com.health.app.ui.security.KeyPageActions
import com.health.app.ui.security.KeyPageState
import com.health.app.ui.security.LocalUnlocker
import com.health.app.ui.security.LockedCard
import com.health.app.ui.security.OwnKeyOfferScreen
import com.health.app.ui.security.OwnKeyScreen
import com.health.app.ui.security.SecurityActions
import com.health.app.ui.security.SecurityScreen
import com.health.app.ui.security.SecurityState
import com.health.app.ui.security.UnlockState
import com.health.app.ui.security.Unlocker
import com.health.app.ui.theme.HealthTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
 * Your own key, as Maddie (who signs in through single sign-on) would see it: the one-time offer,
 * the page before it's on (the trade-offs), her recovery key shown once and two groups typed back,
 * re-sealing under way, the key on with a new device asking and work waiting, Security's card,
 * and a new phone that's locked (the banner, the key's page with the recovery key's entry, and
 * sealed areas showing the locked card in place of their content). PNGs in android/build/outputs/screenshots.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class OwnKeyScreenshotTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    init {
        Locale.setDefault(Locale.US)
    }

    private val zone = ZoneId.of("America/New_York")
    private val today = LocalDate.of(2026, 11, 30)
    private fun at(day: LocalDate, h: Int, m: Int = 0) = day.atTime(h, m).atZone(zone).toInstant().toEpochMilli()
    private val now = at(today, 15)

    private val unlocker = object : Unlocker {
        override val state: StateFlow<UnlockState> = MutableStateFlow(UnlockState())
        override fun unlock(recoveryKey: String) = Unit
    }

    private fun render(dark: Boolean = false, content: @Composable () -> Unit) {
        compose.setContent {
            HealthTheme(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, palette = Palette.AURORA) {
                CompositionLocalProvider(LocalUnlocker provides unlocker) { content() }
            }
        }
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

    private val key = "7K2M-QX4P-9TRB-HD3W-ZE8N-5VYC-JA6G-1FKS"
    private val setup = OwnKeySetup("set1", key, listOf(3, 7), expiresAt = Long.MAX_VALUE, tradeOffs = OwnKeyText.TRADE_OFFS)
    private val off = OwnKeyStatus(available = true)
    private val on = OwnKeyStatus(
        available = true, state = OwnKeyState.ON, since = at(LocalDate.of(2026, 11, 3), 10), recoveryKeyAt = at(LocalDate.of(2026, 11, 3), 10),
    )
    private val firefox = KeyDeviceRequest("s2", SessionKind.WEB, "Firefox on Windows", ip = "203.0.113.5", method = SignInMethod.SSO, at = now - 4 * 60_000)

    // ---- The one-time offer

    @Test
    fun offer() {
        render { OwnKeyOfferScreen(onSetUp = {}, onNotNow = {}) }
        shows("Lock your data with your own key?")
        shows("Set it up")
        shows("Not now")
        save("own_key_offer")
    }

    // ---- Turning it on

    @Test
    @Config(qualifiers = "w411dp-h1500dp-xxhdpi")
    fun offBeforeTurningOn() {
        render { Frame("security/key") { OwnKeyScreen(KeyPageState(off, loading = false), KeyPageActions(), now = now, zone = zone) } }
        shows("Before you turn it on")
        shows("If you lose every signed-in device and your recovery key")
        shows("Turn it on")
        shows("What it covers")
        shows("Not yet:")
        save("own_key_off")
    }

    @Test
    fun recoveryKeyShownOnce() {
        render { Frame("security/key") { OwnKeyScreen(KeyPageState(off, loading = false, setup = setup, typed = listOf("", "")), KeyPageActions(), now = now, zone = zone) } }
        shows("Save your recovery key")
        shows("7K2M")
        shows("1FKS")
        shows("Copy")
        shows("Save")
        shows("I've saved it")
        save("own_key_recovery_key")
    }

    @Test
    fun recoveryKeyShownOnceDark() {
        render(dark = true) { Frame("security/key") { OwnKeyScreen(KeyPageState(on, loading = false, setup = setup.copy(newRecoveryKey = true), typed = listOf("", "")), KeyPageActions(), now = now, zone = zone) } }
        shows("Your new recovery key")
        save("own_key_recovery_key_dark")
    }

    @Test
    fun typeBackTwoGroups() {
        val state = KeyPageState(off, loading = false, setup = setup, confirming = true, typed = listOf("9TRB", "JA6"))
        render { Frame("security/key") { OwnKeyScreen(state, KeyPageActions(), now = now, zone = zone) } }
        shows("Type groups 3 and 7 of your recovery key")
        shows("Group 3")
        shows("Group 7")
        shows("Show the key again")
        save("own_key_confirm")
    }

    @Test
    fun turningOn() {
        val turning = off.copy(state = OwnKeyState.TURNING_ON, progress = OwnKeyProgress(1840, 4210))
        render { Frame("security/key") { OwnKeyScreen(KeyPageState(turning, loading = false), KeyPageActions(), now = now, zone = zone) } }
        shows("Turning on")
        shows("1,840 of 4,210 done")
        hides("Before you turn it on")
        save("own_key_turning_on")
    }

    // ---- On: a new device asking, and work waiting for one

    private val busy = on.copy(
        devices = listOf(firefox),
        waiting = listOf("Medical records", "Weekly digest"), waitingSince = at(today, 9, 14),
    )

    @Test
    @Config(qualifiers = "w411dp-h1500dp-xxhdpi")
    fun onWithDeviceWaiting() {
        render { Frame("security/key") { OwnKeyScreen(KeyPageState(busy, loading = false), KeyPageActions(), now = now, zone = zone) } }
        shows("On since 3 November 2026")
        shows("Recovery key made 3 November 2026")
        shows("Firefox on Windows")
        shows("Approve")
        shows("Not me")
        shows("Medical records and Weekly digest")
        shows("New recovery key")
        shows("Turn off")
        save("own_key_on")
    }

    @Test
    @Config(qualifiers = "w411dp-h1500dp-xxhdpi")
    fun onWithDeviceWaitingDark() {
        render(dark = true) { Frame("security/key") { OwnKeyScreen(KeyPageState(busy, loading = false), KeyPageActions(), now = now, zone = zone) } }
        save("own_key_on_dark")
    }

    @Test
    @Config(qualifiers = "w411dp-h1300dp-xxhdpi")
    fun securityCard() {
        val overview = SecurityOverview(
            twoFactor = TwoFactorStatus(available = false, enabled = false),
            idle = IdleSettings(IdleSignOut.HOUR_1, 60, choices = listOf(IdleSignOut.MINUTES_15, IdleSignOut.HOUR_1, IdleSignOut.HOURS_8)),
            disclaimer = DisclaimerStatus(show = false),
        )
        val state = SecurityState(overview, emptyList(), null, overview.idle, loading = false, ownKey = busy)
        render { Frame("security") { SecurityScreen(state, SecurityActions(), now = now, zone = zone) } }
        shows("Your own key")
        shows("Waiting for your key")
        shows("Firefox on Windows")
        save("own_key_security_card")
    }

    // ---- A new phone, locked

    @Test
    @Config(qualifiers = "w411dp-h1100dp-xxhdpi")
    fun lockedSignIn() {
        val locked = on.copy(unlocked = false)
        render {
            Frame("security/key") {
                OwnKeyScreen(KeyPageState(locked, loading = false), KeyPageActions(), now = now, zone = zone)
            }
        }
        shows(KeyLock.WAITING_TITLE)
        shows("Recovery key")
        shows("Unlock")
        hides("New recovery key")
        save("own_key_locked_sign_in")
    }

    @Test
    fun lockedMedications() {
        val meds = MedsState(today, loading = false, error = OwnKeyText.LOCKED)
        render {
            Frame("meds") {
                Column(Modifier.fillMaxSize()) {
                    KeyBanner(onOpen = {})
                    MedsScreen(meds, zone, MedsActions())
                }
            }
        }
        shows(KeyLock.WAITING_TITLE)
        shows(OwnKeyText.LOCKED)
        shows("Enter your recovery key")
        hides("No medications yet")
        save("own_key_locked_meds")
    }

    @Test
    fun lockedCareDark() {
        val ctx = CareContext(now = now, zone = zone, today = today, modules = setOf(Module.MEDICATIONS, Module.APPOINTMENTS), clock = { com.health.app.ui.Format.timeOfDay(it, zone) })
        val parts = CareParts.of(CareArea.MEDICATIONS, ctx) + CareParts.of(CareArea.APPOINTMENTS, ctx)
        val state = CareState(today, CareData(), locked = parts, lockKind = KeyLock.Kind.SELF)
        render(dark = true) {
            Frame("care") {
                Column(Modifier.fillMaxSize()) {
                    KeyBanner(onOpen = {})
                    CareScreen(state, ctx, CareActions())
                }
            }
        }
        shows("Locked")
        hides("Nothing to show yet")
        save("own_key_locked_care_dark")
    }

    @Test
    fun lockedShare() {
        render {
            Frame("care") {
                Column(Modifier.padding(16.dp)) {
                    LockedCard(KeyLock.Kind.SHARE)
                    KeyNote("Sam hasn't turned on their own key, so your diary, medications and records aren't shared with them for now.")
                }
            }
        }
        shows(OwnKeyText.LOCKED_SHARE)
        hides("Enter your recovery key")
        save("own_key_locked_share")
    }
}
