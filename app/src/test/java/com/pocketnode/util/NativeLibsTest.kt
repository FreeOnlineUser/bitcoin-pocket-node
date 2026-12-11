package com.pocketnode.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * The bundled native libraries must be the files listed in scripts/native/SHA256SUMS,
 * which are the ones scripts/native/build.sh produces (docs/NATIVE-LIBS.md). A library
 * swapped in without updating that list, or a list edited without the library, fails here.
 */
class NativeLibsTest {

    // Gradle runs unit tests with the app module as the working directory
    private val libs = File("src/main/jniLibs/arm64-v8a")
    private val sums = File("../scripts/native/SHA256SUMS")

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun listed(): Map<String, String> = sums.readLines()
        .filter { it.isNotBlank() }
        .associate { line ->
            val (hash, name) = line.trim().split(Regex("\\s+"), limit = 2)
            name to hash
        }

    @Test
    fun `every bundled library is listed and matches`() {
        val listed = listed()
        val bundled = libs.listFiles { f -> f.name.endsWith(".so") }!!.sortedBy { it.name }
        assertTrue("no libraries found in ${libs.absolutePath}", bundled.isNotEmpty())
        for (f in bundled) {
            assertEquals("SHA-256 of ${f.name}", listed[f.name], sha256(f))
        }
    }

    @Test
    fun `every listed library is bundled`() {
        for (name in listed().keys) {
            assertTrue("$name is in SHA256SUMS but not in jniLibs", File(libs, name).isFile)
        }
    }
}
