package com.pocketnode.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShellSafeTest {
    @Test
    fun ordinaryPathsPass() {
        assertEquals("/home/umbrel/umbrel/app-data/bitcoin/data/bitcoin", ShellSafe.path("/home/umbrel/umbrel/app-data/bitcoin/data/bitcoin"))
        assertEquals("/mnt/hdd/bitcoin", ShellSafe.path("  /mnt/hdd/bitcoin\n"))
        assertEquals("/var/lib/docker/volumes/bitcoin_data/_data", ShellSafe.path("/var/lib/docker/volumes/bitcoin_data/_data"))
    }

    @Test
    fun pathsThatAreAlsoShellSyntaxAreRefused() {
        for (bad in listOf(
            "/tmp/\$(touch /pwned)/bitcoin", "/tmp/`id`/bitcoin", "/a; reboot", "/a b", "/a'b", "/a\"b",
            "/a\nSCRIPT\nid", "/a|b", "/a&b", "/a>b", "/a/../etc", "relative/path", "", "/a\\b", "/a*",
        )) {
            assertEquals(bad, "", ShellSafe.path(bad))
        }
        assertEquals("", ShellSafe.path(null))
    }

    @Test
    fun containerNames() {
        assertEquals("bitcoin_bitcoind_1", ShellSafe.name("bitcoin_bitcoind_1"))
        assertEquals("bitcoin-app.1", ShellSafe.name(" bitcoin-app.1 "))
        assertNull(ShellSafe.name("bitcoin; id"))
        assertNull(ShellSafe.name("\$(id)"))
        assertNull(ShellSafe.name(""))
        assertNull(ShellSafe.name("-x"))
    }

    @Test
    fun cappedOutputStopsGrowing() {
        val out = ShellSafe.CappedOutput(max = 10)
        out.write(ByteArray(6) { 1 }, 0, 6)
        out.write(ByteArray(6) { 2 }, 0, 6)
        out.write(3)
        assertEquals(10, out.size())
    }
}
