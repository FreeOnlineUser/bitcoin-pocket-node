package com.pocketnode.ssh

import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.util.Base64

class SshHostKeysTest {
    private val keyA = Base64.getDecoder().decode("AAAAC3NzaC1lZDI1NTE5AAAAIFUIEWd/z/6JeC52s8xUWl1PgV98gFwc1v6mGCImgYt1")
    private val keyB = Base64.getDecoder().decode("AAAAC3NzaC1lZDI1NTE5AAAAIIWmWNMs1J/C05sUm8mr4z9u6sfcU/18XVT9wV9JM18I")

    private fun repo(file: File): HostKeyRepository {
        val jsch = JSch()
        jsch.setKnownHosts(file.absolutePath)
        return SshHostKeys.Tofu(jsch.hostKeyRepository)
    }

    @Test
    fun trustsFirstKeyThenRefusesAChangedOne() {
        val file = File.createTempFile("known_hosts", "")
        try {
            val first = repo(file)
            assertEquals(HostKeyRepository.OK, first.check("[umbrel.local]:22", keyA))
            assertEquals(HostKeyRepository.OK, first.check("[umbrel.local]:22", keyA))

            // A fresh repository reads the saved key from the file, as after an app restart
            val later = repo(file)
            assertEquals(HostKeyRepository.OK, later.check("[umbrel.local]:22", keyA))
            assertEquals(HostKeyRepository.CHANGED, later.check("[umbrel.local]:22", keyB))

            // A different host is its own first use
            assertEquals(HostKeyRepository.OK, later.check("10.0.1.5", keyB))
        } finally {
            file.delete()
        }
    }
}
