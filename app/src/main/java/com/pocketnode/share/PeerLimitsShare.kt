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
