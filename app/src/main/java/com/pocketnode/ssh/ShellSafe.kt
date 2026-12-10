package com.pocketnode.ssh

import java.io.ByteArrayOutputStream

/**
 * Guards for text that comes back from the home node and then goes into a
 * command the app runs there as root.
 *
 * A directory or container name is found by asking the node. Anyone who can
 * create a directory on it could give one a name that is also shell syntax,
 * so these are checked against a plain character set before any use.
 */
object ShellSafe {
    private val PATH = Regex("^/[A-Za-z0-9._@+/-]{1,512}$")
    private val NAME = Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$")

    /** An absolute path made only of ordinary characters, or "" when it isn't. */
    fun path(value: String?): String {
        val v = value?.trim() ?: return ""
        if (!PATH.matches(v)) return ""
        if (v.split("/").any { it == ".." || it == "." }) return ""
        return v
    }

    /** A Docker container name, or null when it holds anything unexpected. */
    fun name(value: String?): String? {
        val v = value?.trim() ?: return null
        return if (NAME.matches(v)) v else null
    }

    /** Where the snapshot account's files are published. Root-owned, so that account can only read. */
    const val PUBLISH_DIR = "/home/pocketnode/snapshots"

    /** Make [PUBLISH_DIR] root-owned and drop whatever sits at [archive], link or file. */
    fun preparePublishDir(archive: String): String =
        "mkdir -p '$PUBLISH_DIR' && chown root:root '$PUBLISH_DIR' && chmod 755 '$PUBLISH_DIR' && unlink '$archive' 2>/dev/null; true"

    /**
     * Finds the bitcoin data directory without looking in places an
     * unprivileged user can write to.
     */
    const val FIND_DATADIR =
        "find / \\( -path /proc -o -path /sys -o -path /dev -o -path /run -o -path /tmp -o -path /var/tmp " +
            "-o -path /home/pocketnode \\) -prune -o -name 'chainstate' -path '*/bitcoin/*' -type d -print " +
            "2>/dev/null | head -1 | xargs -r dirname 2>/dev/null"

    /** Collects command output up to a limit, so a node that floods it can't exhaust memory. */
    class CappedOutput(private val max: Int = 4 * 1024 * 1024) : ByteArrayOutputStream() {
        @Synchronized
        override fun write(b: Int) {
            if (count < max) super.write(b)
        }

        @Synchronized
        override fun write(b: ByteArray, off: Int, len: Int) {
            val room = max - count
            if (room > 0) super.write(b, off, minOf(len, room))
        }
    }
}
