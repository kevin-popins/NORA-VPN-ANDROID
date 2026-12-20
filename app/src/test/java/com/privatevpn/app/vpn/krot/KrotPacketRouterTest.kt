package com.privatevpn.app.vpn.krot

import com.privatevpn.app.core.backend.krot.KrotRouting
import com.privatevpn.app.core.backend.krot.KrotTunnelSpec
import com.privatevpn.app.vpn.krot.KrotPacketRouter.Path.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class KrotPacketRouterTest {
    private val policy = KrotRouting.parse(JSONObject(
        """{"routing":{"direct_domains":["trusted.example","ru","su","xn--p1ai"],"direct_ips":["203.0.113.0/24"],"blocked_domains":["blocked.ru","example.net"]}}"""
    ))!!
    private val router = KrotPacketRouter(policy, listOf("1.1.1.1"))
    private val dns = ip(router.virtualDns.single())
    private val client = ip("10.66.0.2")
    private val other = ip("198.51.100.10")
    private val local = ip("203.0.113.16")

    @Test fun subnetGrowthKeepsHost255AndRejectsOffSubnetAddresses() {
        val expanded = KrotTunnelSpec("10.66.0.255", "10.66.0.1", "10.66.0.0/16", emptyList())
        expanded.checkSubnet()
        assertEquals(ip("10.66.255.255"), expanded.broadcast())
        val old = expanded.copy(cidr = "10.66.0.0/24")
        assertThrows(IllegalArgumentException::class.java) { old.checkSubnet() }
        assertThrows(IllegalArgumentException::class.java) { expanded.copy(clientIp = "10.67.0.1").checkSubnet() }
        assertThrows(IllegalArgumentException::class.java) { expanded.copy(serverIp = "10.65.0.1").checkSubnet() }
        assertThrows(IllegalArgumentException::class.java) { expanded.copy(cidr = "10.66.0.0/15").checkSubnet() }
        assertThrows(IllegalArgumentException::class.java) { expanded.copy(cidr = "10.66.0.0/25").checkSubnet() }
    }

    @Test fun exactSuffixAndAddressPolicy() {
        assertTrue(policy.directDomain("trusted.example"))
        assertTrue(policy.directDomain("News.TRUSTED.Example."))
        assertTrue(policy.directDomain("ya.ru"))
        assertTrue(policy.directDomain("москва.рф"))
        assertFalse(policy.directDomain("nottrusted.example"))
        assertFalse(policy.directDomain("ya.ru.evil.invalid"))
        assertFalse(policy.directDomain(".ru"))
        assertNull(KrotRouting.parse(JSONObject("{}")))
        assertThrows(IllegalArgumentException::class.java) {
            KrotRouting.parse(JSONObject("""{"routing":{"direct_ips":["0.0.0.0/0"]}}"""))
        }
        val mandated = KrotRouting.parse(JSONObject("""{"routing":{}}"""))!!
        for (domain in listOf("ya.ru", "one.su", "домен.рф")) assertTrue(mandated.directDomain(domain))
        for (network in listOf("127.0.0.0/8", "192.0.0.0/7", "224.0.0.0/8", "10.0.0.1/8", "1.1.1.1", "10.0.0.0/+8")) {
            assertThrows(IllegalArgumentException::class.java) { KrotRouting.parseCidr(network) }
        }
        val blocks = org.json.JSONArray((1..17).map { "$it.0.0.0/8" })
        assertThrows(IllegalArgumentException::class.java) {
            KrotRouting.parse(JSONObject().put("routing", JSONObject().put("direct_ips", blocks)))
        }
        assertEquals(KROT, router.route(udp(client, ip("77.88.8.8"), 23000, 443)))
    }

    @Test fun providerCanSelectFullTunnelOrOnlySpecificDomains() {
        val full = KrotRouting.parse(JSONObject("""{"routing":{"direct_domains":[],"direct_ips":[]}}"""))!!
        val custom = KrotRouting.parse(JSONObject("""{"routing":{"direct_domains":["shop.example"]}}"""))!!
        for (domain in listOf("ozon.ru", "wildberries.ru", "one.su", "домен.рф")) {
            assertFalse(full.directDomain(domain))
            assertFalse(custom.directDomain(domain))
        }
        assertFalse(full.directDomain("shop.example"))
        assertTrue(custom.directDomain("img.shop.example"))
        assertFalse(custom.directDomain("notshop.example"))
    }

    @Test fun blockedNamesDoNotReachEitherResolver() {
        for (domain in listOf("blocked.ru", "sub.blocked.ru", "example.net")) {
            assertFalse(policy.directDomain(domain))
            val labels = domain.split('.').flatMap { listOf(it.length.toByte()) + it.toByteArray().toList() }.toByteArray()
            val request = byteArrayOf(0, 3, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0) + labels + byteArrayOf(0, 0, 1, 0, 1)
            val packet = udp(client, dns, 43000, 53, request)
            assertEquals(LOCAL_DNS, router.route(packet))
            val reply = router.resolveDirect(packet) { error("blocked name left device") }!!
            assertTrue(router.restore(reply, LOCAL_DNS))
            assertEquals(3, reply[31].toInt() and 15)
            assertEquals(0, ByteBuffer.wrap(reply).getShort(34).toInt())
        }
        assertEquals(3L, router.counters.blockedDns.get())
        assertEquals(0L, router.counters.vpnDns.get())
        assertEquals(0L, router.counters.directDns.get())
        assertEquals(0L, router.counters.dnsFailures.get())
        assertTrue(policy.directDomain("notblocked.ru"))
        assertFalse(policy.blockedDomain("blocked.ru.example.org"))
    }

    @Test fun resolverCountersNeverExposeDomainOrAddressValues() {
        answer("a.ru", other)
        answer("example.org", other)
        val fields = router.counters.snapshot(false)!!.toMap()
        assertEquals(1L, fields["dns_direct"])
        assertEquals(1L, fields["dns_vpn"])
        assertEquals(0L, fields["dns_block"])
        assertFalse(fields.toString().contains("example.org"))
        assertFalse(fields.toString().contains("a.ru"))
    }

    @Test fun marketplaceDomainsUseDirectWhileUnrelatedNamesOnTheSameAddressRemainTunneled() {
        for (domain in listOf("ozon.ru", "www.ozon.ru", "ir.ozone.ru", "wildberries.ru", "wb.ru", "basket-01.wbbasket.ru")) {
            val alias = answer(domain, other)
            assertNotEquals(other, alias)
            assertEquals(DIRECT, router.route(udp(client, alias, 51000, 443)))
            val outside = answer("$domain.example.org", other)
            assertEquals(KROT, router.route(udp(client, outside, 51000, 443)))
        }
    }

    @Test fun sharedAddressCannotLeakToDirect() {
        val alias = answer("a.ru", other)
        assertNotEquals(other, alias)
        val packet = udp(client, alias, 54321, 443)
        assertEquals(DIRECT, router.route(packet))
        assertEquals(other, ByteBuffer.wrap(packet).getInt(16))
        val response = udp(other, client, 443, 54321)
        assertTrue(router.restore(response, DIRECT))
        assertEquals(alias, ByteBuffer.wrap(response).getInt(12))
        val international = answer("example.org", other)
        assertEquals(other, international)
        assertEquals(KROT, router.route(udp(client, international, 54321, 443)))
        val internationalReply = udp(other, client, 443, 54321)
        assertTrue(router.restore(internationalReply, KROT))
        assertEquals(other, ByteBuffer.wrap(internationalReply).getInt(12))
    }

    @Test fun explicitForeignNameOverridesDirectNetwork() {
        assertEquals(DIRECT, router.route(udp(client, local, 12345, 80)))
        val alias = answer("example.org", local)
        assertNotEquals(local, alias)
        val packet = udp(client, alias, 12345, 80)
        assertEquals(KROT, router.route(packet))
        assertEquals(local, ByteBuffer.wrap(packet).getInt(16))
        val reply = udp(local, client, 80, 12345)
        assertTrue(router.restore(reply, KROT))
        assertEquals(alias, ByteBuffer.wrap(reply).getInt(12))
    }

    @Test fun malformedTrafficAndUnsolicitedDns() {
        assertEquals(DROP, router.route(byteArrayOf()))
        assertEquals(DROP, router.route(udp(client, dns, 54321, 853)))
        assertEquals(DROP, router.route(udp(client, ip("198.18.1.1"), 10000, 443)))
        assertEquals(DROP, router.route(udp(client, local, 10000, 443).apply { this[6] = 32 }))
        assertFalse(router.restore(udp(ip("1.1.1.1"), client, 53, 43000, byteArrayOf(0, 23)), KROT))
        assertEquals(KROT, router.route(udp(client, local, 1111, 53)))
    }

    @Test fun explicitAndVirtualDnsResponsesKeepOriginalDestination() {
        val upstream = ip("1.1.1.1")
        for (protocol in listOf(6, 17)) {
            for ((port, target) in listOf(43000 to dns, 43001 to upstream)) {
                val query = udp(client, target, port, 53, ByteArray(12)).apply { this[9] = protocol.toByte() }
                assertEquals(KROT, router.route(query))
                assertEquals(upstream, ByteBuffer.wrap(query).getInt(16))
            }
            for ((port, target) in listOf(43001 to upstream, 43000 to dns)) {
                val reply = udp(upstream, client, 53, port, ByteArray(12)).apply { this[9] = protocol.toByte() }
                assertTrue(router.restore(reply, KROT))
                assertEquals(target, ByteBuffer.wrap(reply).getInt(12))
            }
        }
    }

    private fun answer(domain: String, real: Int): Int {
        val question = domain.split('.').flatMap { label -> listOf(label.length.toByte()) + label.toByteArray().toList() }
            .toByteArray() + byteArrayOf(0, 0, 1, 0, 1)
        val query = byteArrayOf(0, 23, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0) + question
        run {
            val packet = udp(client, dns, 43000, 53, query)
            if (domain.endsWith(".ru")) {
                assertEquals(LOCAL_DNS, router.route(packet))
                val reply = router.resolveDirect(packet) { listOf(real) }!!
                assertTrue(router.restore(reply, LOCAL_DNS))
                return ByteBuffer.wrap(reply).getInt(reply.size - 4)
            }
            assertEquals(KROT, router.route(packet))
            assertEquals(ip("1.1.1.1"), ByteBuffer.wrap(packet).getInt(16))
            assertNull(router.resolveDirect(packet) { error("foreign DNS must not leave the VPN") })
        }
        val result = query.apply { this[2] = 0x81.toByte(); this[3] = 0x80.toByte(); this[7] = 1 } +
            byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 10, 0, 4) + ByteBuffer.allocate(4).putInt(real).array()
        val response = udp(ip("1.1.1.1"), client, 53, 43000, result)
        assertTrue(router.restore(response, KROT))
        assertEquals(dns, ByteBuffer.wrap(response).getInt(12))
        return ByteBuffer.wrap(response).getInt(response.size - 4)
    }

    private fun ip(text: String) = KrotRouting.parseV4(text)
    private fun udp(src: Int, dst: Int, sport: Int, dport: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val buf = ByteBuffer.allocate(28 + payload.size)
        buf.put(0x45).put(0).putShort(buf.capacity().toShort()).putInt(0)
            .put(64).put(17).putShort(0).putInt(src).putInt(dst)
            .putShort(sport.toShort()).putShort(dport.toShort()).putShort((payload.size + 8).toShort()).putShort(0)
            .put(payload)
        return buf.array()
    }
}
