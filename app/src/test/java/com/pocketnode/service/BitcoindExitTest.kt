package com.pocketnode.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BitcoindExitTest {

    @Test
    fun sigkillIsAKillBySystem() {
        assertEquals(9, BitcoindExit.signalOf(137))
        assertTrue(BitcoindExit.killedBySystem(137))
        assertEquals("killed (SIGKILL)", BitcoindExit.describe(137))
    }

    @Test
    fun ownExitsAndOtherSignalsAreNot() {
        for (code in listOf(0, 1, 2, 127, 128, 9)) {
            assertNull("$code", BitcoindExit.signalOf(code))
            assertFalse("$code", BitcoindExit.killedBySystem(code))
        }
        assertEquals("exit code 1", BitcoindExit.describe(1))
        // SIGTERM and SIGSEGV are signals, but not the system's kill
        assertFalse(BitcoindExit.killedBySystem(143))
        assertFalse(BitcoindExit.killedBySystem(139))
        assertEquals("killed by signal 11", BitcoindExit.describe(139))
    }

    @Test
    fun restartsWaitLongerThenStop() {
        assertEquals(30_000L, BitcoindExit.restartDelayMs(0))
        assertEquals(120_000L, BitcoindExit.restartDelayMs(1))
        assertEquals(480_000L, BitcoindExit.restartDelayMs(2))
        assertNull(BitcoindExit.restartDelayMs(BitcoindExit.MAX_RESTARTS))
        assertNull(BitcoindExit.restartDelayMs(10))
    }

    @Test
    fun anHourOfUptimeStartsTheCountAgain() {
        assertEquals(2, BitcoindExit.restartsSoFar(2, 59 * 60_000L))
        assertEquals(0, BitcoindExit.restartsSoFar(3, BitcoindExit.STABLE_UPTIME_MS))
        assertEquals(0, BitcoindExit.restartsSoFar(3, 5 * 60 * 60_000L))
    }
}
