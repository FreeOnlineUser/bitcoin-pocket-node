package com.pocketnode.ssh

import com.jcraft.jsch.HostKeyRepository
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.util.Base64

class SshHostKeysTest {
    private val keyA = Base64.getDecoder().decode("AAAAC3NzaC1lZDI1NTE5AAAAIFUIEWd/z/6JeC52s8xUWl1PgV98gFwc1v6mGCImgYt1")
    private val keyB = Base64.getDecoder().decode("AAAAC3NzaC1lZDI1NTE5AAAAIIWmWNMs1J/C05sUm8mr4z9u6sfcU/18XVT9wV9JM18I")
    private val keyEcdsa = Base64.getDecoder().decode("AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBM9Bz1MgO5vl22epwPk1fGcivZVbjbUobdHWPc5GMJOu5EjfsvkzfdjY0eIoZBzPTkYazZxrp93tuVQA6uq2u7U=")

    private fun repo(file: File): HostKeyRepository = SshHostKeys.Tofu(file)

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

    @Test
    fun refusesAKnownHostOfferingAnotherKeyType() {
        val file = File.createTempFile("known_hosts", "")
        try {
            val first = repo(file)
            assertEquals(HostKeyRepository.OK, first.check("[umbrel.local]:22", keyA))
            assertEquals(HostKeyRepository.OK, first.check("10.0.1.5", keyA))

            // JSch alone calls this NOT_INCLUDED, which would read as a first contact
            assertEquals(HostKeyRepository.CHANGED, first.check("[umbrel.local]:22", keyEcdsa))
            assertEquals(HostKeyRepository.CHANGED, first.check("10.0.1.5", keyEcdsa))
            assertEquals(HostKeyRepository.CHANGED, repo(file).check("[umbrel.local]:22", keyEcdsa))

            // The refused key was not saved, and the original still works
            assertEquals(HostKeyRepository.OK, repo(file).check("[umbrel.local]:22", keyA))
            assertEquals(1, repo(file).getHostKey("[umbrel.local]:22", null).size)
        } finally {
            file.delete()
        }
    }

    @Test
    fun twoConnectionsOpenedTogetherBothKeepTheirPins() {
        val file = File.createTempFile("known_hosts", "")
        try {
            // Both made before either has connected, as with two sessions started at once
            val a = repo(file)
            val b = repo(file)
            assertEquals(HostKeyRepository.OK, a.check("node-a.local", keyA))
            assertEquals(HostKeyRepository.OK, b.check("node-b.local", keyB))

            // Saving B must not have dropped A: a different key for A is still a change
            assertEquals(HostKeyRepository.CHANGED, repo(file).check("node-a.local", keyB))
            assertEquals(HostKeyRepository.CHANGED, repo(file).check("node-b.local", keyA))
            assertEquals(HostKeyRepository.OK, a.check("node-b.local", keyB))
        } finally {
            file.delete()
        }
    }

    @Test
    fun forgettingAHostMakesItFirstUseAgain() {
        val file = File.createTempFile("known_hosts", "")
        try {
            assertEquals(HostKeyRepository.OK, repo(file).check("10.0.1.5", keyA))
            repo(file).remove("10.0.1.5", null)
            assertEquals(HostKeyRepository.OK, repo(file).check("10.0.1.5", keyB))
        } finally {
            file.delete()
        }
    }
}
