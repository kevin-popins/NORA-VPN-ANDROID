package com.privatevpn.app.core.backend.xray

import com.privatevpn.app.core.dns.DefaultDnsProvider
import org.json.JSONArray
import org.json.JSONObject

/**
 * Android accepts numeric addresses only. Xray accepts both plain resolvers
 * and structured rules (including local-only domains and encrypted DNS).
 * The two lists have different jobs and must never be flattened into one.
 */
internal object XrayDnsPolicy {
    // Inside the IPv4 TUN (10.16.0.2/24). tun2proxy handles DNS_VIRTUAL
    // queries and passes the original name through its authenticated SOCKS.
    private const val VIRTUAL_DNS = "10.16.0.1"

    fun tunServers(requested: List<String>): List<String> {
        val values = requested.map(String::trim).filter(String::isNotBlank)
        if (values.isEmpty()) return DefaultDnsProvider.defaultServers
        return values.filter(::isNumericResolver).distinct().ifEmpty { listOf(VIRTUAL_DNS) }
    }

    private fun isNumericResolver(value: String): Boolean {
        val octets = value.split('.')
        if (octets.size != 4) return false
        for ((index, octet) in octets.withIndex()) {
            val n = octet.toIntOrNull() ?: return false
            if (n !in 0..255 || octet != n.toString()) return false
            if (index == 0 && (n == 0 || n == 127 || n >= 224)) return false
        }
        return true
    }

    // The panel supplies direct hostnames as bare routing strings paired
    // with domain:<suffix> DNS selectors. A bare matcher also matches inside
    // unrelated hostnames. Respect the exact scope of the paired selector.
    fun directSuffixes(dns: JSONObject?): Set<String> {
        val servers = dns?.optJSONArray("servers") ?: return emptySet()
        return buildSet {
            for (i in 0 until servers.length()) {
                val domains = servers.optJSONObject(i)?.optJSONArray("domains") ?: continue
                for (j in 0 until domains.length()) {
                    val selector = domains.optString(j)
                    if (selector.startsWith("domain:")) add(selector.removePrefix("domain:"))
                }
            }
        }
    }

    fun alignDirectRule(rule: JSONObject, suffixes: Set<String>) {
        if (suffixes.isEmpty() || rule.optString("outboundTag") != "direct") return
        val domains = rule.optJSONArray("domain") ?: return
        for (i in 0 until domains.length()) {
            val value = domains.optString(i)
            if ('.' in value && ':' !in value && value.lowercase() in suffixes) {
                domains.put(i, "domain:" + value.lowercase())
            }
        }
    }

    fun runtime(source: JSONObject?, requested: List<String>): JSONObject {
        // prepare() parses a fresh JSON tree for every connection.
        val dns = source ?: JSONObject()
        val servers = dns.optJSONArray("servers") ?: JSONArray()
        val original = (0 until servers.length()).mapNotNull { i ->
            when (val item = servers.opt(i)) {
                is JSONObject -> item.opt("address") as? String
                is String -> item
                else -> null
            }?.trim()?.takeIf(String::isNotEmpty)
        }
        val selected = requested.map(String::trim).filter(String::isNotEmpty).distinct()
        // The profile stores a flat address list for the DNS picker. Its
        // richer JSON remains authoritative when that list is still selected.
        if (original.isNotEmpty() && (selected.isEmpty() || selected == original.distinct())) return dns

        // A custom/default selection changes general resolvers only. In
        // particular a scoped localhost must never become global fallback.
        val result = JSONArray()
        for (i in 0 until servers.length()) {
            val server = servers.optJSONObject(i) ?: continue
            if ((server.optJSONArray("domains")?.length() ?: 0) > 0 || server.optBoolean("skipFallback")) {
                result.put(server)
            }
        }
        selected.ifEmpty { DefaultDnsProvider.defaultServers }.forEach { result.put(it) }
        return dns.put("servers", result)
    }
}
