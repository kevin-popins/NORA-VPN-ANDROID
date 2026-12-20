package com.privatevpn.app.vpn.krot

import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException

class KrotDiagnosticsTest {
    @Test fun timeoutStagesAndRetriesHaveNoExceptionText() {
        var clock = 0L
        val trace = KrotTransportTrace(0) { clock }
        val timeout = SocketTimeoutException("sensitive.example")
        clock = 6000L
        assertEquals("tcp", trace.fields(timeout, false).toMap()["stage"])
        trace.tcpRetry()
        clock += 50L
        trace.tcpReady()
        clock += 100L
        val tls = trace.fields(SSLException(timeout), false).toMap()
        assertEquals("tls", tls["stage"])
        assertEquals("timeout", tls["result"])
        assertEquals(true, tls["tcp_retry_timeout"])
        assertEquals(6050L, tls["tcp_ms"])
        assertEquals(100L, tls["tls_ms"])
        assertNull(tls["handshake_ms"])
        trace.tlsReady()
        clock += 80L
        val bootstrap = trace.fields(timeout, false).toMap()
        assertEquals("handshake", bootstrap["stage"])
        assertEquals("timeout", bootstrap["result"])
        assertEquals(80L, bootstrap["handshake_ms"])
        assertEquals(6230L, bootstrap["duration_ms"])
        assertFalse(bootstrap.toString().contains("sensitive"))
        assertEquals("ok", trace.fields(null, false).toMap()["result"])
        assertEquals("cancelled", trace.fields(timeout, true).toMap()["result"])
    }

    @Test fun resumeRefusalAndCancellationAreDistinct() {
        val trace = KrotTransportTrace(3)
        trace.tcpReady()
        trace.tlsReady()
        trace.resumeRejected()
        val failure = IllegalStateException("discard this message")
        val fields = trace.fields(failure, false).toMap()
        assertEquals(3, fields["resume_attempt"])
        assertEquals("resume", fields["stage"])
        assertEquals("rejected", fields["result"])
        assertFalse(fields.toString().contains("discard"))
        assertEquals("cancelled", trace.fields(failure, true).toMap()["result"])
    }

    @Test fun dnsCountsDatagramsAndTcpSynOnly() {
        val counters = KrotCounters()
        val packet = ByteArray(40)
        packet[9] = 17
        packet[23] = 53
        counters.countDnsPacket(packet, 20)
        packet[9] = 6
        counters.countDnsPacket(packet, 20)
        packet[33] = 2
        counters.countDnsPacket(packet, 20)
        packet[23] = 80
        counters.countDnsPacket(packet, 20)
        counters.countDnsPacket(ByteArray(0), 20)
        assertEquals(2L, counters.vpnDns.get())
    }

    @Test fun samplesAreDeltasWithOneFinalFlushAndBoundedKeys() {
        var clock = 123L
        val counters = KrotCounters { clock }
        counters.krotUplinkBytes.addAndGet(42)
        counters.directDown.incrementAndGet()
        counters.guardDrop.incrementAndGet()
        clock += 60_000
        val first = counters.snapshot(false)!!
        assertTrue(first.size <= 24)
        assertEquals(first.size, first.toMap().size)
        for ((key, value) in first) {
            assertTrue(key.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,47}")))
            assertTrue(value is Long || value is Boolean)
        }
        assertEquals(60_000L, first.toMap()["duration_ms"])
        assertEquals(42L, first.toMap()["vpn_up_bytes"])
        assertEquals(1L, first.toMap()["guard_drop"])
        assertEquals(false, first.toMap()["final"])
        counters.krotUplinkBytes.addAndGet(7)
        clock += 201
        val last = counters.snapshot(true)!!.toMap()
        assertEquals(201L, last["duration_ms"])
        assertEquals(7L, last["vpn_up_bytes"])
        assertEquals(0L, last["direct_down"])
        assertEquals(true, last["final"])
        assertNull(counters.snapshot(false))
        assertNull(counters.snapshot(true))
    }
}
