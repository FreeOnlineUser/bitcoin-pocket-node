package com.pocketnode.share

/**
 * What of the peer_channel_limits store may leave the phone.
 *
 * The store also records channels that really opened (marked _ceiling, with the
 * amount), probe bookkeeping and housekeeping flags. Only the minimums peers
 * announced when they turned an open down are worth sharing, and they say
 * nothing about this phone's own channels.
 */
object PeerLimitsShare {
    private val NODE_ID = Regex("^0[23][0-9a-f]{64}$")

    /** No peer asks for more than this as a minimum; real ones seen are up to 4,000,000 sats. */
    const val MAX_MIN_SATS = 20_000_000L
    const val MAX_IMPORTED = 2_000

    /**
     * What to store from limits another phone sent. Only peers this phone knows
     * nothing about ([known] is every key already stored), sane amounts, and a
     * bounded number of them.
     */
    fun importable(received: Map<String, Any?>, known: Set<String>): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        var peers = 0
        for ((key, value) in received) {
            if (!NODE_ID.matches(key) || key in known) continue
            if (value is Boolean || value !is Number) continue
            val sats = value.toLong()
            if (sats <= 0 || sats > MAX_MIN_SATS) continue
            if (++peers > MAX_IMPORTED) break
            out[key] = sats
            if (received["${key}_floor"] == true) out["${key}_floor"] = true
        }
        return out
    }

    fun shareable(all: Map<String, Any?>): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for ((key, value) in all) {
            if (!NODE_ID.matches(key)) continue
            if (value is Boolean || value !is Number) continue
            val sats = value.toLong()
            if (sats <= 0) continue
            if (all["${key}_ceiling"] == true) continue
            out[key] = sats
            out["${key}_floor"] = all["${key}_floor"] == true
        }
        return out
    }
}
