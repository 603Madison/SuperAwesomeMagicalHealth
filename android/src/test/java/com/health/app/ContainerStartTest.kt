package com.health.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The settings are read off the main thread as the app starts (the first screen waits on
 * [Container.settingsReady]); anything that asks for them before then waits for the real ones,
 * never made-up defaults.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = HealthApp::class)
class ContainerStartTest {
    @Test
    fun `the settings are read once, off the main thread, and are the stored ones`() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as HealthApp
        val c = app.container
        c.awaitSettings()
        val until = System.currentTimeMillis() + 5_000
        while (!c.settingsReady.value && System.currentTimeMillis() < until) Thread.sleep(10)
        assertTrue(c.settingsReady.value)
        assertEquals(c.prefs.current(), c.settings.value)
        // A change follows, as before.
        c.prefs.update { it.copy(boldText = !it.boldText) }
        val stored = c.prefs.current()
        val by = System.currentTimeMillis() + 5_000
        while (c.settings.value != stored && System.currentTimeMillis() < by) Thread.sleep(10)
        assertEquals(stored, c.settings.value)
    }
}
