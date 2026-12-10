package com.pocketnode.tor

import com.pocketnode.tor.TorManager.TorStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class TorFailClosedTest {
    @Test
    fun onlyARunningProxySatisfiesTorSwitchedOn() {
        for (status in TorStatus.values()) {
            assertEquals(status.name, status != TorStatus.RUNNING, TorManager.wantedButNotReady(true, status))
        }
    }

    @Test
    fun torSwitchedOffNeverBlocks() {
        for (status in TorStatus.values()) {
            assertEquals(status.name, false, TorManager.wantedButNotReady(false, status))
        }
    }
}
