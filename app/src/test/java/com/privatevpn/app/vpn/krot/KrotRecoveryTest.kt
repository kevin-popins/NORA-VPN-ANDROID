package com.privatevpn.app.vpn.krot

import com.privatevpn.app.core.backend.krot.KrotFrameType
import com.privatevpn.app.core.backend.krot.KrotSecureOptions
import com.privatevpn.app.core.backend.krot.KrotSecureStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Test

class KrotRecoveryTest {
    private class Channel : Closeable {
        var closed = false
        override fun close() { closed = true }
    }

    @Test fun outageAcrossTicketBoundaryDoesNotSpendFreshConnectionBudget() {
        for (elapsed in listOf(1L, 84_999L, 85_000L, 15*60_000L, 7*3600_000L)) {
            var clock = 0L
            var network = false
            val policy = KrotRecovery({ clock }, { false }, { network }) { _, _ ->
                clock += elapsed
                network = true
            }
            val connection = policy.restore("old") { ticket, attempt ->
                assertTrue(network)
                assertEquals(1, attempt)
                assertEquals(if (elapsed < 85_000) "old" else null, ticket)
                Channel()
            }
            assertNotNull(connection)
            assertTrue(policy.waitedForNetwork)
        }
    }

    @Test fun linkReplacedWhileTheFirstSocketWasBlockedUsesFreshAuthentication() {
        var clock = 0L
        var generation = 0L
        val policy = KrotRecovery({ clock }, { false }, { true }) { _, _ -> fail() }
        val channel = policy.restore("old", { generation }) { ticket, attempt ->
            if (attempt == 1) {
                assertEquals("old", ticket)
                clock = 500_000L
                generation++
                throw ConnectException()
            }
            assertNull(ticket)
            Channel()
        }
        assertNotNull(channel)
        assertEquals(2, policy.attempts)
    }

    @Test fun noTicketAndBriefFailedResumeBothRecover() {
        for (prior in listOf(null, "old")) {
            var clock = 8L
            val policy = KrotRecovery({clock}, {false}, {true}) { wait, _ -> clock += wait }
            assertNotNull(policy.restore(prior) { ticket, attempt ->
                assertEquals(prior, ticket)
                if (attempt <= 2) throw ConnectException()
                Channel()
            })
            assertEquals(3, policy.attempts)
            assertEquals(758L, clock)
        }
    }

    @Test fun persistentOnlineFailureHasABoundedBackoff() {
        var clock = 0L
        val policy = KrotRecovery({clock}, {false}, {true}) { delay, _ ->
            assertTrue(delay in 1..4000)
            clock += delay
        }
        assertNull(policy.restore<Channel>("old") { _, _ -> throw SocketTimeoutException() })
        assertEquals(85_000L, clock)
        assertTrue(policy.attempts in 15..30)
    }

    @Test fun cancellationReleasesOfflineWaitAndRejectsLateSocket() {
        val gate = KrotLinkGate()
        val cancelled = AtomicBoolean()
        val entered = CountDownLatch(1)
        val policy = KrotRecovery({0L}, cancelled::get, {false}) { ms, done ->
            entered.countDown()
            gate.waitFor(ms, done)
        }
        val finished = CountDownLatch(1)
        val t = thread(isDaemon = true) {
            assertNull(policy.restore<Channel>("old") { _, _ -> error("must not connect") })
            finished.countDown()
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        cancelled.set(true)
        gate.signal()
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        t.join(1000)
        assertEquals(0, policy.attempts)
        cancelled.set(false)
        val channel = Channel()
        val online = KrotRecovery({0L}, cancelled::get, {true}) { _, _ -> error("no wait") }
        assertNull(online.restore(null) { _, _ -> cancelled.set(true); channel })
        assertTrue(channel.closed)
    }

    @Test fun invalidServerOrProtocolIsNeverRetried() {
        listOf(SSLHandshakeException("invalid"), IllegalArgumentException(), SecurityException()).forEach { error ->
            val policy = KrotRecovery({0L}, {false}, {true}) { _, _ -> fail() }
            val thrown = runCatching { policy.restore<Channel>("old") { _, _ -> throw error } }.exceptionOrNull()
            assertSame(error, thrown)
            assertEquals(1, policy.attempts)
        }
    }

    @Test fun onlyPreAuthTlsTimeoutCanRetryOnce() {
        var t = 0L
        var retries = 0
        val result = openInitialKrot({false}, {t}, {retries++}) { timeout ->
            if (t == 0L) {
                assertEquals(7500, timeout)
                t += 8000
                throw KrotTlsTimeout(SocketTimeoutException())
            }
            assertEquals(7000, timeout)
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(1, retries)
        listOf(SocketTimeoutException(), SSLHandshakeException("bad certificate"), IllegalStateException()).forEach { e ->
            val thrown = runCatching { openInitialKrot<Unit>({false},{t},{fail()}) { throw e } }.exceptionOrNull()
            assertSame(e, thrown)
        }
        var count = 0
        assertThrows(KrotTlsTimeout::class.java) {
            openInitialKrot<Unit>({false},{0L},{}) { count++; throw KrotTlsTimeout(SocketTimeoutException()) }
        }
        assertEquals(2, count)
        assertThrows(KrotTlsTimeout::class.java) {
            openInitialKrot<Unit>({true},{0L},{fail()}) { throw KrotTlsTimeout(SocketTimeoutException()) }
        }
    }

    @Test fun oneWritePerFrameRemainsCompatibleAcrossKeyUpdatesAndPadding() {
        val seed = ByteArray(32) { it.toByte() }
        val out = object : ByteArrayOutputStream() {
            var calls = 0
            override fun write(b: ByteArray, off: Int, len: Int) { calls++; super.write(b, off, len) }
        }
        val opt = KrotSecureOptions.Disabled.copy(keyUpdateEnabled = true, paddingEnabled = true,
            paddingMinBytes = 2, paddingMaxBytes = 24, keyUpdateMinPackets = 8, keyUpdateMaxPackets = 8)
        val sender = KrotSecureStream(ByteArrayInputStream(byteArrayOf()), out, seed, "a", "b", opt)
        val chunks = List(48) { n -> ByteArray(13 + n * 23) { (it + n).toByte() } }
        for (chunk in chunks) sender.writeFrame(KrotFrameType.Packet, chunk)
        assertEquals(48 + 5, out.calls)
        val reader = KrotSecureStream(ByteArrayInputStream(out.toByteArray()), ByteArrayOutputStream(), seed, "b", "a", opt)
        for (chunk in chunks) assertArrayEquals(chunk, reader.readFrame().payload)
    }
}
