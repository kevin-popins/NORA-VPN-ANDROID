package com.privatevpn.app.vpn.dataplane

import com.privatevpn.app.vpn.PendingTunnel
import androidx.test.platform.app.InstrumentationRegistry
import com.privatevpn.app.profiles.model.ProfileType
import com.privatevpn.app.vpn.VpnConnectionStatus
import com.privatevpn.app.vpn.VpnRuntimeStateStore
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Exercises the actual ownership boundary, using packet socketpairs instead of a device VPN. */
class NativeRecoveryTest {
    private class FaultyWorker(
        val failAttempts: Int,
        var canRetire: Boolean,
        val silent: Boolean = false,
        val stuckAfterAck: Boolean = false
    ) : NativeWorker {
        var requests = 0
        var forced = 0
        var closed = 0
        var pending: Int? = null
        private var done = false
        override val terminated get() = done
        override fun start(fd: Int, url: String, mtu: Int) = Unit
        override fun requestStop() {
            requests++
            if (requests > failAttempts && !stuckAfterAck) done = true
            pending = when {
                silent -> null
                stuckAfterAck -> 0
                else -> -1
            }
        }
        override fun retire() { forced++; if (canRetire) done = true }
        override fun awaitSignal(timeoutMs: Long): Int? {
            val value = pending
            pending = null
            if (value == null) Thread.sleep(minOf(3, timeoutMs))
            return value
        }
        override fun close() { check(terminated); closed++ }
    }

    private fun manager(worker: FaultyWorker): Tun2ProxyDataPlane =
        Tun2ProxyDataPlane({ worker }, NativeStopPolicy(8, 8, 8)) {}

    @Test fun nonzeroAndTimeoutRetryWithoutReusingOldOwner() {
        for (silent in listOf(false, true)) withPair { fd ->
            val old = FaultyWorker(1, true, silent)
            val previous = manager(old)
            val replacement = manager(FaultyWorker(0, true))
            try {
                previous.startDirect(fd, 1400) { fail() }.getOrThrow()
                assertFalse(replacement.startDirect(fd, 1400) { fail() }.isSuccess)
                assertTrue(previous.stop())
                assertEquals(2, old.requests)
                assertEquals(0, old.forced)
                assertEquals(1, old.closed)
                replacement.startDirect(fd, 1400) { fail() }.getOrThrow()
                assertTrue(previous.stop())
                assertTrue(replacement.isRunning())
            } finally { previous.stop(); replacement.stop() }
        }
    }

    @Test fun acceptedStopWithoutExitRetiresAndWaitsForProof() = withPair { fd ->
        val old = FaultyWorker(0, false, stuckAfterAck = true)
        val first = manager(old)
        val second = manager(FaultyWorker(0, true))
        try {
            first.startDirect(fd, 1400) { fail() }.getOrThrow()
            assertFalse(first.stop())
            assertEquals(1, old.forced)
            assertEquals(0, old.closed)
            assertTrue(second.startDirect(fd, 1400) { fail() }.isFailure)
            assertEquals(0, old.closed)
            old.canRetire = true
            second.startDirect(fd, 1400) { fail() }.getOrThrow()
            assertEquals(1, old.closed)
            first.stop()
            assertTrue(second.isRunning())
        } finally { old.canRetire = true; first.stop(); second.stop() }
    }

    @Test fun realNativeHardRetireThenSwitchBetweenGuardedAndDirect() = withPair { fd ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val failures = AtomicInteger()
        val seen = AtomicReference<NativeTunnelProcess>()
        val wedged = Tun2ProxyDataPlane({ onExit ->
            val real = NativeTunnelProcess(context, onExit).also(seen::set)
            object : NativeWorker by real {
                // Suppress graceful shutdown to exercise retirement on a live JNI process.
                override fun requestStop() = Unit
            }
        }, NativeStopPolicy(25, 30, 2000)) {}
        val active = Tun2ProxyDataPlane(context) {}
        val competitor = Tun2ProxyDataPlane(context) {}
        try {
            wedged.startDirect(fd, 1400) { failures.incrementAndGet() }.getOrThrow()
            assertTrue(wedged.stop())
            assertTrue(seen.get().terminated)
            repeat(12) { i ->
                if (i % 2 == 0) active.startDirect(fd, 1400) { failures.incrementAndGet() }.getOrThrow()
                else active.start("127.0.0.1", 9, "test", "test", fd, 1400, TunPacketPolicy { _, _ -> false }) {
                    failures.incrementAndGet()
                }.getOrThrow()
                assertTrue(active.isRunning())
                assertTrue(competitor.startDirect(fd, 1400) { fail() }.isFailure)
                competitor.stop()
                wedged.stop()
                assertTrue(active.isRunning())
                assertTrue(active.stop())
                assertTrue(active.stop())
            }
            assertEquals(0, failures.get())
        } finally { wedged.stop(); active.stop(); competitor.stop() }
    }

