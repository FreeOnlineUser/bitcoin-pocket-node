package com.pocketnode.tor

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Where Tor keeps its state (its choice of guard relays) and its cached copy
 * of the network directory.
 *
 * Saved state can go bad. On a phone that had run since March, Tor started
 * from its cache in two seconds and then failed at once to build any circuit
 * to an onion service, every time, while a fresh state folder on the same
 * phone connected in under a minute. Nothing in the state is worth keeping
 * through that: it holds no keys of ours, only which relays to use first. So
 * the folders are numbered, and [reset] moves on to a new pair.
 */
object TorState {
    private const val TAG = "TorState"
    private const val PREFS = "tor_state"
    private const val KEY_GENERATION = "generation"
    private const val KEY_LAST_RESET = "last_reset"

    /** A reset is a cold start for Tor, so it isn't repeated while the phone is simply offline. */
    const val MIN_RESET_INTERVAL_MS = 6 * 60 * 60 * 1000L

    internal fun stateName(generation: Int) = if (generation == 0) "tor_state" else "tor_state_g$generation"
    internal fun cacheName(generation: Int) = if (generation == 0) "tor_cache" else "tor_cache_g$generation"

    internal fun mayReset(lastReset: Long, now: Long) = now - lastReset >= MIN_RESET_INTERVAL_MS

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The state and cache folders in use, created if missing. */
    fun dirs(context: Context): Pair<String, String> {
        val generation = prefs(context).getInt(KEY_GENERATION, 0)
        val state = File(context.filesDir, stateName(generation)).apply { mkdirs() }
        val cache = File(context.cacheDir, cacheName(generation)).apply { mkdirs() }
        return state.absolutePath to cache.absolutePath
    }

    /**
     * Start over with empty folders. Returns false, and changes nothing, if
     * that was already done within [MIN_RESET_INTERVAL_MS].
     */
    @Synchronized
    fun reset(context: Context): Boolean {
        val p = prefs(context)
        val now = System.currentTimeMillis()
        if (!mayReset(p.getLong(KEY_LAST_RESET, 0L), now)) return false
        val old = p.getInt(KEY_GENERATION, 0)
        p.edit().putInt(KEY_GENERATION, old + 1).putLong(KEY_LAST_RESET, now).apply()
        // The old folders hold nothing of the user's: guard choices and a directory cache
        File(context.filesDir, stateName(old)).deleteRecursively()
        File(context.cacheDir, cacheName(old)).deleteRecursively()
        Log.w(TAG, "Tor state reset: generation ${old + 1}")
        return true
    }
}
