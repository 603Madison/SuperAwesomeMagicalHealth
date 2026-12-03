package com.health.app

import android.content.Context
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.health.api.Role
import com.health.api.User
import com.health.app.data.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The app starts and shows its first screen, signed out and signed in, with the Container made
 * as the phone makes it (HealthApp, the real settings store) and the main thread never stuck.
 *
 * 0.19.0 stayed on its splash screen: it read the settings off the main thread, and the read's
 * completion handler touched the lazily made settings flow while the main thread (or another)
 * held its lock waiting for that same read. Here the first read is slow, as the disk and the
 * keystore can be on a phone (the IO threads are kept busy for a moment while the app starts),
 * and in one case something on the main thread asks the Container for the settings at once,
 * before the activity draws. Every wait is bounded: a stuck main thread is noted and let go
 * ([MainThreadWatch]), and a first screen that doesn't come fails the test.
 */
@RunWith(RobolectricTestRunner::class)
class StartupTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @After
    fun signOutAgain() {
        runBlocking { Prefs(ApplicationProvider.getApplicationContext()).signOut(onPurpose = false) }
    }

    /** Opens MainActivity as the launcher does, and waits (a bounded while) for [text] on its first screen. */
    private fun opensTo(text: String) {
        assertNull(MainThreadWatch.blocked)
        val scenario = MainThreadWatch.guard("Opening the app") { ActivityScenario.launch(MainActivity::class.java) }
        assertNull(MainThreadWatch.blocked)
        try {
            compose.waitUntil(FIRST_SCREEN_MS) { attempt { compose.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false) }
        } finally {
            scenario?.close()
        }
        assertNull(MainThreadWatch.blocked)
    }

    @Test
    @Config(application = SignedOutApp::class)
    fun `signed out, the sign-in screen comes up`() = opensTo("Sign in")

    @Test
    @Config(application = SignedInApp::class)
    fun `signed in, Today comes up`() = opensTo("Today")

    @Test
    @Config(application = AskingEarlyApp::class)
    fun `something on the main thread asks for the settings before the first frame, and it still comes up`() = opensTo("Sign in")

    companion object {
        /** How long the first screen may take: far longer than it needs. */
        const val FIRST_SCREEN_MS = 30_000L
    }
}

/**
 * The main thread, watched: [guard] runs something on it and, if that hasn't finished within
 * [LIMIT_MS], notes it in [blocked] and interrupts every thread waiting in runBlocking (one of
 * them holds what the main thread is waiting for), so a deadlock fails the test instead of
 * hanging it.
 */
object MainThreadWatch {
    /** Far longer than a start takes, even the first in a test run (Robolectric loading everything): a deadlock is forever. */
    const val LIMIT_MS = 30_000L

    @Volatile
    var blocked: String? = null

    fun <T> guard(what: String, run: () -> T): T? {
        val main = Thread.currentThread()
        val done = CountDownLatch(1)
        val watcher = Thread {
            if (!done.await(LIMIT_MS, TimeUnit.MILLISECONDS)) {
                blocked = "$what kept the main thread waiting more than $LIMIT_MS ms, at:\n" + main.stackTrace.take(25).joinToString("\n") { "  at $it" }
                Thread.getAllStackTraces().filter { (_, stack) -> stack.any { it.methodName == "joinBlocking" } }.keys.forEach { it.interrupt() }
            }
        }.apply { isDaemon = true; start() }
        return try {
            run()
        } catch (e: Throwable) {
            if (blocked == null) throw e
            null
        } finally {
            done.countDown()
            watcher.join()
            // Clear an interrupt that arrived after the wait it was meant for.
            Thread.interrupted()
        }
    }
}

/**
 * HealthApp as a phone starts it, after the settings store is put as the test wants it, with the
 * first read of the settings slow ([slowFirstRead]); [askEarly] also asks the Container for the
 * settings on the main thread straight away.
 */
open class StartupApp(private val signedIn: Boolean, private val askEarly: Boolean = false) : HealthApp() {
    override fun onCreate() {
        MainThreadWatch.blocked = null
        prepare(this, signedIn)
        slowFirstRead()
        MainThreadWatch.guard("Starting the app") {
            super.onCreate()
            // Something on the main thread wanting the settings before the activity draws (a
            // receiver, a provider, an early screen): what deadlocked 0.19.0.
            if (askEarly) container.settings.value
        }
    }

    private fun prepare(context: Context, signedIn: Boolean) = runBlocking {
        val prefs = Prefs(context)
        // Nothing listens there: a request fails at once.
        if (signedIn) prefs.signIn("http://127.0.0.1:9", "a-token", User("u1", "maddie", "Maddie", Role.USER, createdAt = 0), "Health at home")
        else prefs.signOut(onPurpose = false)
    }

    /**
     * Keeps every IO thread busy for [SLOW_MS] from now: whatever the settings store reads on one
     * waits, as a slow disk or keystore would make it.
     */
    private fun slowFirstRead() {
        val release = CountDownLatch(1)
        val busy = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        repeat(2 * maxOf(64, Runtime.getRuntime().availableProcessors())) { busy.launch { release.await(SLOW_MS * 4, TimeUnit.MILLISECONDS) } }
        Thread {
            Thread.sleep(SLOW_MS)
            release.countDown()
        }.apply { isDaemon = true; start() }
    }

    private companion object {
        const val SLOW_MS = 300L
    }
}

class SignedOutApp : StartupApp(signedIn = false)

class SignedInApp : StartupApp(signedIn = true)

class AskingEarlyApp : StartupApp(signedIn = false, askEarly = true)
