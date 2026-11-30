package com.health.app.ui.security

import android.app.Application
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The app's lock follows "Sign out automatically": after that long away, or on a cold start once it's passed; Off is no lock. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class LockTimingTest {
    private val minute = 60_000L

    @Test
    fun `it locks once it's been away as long as the choice says`() {
        assertFalse(LockTiming.locksOnReturn(15, leftAt = 1_000, now = 1_000 + 14 * minute))
        assertTrue(LockTiming.locksOnReturn(15, leftAt = 1_000, now = 1_000 + 15 * minute))
        assertTrue(LockTiming.locksOnReturn(60, leftAt = 1_000, now = 1_000 + 5 * 60 * minute))
        // Off: never.
        assertFalse(LockTiming.locksOnReturn(null, leftAt = 1_000, now = 1_000 + 999 * 60 * minute))
        // Never been away here (a first start): not locked.
        assertFalse(LockTiming.locksOnReturn(15, leftAt = null, now = 5_000))
        // The clock went back: locked, to be safe.
        assertTrue(LockTiming.locksOnReturn(15, leftAt = 10_000, now = 5_000))
    }

    @Test
    fun `a strong fingerprint or face, or the screen lock (Android 9 and 10 take what they can)`() {
        assertEquals(BIOMETRIC_STRONG or DEVICE_CREDENTIAL, LockTiming.authenticators(30))
        assertEquals(BIOMETRIC_STRONG or DEVICE_CREDENTIAL, LockTiming.authenticators(36))
        assertEquals(BIOMETRIC_WEAK or DEVICE_CREDENTIAL, LockTiming.authenticators(28))
        assertEquals(BIOMETRIC_WEAK or DEVICE_CREDENTIAL, LockTiming.authenticators(29))
    }

    @Test
    fun `screenshots are blocked only while locked, the preview whenever the lock is on`() {
        assertTrue(LockTiming.secure(15, locked = true))
        assertFalse(LockTiming.secure(15, locked = false))
        assertFalse(LockTiming.secure(null, locked = true))
        assertTrue(LockTiming.hidePreview(15))
        assertFalse(LockTiming.hidePreview(null))
    }

    @Test
    fun `notifications are discreet while locked, or while away long enough to be`() {
        assertTrue(LockTiming.discreet(15, locked = true, leftAt = null, now = 0, inSight = true))
        assertTrue(LockTiming.discreet(15, locked = false, leftAt = 0, now = 16 * minute, inSight = false))
        assertFalse(LockTiming.discreet(15, locked = false, leftAt = 0, now = 5 * minute, inSight = false))
        assertFalse(LockTiming.discreet(15, locked = false, leftAt = 0, now = 16 * minute, inSight = true))
        assertFalse(LockTiming.discreet(null, locked = false, leftAt = 0, now = 999 * minute, inSight = false))
    }

    @Test
    fun `the lock keeps the server's choice, and signing out forgets it`() {
        val context = RuntimeEnvironment.getApplication()
        val lock = AppLock(context)
        // Until the server says, the server's default: a week.
        assertEquals(10080, lock.minutes.value)
        lock.setMinutes(15)
        assertEquals(15, AppLock(context).minutes.value)
        lock.setMinutes(null)
        assertEquals(null, AppLock(context).minutes.value)
        lock.reset(signedOut = true)
        assertEquals(10080, lock.minutes.value)
        // This test phone has no screen lock: the app can't lock itself, however long it was away.
        lock.setMinutes(15)
        lock.stopped(now = 0)
        lock.started(now = 60 * minute)
        assertFalse(lock.locked.value)
    }
}
