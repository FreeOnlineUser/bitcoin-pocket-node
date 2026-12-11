package com.pocketnode.service

/**
 * What an unexpected bitcoind exit means, and whether BitcoindService starts it again.
 * Kept apart from the service so it can be unit tested on the JVM.
 *
 * Android 12+ kills child processes of apps (the "phantom process killer") with
 * SIGKILL, and so does the low-memory killer. bitcoind itself only exits with 0 or 1,
 * so a death by SIGKILL that the app did not ask for came from the system.
 */
object BitcoindExit {
    const val SIGKILL = 9

    /** Automatic restarts allowed in a row; after that the user restarts the node. */
    const val MAX_RESTARTS = 3

    /** A bitcoind that stayed up this long starts the count of restarts again. */
    const val STABLE_UPTIME_MS = 60 * 60_000L

    /** Wait before the first restart; each next one waits four times longer. */
    const val FIRST_DELAY_MS = 30_000L

    /** java.lang.Process on Android reports a death by signal as 128 + the signal number. */
    fun signalOf(exitCode: Int): Int? = if (exitCode in 129..192) exitCode - 128 else null

    fun describe(exitCode: Int): String = when (val signal = signalOf(exitCode)) {
        null -> "exit code $exitCode"
        SIGKILL -> "killed (SIGKILL)"
        else -> "killed by signal $signal"
    }

    fun killedBySystem(exitCode: Int): Boolean = signalOf(exitCode) == SIGKILL

    /** Restarts already made in the current run of kills, given how long the last bitcoind ran. */
    fun restartsSoFar(previous: Int, uptimeMs: Long): Int =
        if (uptimeMs >= STABLE_UPTIME_MS) 0 else previous

    /** Wait before the next restart (30 s, 2 min, 8 min), or null once the limit is reached. */
    fun restartDelayMs(restartsSoFar: Int): Long? =
        if (restartsSoFar in 0 until MAX_RESTARTS) FIRST_DELAY_MS shl (2 * restartsSoFar) else null
}
