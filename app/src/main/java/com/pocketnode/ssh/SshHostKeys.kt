package com.pocketnode.ssh

import android.content.Context
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.File

/**
 * Trust on first use for the home node's SSH key.
 *
 * The first connection to a host saves its key in ssh_known_hosts; after that a
 * different key is refused. Without this, anyone on the local network could
 * answer as the home node and collect the passwords the app sends to it,
 * including the admin password NodeSetupManager uses with sudo.
 *
 * A node that really was reinstalled needs its old key dropped with [forget]
 * (no button for that yet).
 */
object SshHostKeys {

    class HostKeyChangedException(host: String) : Exception(
        "The SSH key of $host has changed since this phone first connected, so Pocket Node " +
            "refused to connect. If you didn't reinstall that node, someone on your network may be posing as it."
    )

    private fun knownHosts(context: Context) = File(context.filesDir, "ssh_known_hosts")

    /** A session that checks the host key against what this phone saw first. */
    fun session(context: Context, jsch: JSch, user: String, host: String, port: Int): Session {
        val file = knownHosts(context)
        if (!file.exists()) file.createNewFile()
        jsch.setKnownHosts(file.absolutePath)
        jsch.hostKeyRepository = Tofu(jsch.hostKeyRepository)
        return jsch.getSession(user, host, port).apply {
            setConfig("StrictHostKeyChecking", "yes")
        }
    }

    /** Session.connect, turning JSch's changed-key error into a clear one. */
    fun connect(session: Session, timeoutMs: Int) {
        try {
            session.connect(timeoutMs)
        } catch (e: com.jcraft.jsch.JSchException) {
            if (e.message?.contains("HostKey has been changed", ignoreCase = true) == true) {
                throw HostKeyChangedException(session.host)
            }
            throw e
        }
    }

    /** Drop every saved key for this host, so the next connection trusts it afresh. */
    fun forget(context: Context, host: String, port: Int = 22) {
        val jsch = JSch()
        val file = knownHosts(context)
        if (!file.exists()) return
        jsch.setKnownHosts(file.absolutePath)
        val name = if (port == 22) host else "[$host]:$port"
        jsch.hostKeyRepository.remove(name, null)
    }

    /** Adds unknown hosts (first use), refuses changed ones. */
    internal class Tofu(private val inner: HostKeyRepository) : HostKeyRepository by inner {
        override fun check(host: String?, key: ByteArray?): Int {
            val result = inner.check(host, key)
            if (result == HostKeyRepository.NOT_INCLUDED && host != null && key != null) {
                // JSch only compares keys of the same type, so a known host offering
                // another type looks new. Any saved key for the host makes it a change.
                if (inner.getHostKey(host, null).isNotEmpty()) return HostKeyRepository.CHANGED
                inner.add(HostKey(host, key), null as UserInfo?)
                return HostKeyRepository.OK
            }
            return result
        }
    }
}
