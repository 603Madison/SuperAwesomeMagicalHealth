package com.health.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import com.health.app.ui.security.AppLockRoute
import com.health.app.ui.security.DisclaimerScreen
import com.health.app.ui.security.LockTiming
import com.health.app.ui.security.OwnKeyOfferScreen
import com.health.app.ui.security.OwnKeyWords
import com.health.app.ui.security.TwoFactorSetupRoute
import com.health.app.ui.security.WindowPrivacy
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import com.health.app.ui.MainScaffold
import com.health.app.ui.records.RecordsLogic
import com.health.app.ui.records.RecordsReturn
import com.health.app.ui.signin.ChoosePasswordRoute
import com.health.app.ui.signin.SignInRoute
import com.health.app.ui.theme.HealthTheme
import com.health.app.ui.theme.isAppInDarkTheme

/** The scrims Android's default edge-to-edge puts behind three-button navigation. */
private val LIGHT_SCRIM = android.graphics.Color.argb(0xe6, 0xFF, 0xFF, 0xFF)
private val DARK_SCRIM = android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b)

/** A FragmentActivity, so the progress photos' lock can ask for biometrics (androidx.biometric). */
class MainActivity : androidx.fragment.app.FragmentActivity() {
    /** A page a notification asked to open ("meds", "appointments", "digest"). */
    private val openRoute = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Only on a fresh start: turning the phone recreates the activity with the same intent, and
        // the sign-in link (and a notification's page) must be used once.
        if (savedInstanceState == null) handle(intent)
        val c = container
        setContent {
            val ready by c.settingsReady.collectAsState()
            // Until the settings are read (a moment, off the main thread), the window's own background.
            if (ready) App(c)
        }
    }

    @Composable
    private fun App(c: Container) {
        val settings by c.settings.collectAsState()
        val finishing by c.signIn.finishing.collectAsState()
        val signInError by c.signIn.error.collectAsState()
        val orchestrator by c.orchestratorSignIn.offer.collectAsState()
        val setupRequired by c.twoFactorSetupRequired.collectAsState()
        val disclaimer by c.showDisclaimer.collectAsState()
        val offerKey by c.offerOwnKey.collectAsState()
        val locked by c.appLock.locked.collectAsState()
        val lockMinutes by c.appLock.minutes.collectAsState()
        val scope = rememberCoroutineScope()
        // The app's lock: the window kept out of screenshots only while it's locked; the
        // recent-apps preview blank whenever the lock is on (Android 13 and later).
        LaunchedEffect(locked, lockMinutes, settings.signedIn) {
            WindowPrivacy.set(this@MainActivity, "app-lock", settings.signedIn && LockTiming.secure(lockMinutes, locked))
            WindowPrivacy.preview(this@MainActivity, settings.signedIn && LockTiming.hidePreview(lockMinutes))
        }
        // The status and navigation bars' icons follow the app's theme, which may not be the phone's.
        val dark = isAppInDarkTheme(settings.themeMode)
        LaunchedEffect(dark) {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT) { dark },
                navigationBarStyle = SystemBarStyle.auto(LIGHT_SCRIM, DARK_SCRIM) { dark },
            )
        }
        HealthTheme(settings.themeMode, settings.wallpaperColors, settings.boldText, settings.palette) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                val signedIn = settings.signedIn && !finishing && !orchestrator.working
                when {
                    // Locked: only the lock screen is drawn; what's behind it waits (background sync carries on).
                    signedIn && locked -> AppLockRoute(c.appLock)
                    // An admin set the password: the person chooses their own before anything else.
                    signedIn && settings.user?.mustChangePassword == true -> ChoosePasswordRoute()
                    // The first-run notice, once.
                    signedIn && disclaimer -> DisclaimerScreen(onGotIt = { scope.launch { c.acknowledgeDisclaimer() } })
                    // Then, once, the offer to lock their data with their own key (single sign-on accounts).
                    signedIn && offerKey -> OwnKeyOfferScreen(
                        onSetUp = {
                            openRoute.value = OwnKeyWords.ROUTE
                            scope.launch { c.putAwayKeyOffer() }
                        },
                        onNotNow = { scope.launch { c.putAwayKeyOffer() } },
                    )
                    // The server asks for two-factor: set it up before anything else.
                    signedIn && setupRequired -> TwoFactorSetupRoute(onBack = null, onDone = {}, required = true)
                    signedIn -> MainScaffold(open = openRoute.value, onOpened = { openRoute.value = null })
                    else -> SignInRoute(finishing || orchestrator.working, signInError)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    override fun onStart() {
        super.onStart()
        // Back in sight: locked if it was away as long as "Sign out automatically" says.
        container.appLock.started()
        // Opening the app is a good moment to bring in what the ring and watch recorded (once the
        // settings are read: the main thread doesn't wait for them).
        val c = container
        lifecycleScope.launch {
            c.awaitSettings()
            if (c.settings.value.signedIn) c.syncNowQuietly()
            // Not signed in: where someone is signed in to SuperAwesomeMagicalOrchestrator on this phone, as them (quietly).
            else c.orchestratorSignIn.opened(c.scope)
            c.resumeStrapRecording()
        }
    }

    override fun onStop() {
        super.onStop()
        container.appLock.stopped()
    }

    /** The server's sign-in page sends the app back here with its one-time code. */
    private fun handle(intent: Intent?) {
        intent?.getStringExtra(EXTRA_OPEN)?.takeIf { it.matches(Regex("[a-z][A-Za-z0-9/?=&._-]{0,99}")) }?.let { openRoute.value = it }
        val link = intent?.data ?: return
        if (link.scheme == "samhealth" && link.host == "records") return backFromPortal(intent, link)
        if (link.scheme != "samhealth" || link.host != "signed-in") return
        // Used once: the activity keeps the intent without it, and reopening from Recents (which
        // replays the intent that started the app) doesn't finish it again.
        setIntent(Intent(intent).setData(null))
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        // In the app's scope, so turning the phone or leaving the screen can't cut the exchange short.
        val c = container
        c.signIn.finishInBackground(link, c.scope)
    }

    /**
     * A patient portal's sign-in sent the phone back (samhealth://records?connected={id},
     * ?confirm={token} or ?error=…): Medical records opens, confirms where asked, loads again, and
     * says "Connected" or what went wrong.
     */
    private fun backFromPortal(intent: Intent, link: android.net.Uri) {
        setIntent(Intent(intent).setData(null))
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        RecordsReturn.pending.value = RecordsLogic.Return(link.getQueryParameter("connected"), RecordsLogic.returnError(link.getQueryParameter("error")), link.getQueryParameter("confirm"))
        openRoute.value = RecordsLogic.ROUTE
    }

    companion object {
        /** An extra naming the page to open, from a notification. */
        const val EXTRA_OPEN = "open"
    }
}
