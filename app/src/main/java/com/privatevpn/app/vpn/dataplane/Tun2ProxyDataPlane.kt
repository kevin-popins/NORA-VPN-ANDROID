package com.privatevpn.app.vpn.dataplane

import com.privatevpn.app.core.log.FieldLog
import android.content.Context
import android.os.ParcelFileDescriptor
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class Tun2ProxyDataPlane internal constructor(
    private val workerFactory: ((Int) -> Unit) -> NativeWorker,
    private val stopPolicy: NativeStopPolicy,
    private val log: (String) -> Unit
) {
    constructor(context: Context, log: (String) -> Unit) : this(
        { onExit -> NativeTunnelProcess(context, onExit) }, NativeStopPolicy(), log
    )

    private class Session(
        val owner: Tun2ProxyDataPlane,
        val tun: ParcelFileDescriptor,
        val mode: String,
        val onFailure: (Throwable) -> Unit
    ) {
        val stopping = AtomicBoolean()
        val failureReported = AtomicBoolean()
        var relay: GuardedTunRelay? = null
        var worker: NativeWorker? = null
        var accepted = false
    }

    fun start(
        socksHost: String,
        socksPort: Int,
        socksUsername: String,
        socksPassword: String,
        tunFd: Int,
        mtu: Int,
        packetPolicy: TunPacketPolicy? = null,
        onFailure: (Throwable) -> Unit = {}
    ): Result<Unit> {
        require(socksPort in 1..65535)
        require(socksUsername.isNotBlank() && socksPassword.isNotBlank())
        fun encode(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val proxy = "socks5://${encode(socksUsername)}:${encode(socksPassword)}@$socksHost:$socksPort"
        return startNative(proxy, tunFd, mtu, packetPolicy, onFailure)
    }

    /** Only for a private socketpair carrying post-admission, explicitly direct packets. */
    internal fun startDirect(fd: Int, mtu: Int, onFailure: (Throwable) -> Unit): Result<Unit> =
        startNative("none", fd, mtu, null, onFailure)

    private fun startNative(
        proxyUrl: String,
        tunFd: Int,
        mtu: Int,
        packetPolicy: TunPacketPolicy?,
        onFailure: (Throwable) -> Unit
    ): Result<Unit> = synchronized(lock) {
        val mode = if (proxyUrl == "none") "direct" else "socks"
        val startedAt = System.nanoTime()
        var stage = "admission"
        FieldLog.event("dataplane_start", "mode" to mode, "guarded" to (packetPolicy != null), "mtu" to mtu)
        runCatching {
            require(tunFd >= 0 && mtu in 1..65535)
            active?.let { previous ->
                check(previous.stopping.get() || previous.worker?.terminated == true || previous.failureReported.get()) {
                    "tun2proxy уже запущен"
                }
                check(previous.owner.stopSession(previous)) { "tun2proxy ещё останавливается" }
            }

            stage = "tun"
            val session = Session(this, ParcelFileDescriptor.fromFd(tunFd), mode, onFailure)
            active = session
            try {
                stage = "relay"
                session.relay = packetPolicy?.let { policy ->
                    GuardedTunRelay(session.tun.fileDescriptor, policy) { error -> reportFailure(session, error) }
                }
                val worker = workerFactory { code ->
                    reportFailure(session, IllegalStateException("Native engine exited ($code)"))
                }
                session.worker = worker
                session.relay?.start()
                stage = "native_start"
                worker.start(session.relay?.nativeFd ?: session.tun.fd, proxyUrl, mtu)
                // JNI installs its process-local cancellation token during startup.
                stage = "native_check"
                worker.awaitSignal(350)
                check(!worker.terminated && !session.failureReported.get() && session.relay?.isRunning() != false) {
                    "Native engine exited during startup"
                }
                session.accepted = true
                FieldLog.event(
                    "dataplane_ready", "mode" to mode,
                    "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L
                )
                safeLog("tun2proxy started, guarded=${packetPolicy != null}")
            } catch (error: Throwable) {
                stopSession(session)
                throw error
            }
        }.onFailure {
            FieldLog.event("dataplane_start_failed", "mode" to mode, "stage" to stage)
        }
    }

    fun isRunning(): Boolean = synchronized(lock) {
        val session = active ?: return@synchronized false
        session.owner === this && session.accepted && !session.stopping.get() &&
            !session.failureReported.get() && session.worker?.terminated == false && session.relay?.isRunning() != false
    }

    fun packetGuardCounters(): GuardedTunRelay.Counters? = synchronized(lock) {
        active?.takeIf { it.owner === this }?.relay?.counters()
    }

    fun stop(): Boolean = synchronized(lock) {
        val session = active ?: return@synchronized true
        session.owner !== this || stopSession(session)
    }

    /** All mutable ownership is protected by one lock. Binder callbacks only
     * post failures and signal waiters. They never need this lock to exit. */
    private fun stopSession(session: Session): Boolean {
        if (active !== session || session.owner !== this) return false
        session.stopping.set(true)
        session.relay?.stopAdmission()
        val worker = session.worker
        if (worker != null && !stopPolicy.stop(worker, ::safeLog)) {
            safeLog("Native retirement awaiting confirmation")
            return false
        }
        try {
            session.relay?.close()
            session.tun.close()
            worker?.close()
        } catch (error: Exception) {
            FieldLog.failure("dataplane_release_pending", error, "mode" to session.mode)
            safeLog("Native resource release pending")
            return false
        }
        val counters = session.relay?.counters()
        FieldLog.event(
            "dataplane_closed", "mode" to session.mode, "accepted" to session.accepted,
            "admitted_packets" to counters?.admittedPackets, "denied_packets" to counters?.deniedPackets
        )
        active = null
        return true
    }

    private fun reportFailure(session: Session, error: Throwable) {
        if (session.stopping.get() || !session.failureReported.compareAndSet(false, true)) return
        session.relay?.stopAdmission()
        Thread({
            val notify = synchronized(lock) {
                active === session && session.accepted && !session.stopping.get()
            }
            if (notify) runCatching { session.onFailure(error) }
        }, "privatevpn-dataplane-failure").apply { isDaemon = true; start() }
    }

    private fun safeLog(message: String) {
        runCatching { log(message) }
    }

    private companion object {
        val lock = Any()
        var active: Session? = null
    }
}
