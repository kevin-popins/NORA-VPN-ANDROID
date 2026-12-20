package com.privatevpn.app.vpn.krot

import com.privatevpn.app.core.backend.krot.KrotRouting

/**
 * Never promote a real CDN address to direct on the strength of a DNS response.
 * Give explicit domain decisions a TUN-local alias only when they differ from
 * the numeric rule. Two domains sharing an address can then take opposite paths.
 * Aliases live for this TUN only and are never recycled onto another destination.
 */
internal class KrotPacketRouter(
    private val policy: KrotRouting,
    dns: List<String>,
    val counters: KrotCounters = KrotCounters(),
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    enum class Path { KROT, DIRECT, LOCAL_DNS, DROP }
    private data class Target(val ip: Int, val path: Path)
    private data class Question(val host: String, val type: Int, val end: Int)
    private data class Query(val server: Int, val port: Int, val id: Int)
    private data class Pending(val host: String, val sent: Long)
    private val resolvers = dns.map(KrotRouting::parseV4).toSet()
    private val toResolver = resolvers.mapIndexed { i, address -> (DNS_BASE + i) to address }.toMap()
    private data class DnsFlow(val protocol: Int, val upstream: Int, val clientPort: Int, val id: Int)
    private data class DnsRoute(val destination: Int, val seen: Long)
    private val resolverFlows = object : LinkedHashMap<DnsFlow, DnsRoute>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DnsFlow, DnsRoute>?): Boolean = size > 4096
    }
    val virtualDns = toResolver.keys.map { ip ->
        (3 downTo 0).joinToString(".") { ((ip ushr (8 * it)) and 255).toString() }
    }

    init { require(resolvers.size in 1..8) }
    private val aliases = hashMapOf<Target, Int>()
    private val destinations = hashMapOf<Int, Target>()
    private val pending = object : LinkedHashMap<Query, Pending>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Query, Pending>?): Boolean = size > 4096
    }

    private fun numeric(ip: Int): Path = when {
        ip in resolvers -> Path.KROT
        policy.directAddress(ip) -> Path.DIRECT
        else -> Path.KROT
    }

    @Synchronized
    fun route(packet: ByteArray): Path {
        val offset = transport(packet) ?: return Path.DROP
        val dst = word(packet, 16)
        val protocol = byte(packet, 9)
        // The resolver seen by Android is local to this VPN. Private DNS in automatic
        // mode cannot silently convert its ordinary DNS traffic to an upstream DoT
        // stream. No system setting is changed, and strict private DNS remains strict.
        val resolver = toResolver[dst]
        if (resolver != null && (protocol !in setOf(6, 17) || u16(packet, offset + 2) != 53)) return Path.DROP
        if (protocol == 17 && (resolver != null || dst in resolvers) && u16(packet, offset + 2) == 53) {
            val start = offset + 8
            val question = question(packet, start)
            if (question != null && byte(packet, start + 2) and 128 == 0) {
                if (policy.blockedDomain(question.host)) {
                    counters.blockedDns.incrementAndGet()
                    return Path.LOCAL_DNS
                }
                if (question.type == 1) {
                    val query = Query(dst, u16(packet, offset), u16(packet, start))
                    pending[query] = Pending(question.host, now())
                }
                if (policy.directDomain(question.host)) {
                    counters.directDns.incrementAndGet()
                    return Path.LOCAL_DNS
                }
            }
            if (packet.size < start + 2) return Path.DROP
            rememberResolver(packet, offset, resolver ?: dst, u16(packet, start))
            return Path.KROT
        }
        if (protocol == 6 && (resolver != null || dst in resolvers) && u16(packet, offset + 2) == 53) {
            rememberResolver(packet, offset, resolver ?: dst, 0)
            return Path.KROT
        }
        if (protocol != 6 && protocol != 17) return if (isAlias(dst)) Path.DROP else Path.KROT
        if (isAlias(dst)) {
            val target = destinations[dst] ?: return Path.DROP
            putWord(packet, 16, target.ip)
            return target.path
        }
        if (u16(packet, offset + 2) == 53) {
            counters.countDnsPacket(packet, offset)
            return Path.KROT
        }
        return numeric(dst)
    }

    private fun rememberResolver(packet: ByteArray, offset: Int, upstream: Int, id: Int) {
        counters.countDnsPacket(packet, offset)
        val key = DnsFlow(byte(packet, 9), upstream, u16(packet, offset), id)
        resolverFlows[key] = DnsRoute(word(packet, 16), now())
        putWord(packet, 16, upstream)
    }

    @Synchronized
    fun restore(packet: ByteArray, path: Path): Boolean {
        val offset = transport(packet) ?: return false
        var src = word(packet, 12)
        val protocol = byte(packet, 9)
        if (path == Path.KROT && src in resolvers && (protocol == 6 || protocol == 17) && u16(packet, offset) == 53) {
            val udp = protocol == 17
            if (udp && offset + 10 > packet.size) return false
            val key = DnsFlow(protocol, src, u16(packet, offset + 2), if (udp) u16(packet, offset + 8) else 0)
            val route = if (udp) resolverFlows.remove(key) else resolverFlows[key]
            if (route == null || now() - route.seen !in 0..120_000L) return false
            if (udp && offset + 12 <= packet.size && byte(packet, offset + 11) and 15 != 0) {
                counters.dnsFailures.incrementAndGet()
            }
            src = route.destination
            putWord(packet, 12, src)
        }
        if (isAlias(src)) return false
        if (byte(packet, 9) == 17 && (src in resolvers || src in toResolver) && u16(packet, offset) == 53 && (path == Path.KROT || path == Path.LOCAL_DNS)) {
            val start = offset + 8
            val question = question(packet, start) ?: return true
            val query = Query(src, u16(packet, offset + 2), u16(packet, start))
            val known = pending[query] ?: return true
            if (known.host != question.host || question.type != 1 || now() - known.sent !in 0..15_000L) return true
            if (u16(packet, start + 2) and 0xfa0f != 0x8000) return true
            pending.remove(query)
            val domainPath = if (policy.directDomain(question.host)) Path.DIRECT else Path.KROT
            if ((domainPath == Path.DIRECT) != (path == Path.LOCAL_DNS)) return false
            var at = question.end
            var changed = false
            repeat(u16(packet, start + 6)) {
                at = skipName(packet, at) ?: return false
                if (at + 10 > packet.size) return false
                val type = u16(packet, at)
                val size = u16(packet, at + 8)
                if (at + 10 + size > packet.size) return false
                if (type == 1 && size == 4 && u16(packet, at + 2) == 1) {
                    val real = word(packet, at + 10)
                    if (isAlias(real)) return false
                    if (numeric(real) != domainPath) {
                        if (domainPath == Path.DIRECT && !publicV4(real)) return false
                        val key = Target(real, domainPath)
                        val alias = aliases[key] ?: run {
                            if (aliases.size >= 65534) return false
                            val address = ALIAS_BASE + 1 + aliases.size
                            aliases[key] = address
                            destinations[address] = key
                            address
                        }
                        putWord(packet, at + 10, alias)
                        changed = true
                    }
                }
                at += 10 + size
            }
            if (changed) packet[start + 3] = (byte(packet, start + 3) and 0xdf).toByte() // clear DNS AD
            return true
        }
        aliases[Target(src, path)]?.let { putWord(packet, 12, it) }
        return true
    }

    /** Answer only explicitly direct names via the physical system resolver.
     * The app UID is excluded from the final VPN. Omit IPv6 and HTTPS hints for
     * this IPv4-only transport. Lookup failure never falls back to the relay.
     */
    fun resolveDirect(packet: ByteArray, lookup: (String) -> List<Int>): ByteArray? {
        val offset = transport(packet) ?: return null
        val start = offset + 8
        val question = question(packet, start) ?: return null
        // A blocked suffix takes priority even for .ru. Return NXDOMAIN without a physical lookup.
        val blocked = policy.blockedDomain(question.host)
        if (!blocked && !policy.directDomain(question.host)) return null
        val answers = if (!blocked && question.type == 1) {
            runCatching { lookup(question.host).distinct().filter(::publicV4).take(8) }.getOrNull()
        } else emptyList()
        if (answers == null) counters.dnsFailures.incrementAndGet()
        val out = packet.copyOf(question.end + (answers?.size ?: 0) * 16)
        putWord(out, 12, word(packet, 16))
        putWord(out, 16, word(packet, 12))
        putWord(out, offset, (53 shl 16) or u16(packet, offset))
        putWord(out, offset + 4, (out.size - offset) shl 16)
        out[2] = (out.size ushr 8).toByte()
        out[3] = out.size.toByte()
        out[start + 2] = 0x81.toByte()
        out[start + 3] = (if (blocked) 0x83 else if (answers == null) 0x82 else 0x80).toByte()
        putWord(out, start + 4, (1 shl 16) or (answers?.size ?: 0))
        putWord(out, start + 8, 0)
        answers?.forEachIndexed { index, ip ->
            val at = question.end + 16 * index
            putWord(out, at, (0xc00c shl 16) or 1)
            putWord(out, at + 4, 1 shl 16)
            putWord(out, at + 8, (30 shl 16) or 4)
            putWord(out, at + 12, ip)
        }
        return out
    }

    private fun transport(p: ByteArray): Int? {
        if (p.size < 20 || byte(p, 0) ushr 4 != 4 || u16(p, 2) != p.size) return null
        val header = (byte(p, 0) and 15) * 4
        if (header < 20 || header > p.size || u16(p, 6) and 0xbfff != 0) return null
        return when (byte(p, 9)) {
            6 -> header.takeIf { it + 20 <= p.size }
            17 -> header.takeIf { it + 8 <= p.size && u16(p, it + 4) == p.size - it }
            else -> header
        }
    }

    private fun question(p: ByteArray, start: Int): Question? {
        if (p.size < start + 17 || u16(p, start + 4) != 1) return null
        var at = start + 12
        val host = StringBuilder()
        while (at < p.size && byte(p, at) != 0) {
            val length = byte(p, at++)
            if (length !in 1..63 || at + length > p.size || host.length + length > 253) return null
            if (host.isNotEmpty()) host.append('.')
            repeat(length) {
                val c = byte(p, at++).toChar()
                if (!(c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-')) return null
                host.append(c.lowercaseChar())
            }
        }
        if (host.isEmpty() || at + 5 > p.size || u16(p, at + 3) != 1) return null
        return Question(host.toString(), u16(p, at + 1), at + 5)
    }

    private fun skipName(p: ByteArray, start: Int): Int? {
        var offset = start
        while (offset < p.size) {
            val n = byte(p, offset++)
            if (n == 0) return offset
            if (n and 192 == 192) return (offset + 1).takeIf { it <= p.size }
            if (n > 63) return null
            offset += n
        }
        return null
    }

    private fun publicV4(ip: Int): Boolean {
        val a = ip ushr 24
        val b = ip ushr 16 and 255
        return a in 1..223 && a != 10 && a != 127 && !(a == 172 && b in 16..31) &&
            !(a == 169 && b == 254) && !(a == 192 && b == 168) && !(a == 100 && b in 64..127)
    }

    private fun isAlias(ip: Int) = ip ushr 16 == ALIAS_BASE ushr 16
    private fun byte(p: ByteArray, i: Int) = p[i].toInt() and 255
    private fun u16(p: ByteArray, i: Int) = (byte(p, i) shl 8) or byte(p, i + 1)
    private fun word(p: ByteArray, i: Int) = (u16(p, i) shl 16) or u16(p, i + 2)
    private fun putWord(p: ByteArray, i: Int, value: Int) {
        repeat(4) { p[i + it] = (value ushr (24 - 8 * it)).toByte() }
    }

    private companion object {
        const val DNS_BASE = -971833332 // 198.19.0.12/32 and following IPs
        const val ALIAS_BASE = -971898880 // 198.18.0.0/16
    }
}
