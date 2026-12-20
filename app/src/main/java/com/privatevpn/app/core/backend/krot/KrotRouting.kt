package com.privatevpn.app.core.backend.krot

import org.json.JSONObject
import java.net.IDN
import java.util.Locale

/** Split routing is opt-in. Keys issued before the routing extension keep full-tunnel semantics. */
class KrotRouting private constructor(
    private val domains: Set<String>,
    private val blocked: Set<String>,
    private val networks: Map<Int, Set<Int>>
) {
    fun directDomain(host: String): Boolean = !blockedDomain(host) && matches(host, domains)
    fun blockedDomain(host: String): Boolean = blocked.isNotEmpty() && matches(host, blocked)

    private fun matches(host: String, suffixes: Set<String>): Boolean {
        var name = runCatching { asciiDomain(host) }.getOrNull() ?: return false
        while (true) {
            if (name in suffixes) return true
            name = name.substringAfter('.', "")
            if (name.isEmpty()) return false
        }
    }

    fun directAddress(address: Int): Boolean = networks.any { (mask, ranges) -> (address and mask) in ranges }

    companion object {
        private fun asciiDomain(value: String): String {
            val text = value.trim().removeSuffix(".")
            require(text.isNotEmpty() && text.length <= 253 && !text.startsWith('.') && !text.endsWith('.'))
            return IDN.toASCII(text, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        }

        fun parse(root: JSONObject): KrotRouting? {
            if (!root.has("routing")) return null
            val routing = root.getJSONObject("routing")
            fun list(key: String): List<String> {
                if (!routing.has(key)) return emptyList()
                val items = routing.getJSONArray(key)
                require(items.length() <= 32768)
                return List(items.length()) { items.get(it) as String }
            }
            val ru = setOf("ru", "su", "xn--p1ai")
            // Legacy routing objects without this field used regional defaults.
            // When provided, even an empty list is an explicit provider policy.
            val domains = if (!routing.has("direct_domains")) ru else list("direct_domains").map { suffix ->
                asciiDomain(suffix).also { require(it in ru || it.contains('.')) }
            }.toSet()
            val ranges = mutableMapOf<Int, MutableSet<Int>>()
            var size = 0L
            list("direct_ips").forEach { network ->
                val (address, bits) = parseCidr(network)
                size += 1L shl (32 - bits)
                require(size <= 1L shl 28)
                val mask = -1 shl (32 - bits)
                ranges.getOrPut(mask) { mutableSetOf() }.add(address)
            }
            val blocked = list("blocked_domains").map { suffix ->
                asciiDomain(suffix).also { require(it.contains('.')) }
            }.toSet()
            return KrotRouting(domains, blocked, ranges)
        }

        fun parseCidr(network: String): Pair<Int, Int> {
            val address = parseV4(network.substringBefore('/'))
            val prefix = network.substringAfter('/', "")
            require(prefix.isNotEmpty() && prefix.all { it in '0'..'9' })
            val bits = prefix.toInt()
            require(bits in 8..32) { "Invalid direct route prefix" }
            require((address and (-1 shl (32 - bits))) == address) { "Invalid direct route network" }
            return address to bits
        }

        fun parseV4(text: String): Int {
            val octets = text.split('.')
            require(octets.size == 4)
            return octets.fold(0) { address, part ->
                val octet = part.toInt()
                require(octet in 0..255 && octet.toString() == part)
                (address shl 8) or octet
            }.also { require(it ushr 24 in 1..223 && it ushr 24 != 127) }
        }
    }
}
