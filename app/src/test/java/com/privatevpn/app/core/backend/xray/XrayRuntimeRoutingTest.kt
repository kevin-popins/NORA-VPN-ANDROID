package com.privatevpn.app.core.backend.xray

import com.privatevpn.app.core.backend.config.NormalizedConfig
import com.privatevpn.app.core.backend.runtime.DataPlaneProxy
import com.privatevpn.app.core.backend.runtime.RuntimePreparationInput
import com.privatevpn.app.profiles.importer.ProfileImportParser
import com.privatevpn.app.profiles.model.VpnProfile
import com.privatevpn.app.profiles.subscriptions.HappRoutingCompat
import com.privatevpn.app.profiles.subscriptions.SubscriptionParser
import com.privatevpn.app.settings.SocksSettings
import com.privatevpn.app.vpn.tunnel.TunnelConnectRequest
import com.privatevpn.app.vpn.tunnel.VpnTunnelLifecycle
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class XrayRuntimeRoutingTest {
    private val internal = "privatevpn-dataplane-socks"
    private val local = "privatevpn-local-socks"
    private val dns = listOf("localhost", "https://1.1.1.1/dns-query", "https://dns.example/dns-query")

    // Mirrors a panel entry, with a synthetic endpoint and no account data.
    private fun config() = JSONObject("""
        {
          "remarks":"Example +",
          "inbounds":[
            {"tag":"socks","listen":"0.0.0.0","port":10808,"protocol":"socks",
             "settings":{"auth":"noauth","udp":true},
             "sniffing":{"enabled":true,"destOverride":["http","tls","quic"]}},
            {"tag":"http","port":10809,"protocol":"http"}
          ],
          "outbounds":[
            {"tag":"proxy","protocol":"vless","settings":{"vnext":[{"address":"192.0.2.1",
              "port":443,"users":[{"id":"11111111-1111-4111-8111-111111111111","encryption":"none"}]}]}},
            {"tag":"direct","protocol":"freedom"},{"tag":"block","protocol":"blackhole"},
            {"tag":"dns-out","protocol":"dns"}
          ],
          "dns":{"servers":[
            {"address":"localhost","domains":["domain:ru","domain:su","domain:xn--p1ai","domain:wbbasket.ru"],
             "skipFallback":true},
            "https://1.1.1.1/dns-query","https://dns.example/dns-query"],
            "disableFallbackIfMatch":true,"queryStrategy":"UseIPv4","disableCache":true,
            "hosts":{"example.net":"192.0.2.100"}},
          "routing":{"domainStrategy":"IPIfNonMatch","rules":[
            {"type":"field","protocol":["bittorrent"],"outboundTag":"block"},
            {"type":"field","domain":["domain:blocked.ru"],"outboundTag":"block"},
            {"type":"field","domain":["domain:ru","domain:su","domain:xn--p1ai","wbbasket.ru"],"outboundTag":"direct"},
            {"type":"field","ip":["192.0.2.0/24"],"outboundTag":"direct"},
            {"type":"field","network":"udp","port":"443","outboundTag":"block"},
            {"type":"field","inboundTag":["socks","http"],"outboundTag":"proxy"}
          ]}
        }
    """.trimIndent())

    private fun prepared(source: JSONObject, selected: List<String> = dns, split: Boolean = false): JSONObject {
        val input = RuntimePreparationInput(
            NormalizedConfig("test", "example", "XRAY_JSON", source.toString(), emptyList()),
            selected, split, SocksSettings(true, 18080, "local", "test"),
            DataPlaneProxy("127.0.0.8", 25000, "internal", "test")
        )
        return JSONObject(XrayRuntimeConfigPreparer().prepare(input).runtimeConfig)
    }

    private fun JSONArray.strings() = (0 until length()).map { getString(it) }

    @Test fun panelRulesPrecedeProxyInBothModesAndOnlyAuthenticatedListenersSurvive() {
        for (split in listOf(false, true)) {
            val root = prepared(config(), split = split)
            val rules = root.getJSONObject("routing").getJSONArray("rules")
            assertEquals("IPIfNonMatch", root.getJSONObject("routing").getString("domainStrategy"))
            assertEquals(listOf("block", "block", "direct", "direct", "block", "proxy"),
                (0 until rules.length()).map { rules.getJSONObject(it).getString("outboundTag") })
            assertEquals("bittorrent", rules.getJSONObject(0).getJSONArray("protocol").getString(0))
            assertEquals("443", rules.getJSONObject(4).getString("port"))
            val targets = rules.getJSONObject(5).getJSONArray("inboundTag").strings()
            assertTrue(internal in targets)
            assertEquals(!split, local in targets)
            val inbounds = root.getJSONArray("inbounds")
            assertEquals(if (split) 1 else 2, inbounds.length())
            for (i in 0 until inbounds.length()) {
                val inbound = inbounds.getJSONObject(i)
                assertEquals(if (i == 0) internal else local, inbound.getString("tag"))
                assertEquals(if (i == 0) 25000 else 18080, inbound.getInt("port"))
                assertTrue(inbound.getString("listen").startsWith("127."))
                assertEquals("password", inbound.getJSONObject("settings").getString("auth"))
                assertTrue(inbound.getJSONObject("settings").getBoolean("udp"))
                val sniff = inbound.getJSONObject("sniffing")
                assertTrue(sniff.getBoolean("enabled"))
                assertEquals(listOf("http","tls","quic"), sniff.getJSONArray("destOverride").strings())
            }
            val direct = rules.getJSONObject(2).getJSONArray("domain").strings()
            for (host in listOf("ozon.ru","api.ozon.ru","wildberries.ru","wb.ru","wbbasket.ru",
                "basket-01.wbbasket.ru","gosuslugi.ru","mos.su","site.xn--p1ai")) {
                assertTrue(host, direct.any { host == it.removePrefix("domain:") || host.endsWith("." + it.removePrefix("domain:")) })
            }
        }
    }

    @Test fun directHostnamesRespectTheDnsBoundaryAndExplicitPatternSyntax() {
        val input = config()
        val rule = input.getJSONObject("routing").getJSONArray("rules").getJSONObject(2)
        rule.getJSONArray("domain").put("keyword:wbbasket.ru").put("full:x.example").put("other.example")
        val mapped = prepared(input).getJSONObject("routing").getJSONArray("rules")
            .getJSONObject(2).getJSONArray("domain").strings()
        assertTrue("domain:wbbasket.ru" in mapped)
        assertFalse("wbbasket.ru" in mapped)
        assertTrue("keyword:wbbasket.ru" in mapped)
        assertTrue("full:x.example" in mapped)
        assertTrue("other.example" in mapped)
    }

    @Test fun profileDnsSurvivesImportAndCustomOnlyReplacesGeneralResolvers() {
        val input = config()
        val runtime = prepared(input).getJSONObject("dns")
        assertTrue(input.getJSONObject("dns").similar(runtime))
        val custom = prepared(input, listOf("9.9.9.9")).getJSONObject("dns")
        val servers = custom.getJSONArray("servers")
        assertEquals(2, servers.length())
        assertEquals("localhost", servers.getJSONObject(0).getString("address"))
        assertTrue(servers.getJSONObject(0).getBoolean("skipFallback"))
        assertEquals("9.9.9.9", servers.getString(1))
        assertTrue(custom.getBoolean("disableFallbackIfMatch"))
        assertEquals("UseIPv4", custom.getString("queryStrategy"))
        assertTrue(custom.getBoolean("disableCache"))
        assertEquals("192.0.2.100", custom.getJSONObject("hosts").getString("example.net"))
    }

    @Test fun androidBuilderAndUidGuardOnlyReceiveNumericTunResolvers() {
        val sets = listOf(
            dns to listOf("10.16.0.1"),
            listOf(dns[1],"1.1.1.1","8.8.8.8") to listOf("1.1.1.1","8.8.8.8"),
            listOf("localhost","1.1.1.1","8.8.8.8") to listOf("1.1.1.1","8.8.8.8"),
            listOf("localhost","::1","0.0.0.0","224.0.0.1","127.0.0.1") to listOf("10.16.0.1")
        )
        for (split in listOf(false, true)) for ((values, expected) in sets) for (structured in listOf(false,true)) {
            val root = config()
            val servers = JSONArray()
            for (address in values) {
                servers.put(when {
                    address == "localhost" -> root.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
                    structured -> JSONObject().put("address", address)
                    else -> address
                })
            }
            root.getJSONObject("dns").put("servers", servers)
            val draft = SubscriptionParser(ProfileImportParser()).parse(JSONArray().put(root).toString())
                .validProfiles.single()
            val profile = VpnProfile("synthetic", draft.displayName, draft.type, draft.sourceRaw,
                draft.normalizedJson, draft.dnsServers, false, false, emptyList(), 1)
            var seen: TunnelConnectRequest? = null
            val adapter = XrayBackendAdapter(XrayConfigNormalizer(), XrayRuntimeConfigPreparer(),
                object : VpnTunnelLifecycle {
                    override fun connect(request: TunnelConnectRequest): Result<Unit> {
                        seen = request
                        return Result.success(Unit)
                    }
                    override fun disconnect() = Result.success(Unit)
                })
            adapter.start(profile, draft.dnsServers, split, emptySet(), SocksSettings()).getOrThrow()
            val actual = checkNotNull(seen)
            assertEquals(expected, actual.dnsServers)
            assertTrue(servers.similar(JSONObject(actual.runtimeConfig).getJSONObject("dns").getJSONArray("servers")))
        }
    }

    @Test fun fullTunnelDoesNotAcquireRussianExceptionsOrAllowOrphanedRules() {
        val input = config()
        input.getJSONObject("routing").put("rules", JSONArray("""
            [{"type":"field","domain":["domain:control.example"],"outboundTag":"direct"},
             {"type":"field","inboundTag":["unrelated"],"outboundTag":"direct"},
             {"type":"field","inboundTag":["socks","http"],"outboundTag":"proxy"}]"""))
        val rules = prepared(input).getJSONObject("routing").getJSONArray("rules")
        assertEquals(3, rules.length())
        assertFalse(rules.toString().contains("domain:ru"))
        assertEquals(listOf("unrelated"), rules.getJSONObject(1).getJSONArray("inboundTag").strings())
        assertTrue(internal in rules.getJSONObject(2).getJSONArray("inboundTag").strings())
    }

    @Test fun scopedRuleAndSniffingPolicyAreInheritedFromSocksOnly() {
        val input = config()
        val socks = input.getJSONArray("inbounds").getJSONObject(0)
        socks.put("tag", "app-in").getJSONObject("sniffing").put("enabled", false)
        val rules = input.getJSONObject("routing").getJSONArray("rules")
        rules.getJSONObject(2).put("inboundTag", JSONArray().put("app-in"))
        rules.getJSONObject(5).put("inboundTag", JSONArray().put("http"))
        val result = prepared(input)
        val mapped = result.getJSONObject("routing").getJSONArray("rules")
        assertTrue(internal in mapped.getJSONObject(2).getJSONArray("inboundTag").strings())
        assertFalse(internal in mapped.getJSONObject(5).getJSONArray("inboundTag").strings())
        assertFalse(result.getJSONArray("inbounds").getJSONObject(0).getJSONObject("sniffing").getBoolean("enabled"))
    }

    @Test fun implicitDefaultDoesNotShortCircuitIpIfNonMatchAndBalancerIsLast() {
        val input = config()
        val routing = input.getJSONObject("routing")
        routing.put("rules", JSONArray("""[{"type":"field","ip":["192.0.2.0/24"],"outboundTag":"block"}]"""))
        val implicit = prepared(input).getJSONObject("routing").getJSONArray("rules")
        assertEquals(1, implicit.length())
        assertEquals("block", implicit.getJSONObject(0).getString("outboundTag"))
        routing.put("balancers", JSONArray("""[{"tag":"empty","selector":["missing"]},{"tag":"pool","selector":["proxy"]}]"""))
        val balanced = prepared(input).getJSONObject("routing").getJSONArray("rules")
        assertEquals(2, balanced.length())
        assertEquals("block", balanced.getJSONObject(0).getString("outboundTag"))
        assertEquals("pool", balanced.getJSONObject(1).getString("balancerTag"))
    }

    @Test fun happRulesTreatSitesAndAddressesAsSeparateSelectors() {
        val json = """{"DirectSites":["domain:ru"],"DirectIp":["192.0.2.0/24"],"BlockSites":["domain:blocked.ru"],"BlockIp":["203.0.113.1/32"]}"""
        val link = "happ://routing/add/" + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        val happ = checkNotNull(HappRoutingCompat.findFirstRoutingProfile(link))
        val rules = happ.routing.getJSONArray("rules")
        assertEquals(4, rules.length())
        assertEquals(listOf("block","block","direct","direct"),
            (0 until rules.length()).map { rules.getJSONObject(it).getString("outboundTag") })
        for (i in 0 until rules.length()) {
            val rule = rules.getJSONObject(i)
            assertTrue(rule.has("domain") xor rule.has("ip"))
        }
        val root = config().put("inbounds", JSONArray()).put("routing", happ.routing)
        val sniff = prepared(root).getJSONArray("inbounds").getJSONObject(0).getJSONObject("sniffing")
        assertTrue(sniff.getBoolean("routeOnly"))
    }
}
