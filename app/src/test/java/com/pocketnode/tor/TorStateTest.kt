package com.pocketnode.tor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TorStateTest {
    @Test
    fun theFirstGenerationKeepsTheFoldersAlreadyOnPhones() {
        assertEquals("tor_state", TorState.stateName(0))
        assertEquals("tor_cache", TorState.cacheName(0))
    }

    @Test
    fun eachResetGetsItsOwnFolders() {
        assertEquals("tor_state_g1", TorState.stateName(1))
        assertEquals("tor_cache_g1", TorState.cacheName(1))
        assertNotEquals(TorState.stateName(1), TorState.stateName(2))
    }

    @Test
    fun aResetIsNotRepeatedWithinTheInterval() {
        val now = 1_000_000_000_000L
        assertTrue(TorState.mayReset(0L, now)) // never reset before
        assertFalse(TorState.mayReset(now - 60_000, now))
        assertFalse(TorState.mayReset(now - TorState.MIN_RESET_INTERVAL_MS + 1, now))
        assertTrue(TorState.mayReset(now - TorState.MIN_RESET_INTERVAL_MS, now))
    }
}
