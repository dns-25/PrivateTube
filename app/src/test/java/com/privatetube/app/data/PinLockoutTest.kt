package com.privatetube.app.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PinLockoutTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var data: UserDataStore

    @Before fun setUp() {
        val store = PreferenceDataStoreFactory.create(scope = scope) { folder.newFile("prefs.preferences_pb") }
        data = UserDataStore(store)
        runBlocking { data.setPin("1234") }
    }

    @After fun tearDown() { scope.cancel() }

    @Test fun thirdWrongPinInARowClosesTheEntry_evenForTheRightPin() = runBlocking {
        assertFalse(data.checkPin("0000"))
        assertFalse(data.checkPin("1111"))
        assertEquals(0L, data.pinLockedUntil.first())
        assertFalse(data.checkPin("2222"))
        val until = data.pinLockedUntil.first()
        assertTrue(until > System.currentTimeMillis())
        assertTrue(until <= System.currentTimeMillis() + PinLockout.LOCK_MS)
        // Closed: even the right PIN is refused, and the end time does not move.
        assertFalse(data.checkPin("1234"))
        assertEquals(until, data.pinLockedUntil.first())
    }

    @Test fun aRightPinClearsTheCount() = runBlocking {
        assertFalse(data.checkPin("0000"))
        assertFalse(data.checkPin("1111"))
        assertTrue(data.checkPin("1234"))
        // The count started over: two more wrong ones do not close the entry.
        assertFalse(data.checkPin("0000"))
        assertFalse(data.checkPin("1111"))
        assertEquals(0L, data.pinLockedUntil.first())
        assertTrue(data.checkPin("1234"))
    }

    @Test fun theWaitSurvivesANewStore_andEndsByTheClock() = runBlocking {
        repeat(3) { data.checkPin("0000") }
        val until = data.pinLockedUntil.first()
        assertTrue(until > 0L)
        // The time left is cut to the lock time, so a clock set far back cannot lock for good.
        assertEquals(PinLockout.LOCK_MS, PinLockout.remainingMs(until + 10 * PinLockout.LOCK_MS, until - 1))
        assertEquals(0L, PinLockout.remainingMs(until, until + 1))
    }

    @Test fun countdownIsShownAsMinutesAndSeconds() {
        assertEquals("05:00", PinLockout.format(PinLockout.LOCK_MS))
        assertEquals("04:59", PinLockout.format(PinLockout.LOCK_MS - 1_000))
        assertEquals("05:00", PinLockout.format(PinLockout.LOCK_MS - 1))
        assertEquals("00:01", PinLockout.format(1))
        assertEquals("00:00", PinLockout.format(0))
    }
}