    @Test fun unexpectedEngineDeathNotifiesOnceThenRecovers() = withPair { fd ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val seen = AtomicReference<NativeTunnelProcess>()
        val callback = CountDownLatch(1)
        val failures = AtomicInteger()
        val manager = Tun2ProxyDataPlane({ onExit ->
            NativeTunnelProcess(context, onExit).also(seen::set)
        }, NativeStopPolicy()) {}
        try {
            manager.startDirect(fd, 1400) { failures.incrementAndGet(); callback.countDown() }.getOrThrow()
            seen.get().retire()
            assertTrue(callback.await(3, TimeUnit.SECONDS))
            assertFalse(manager.isRunning())
            manager.startDirect(fd, 1400) { failures.incrementAndGet() }.getOrThrow()
            assertTrue(manager.isRunning())
            assertEquals(1, failures.get())
        } finally { manager.stop() }
    }

    @Test fun largeProfileIsOneShotAndCancelledWorkCannotStartOrStopItsReplacement() {
        val store = VpnRuntimeStateStore
        val initial = store.status.value
        val request = PendingTunnel.Krot("example", "Synthetic", "x".repeat(1_200_000), emptyList(), false, emptySet())
        val first = checkNotNull(store.reserve(ProfileType.KROT) { Result.success(Unit) })
        store.dispatch(first, request) {}
        assertNull(store.consume("stale"))
        assertSame(request, store.consume(first))
        assertNull(store.consume(first))
        store.finishRuntimeForOwner(first, initial)
        val next = checkNotNull(store.reserve(ProfileType.XRAY_JSON) { Result.success(Unit) })
        try {
            assertFalse(store.finishRuntimeForOwner(first, VpnConnectionStatus.ERROR))
            assertTrue(store.isRuntimeOwner(next))
            store.stopActive().getOrThrow()
            var dispatched = false
            assertTrue(runCatching { store.dispatch(next, request) { dispatched = true } }.isFailure)
            assertFalse(dispatched)
            assertNull(store.consume(next))
        } finally { store.finishRuntimeForOwner(next, initial) }
    }

    @Test fun concurrentTileAndHomeStartOwnExactlyOneRuntime() {
        val store = VpnRuntimeStateStore
        val initial = store.status.value
        repeat(100) {
            val gate = CountDownLatch(1)
            val stops = AtomicInteger()
            val wins = AtomicInteger()
            val workers = listOf(ProfileType.KROT, ProfileType.XRAY_JSON, ProfileType.AMNEZIA_WG_20).map { type ->
                thread {
                    gate.await()
                    val token = store.reserve(type) { owner ->
                        stops.incrementAndGet()
                        store.finishRuntimeForOwner(owner, initial)
                        Result.success(Unit)
                    }
                    if (token != null) wins.incrementAndGet() else store.reportIdleError("race")
                }
            }
            gate.countDown()
            workers.forEach { it.join(1000) }
            assertEquals(1, wins.get())
            assertEquals(VpnConnectionStatus.CONNECTING, store.status.value)
            val owner = store.activeType()
            val other = if (owner == ProfileType.KROT) ProfileType.XRAY_JSON else ProfileType.KROT
            store.stopActive(other).getOrThrow()
            assertEquals(0, stops.get())
            store.stopActive().getOrThrow()
            assertEquals(1, stops.get())
            assertNull(store.activeType())
        }
    }

    private fun withPair(test: (Int) -> Unit) {
        val (tun, peer) = createPacketEndpoints()
        tun.use { descriptor -> peer.use { test(descriptor.fd) } }
    }
}
