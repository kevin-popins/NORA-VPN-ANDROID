package com.privatevpn.app.vpn.dataplane

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.github.shadowsocks.bg.Tun2proxy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs in the private :tun2proxy process. The VPN service, policy and actual
 * guarded TUN stay in the application process. Every transaction is tied to
 * the unique callback binder of its session, including forced retirement.
 */
class NativeTunnelService : Service() {
    private val binder = object : INativeEngine.Stub() {
        override fun start(tun: ParcelFileDescriptor, proxyUrl: String, mtu: Int, events: IEngineEvents) {
            synchronized(lock) {
                if (Binder.getCallingUid() != Process.myUid() ||
                    Binder.getCallingPid() == Process.myPid() || active != null
                ) {
                    tun.close()
                    events.rejected()
                    return
                }
                val session = NativeSession(this@NativeTunnelService, events, tun)
                active = session
                try {
                    events.asBinder().linkToDeath(session, 0)
                    Thread({
                        val exit = runCatching {
                            events.started()
                            Tun2proxy.run(
                                proxyUrl, tun.fd, false, mtu.toChar(), Tun2proxy.VERBOSITY_ERROR,
                                if (proxyUrl == "none") Tun2proxy.DNS_DIRECT else Tun2proxy.DNS_VIRTUAL
                            )
                        }.getOrDefault(-1)
                        synchronized(lock) {
                            if (active !== session) return@Thread
                            session.returned = true
                            finishWhenIdle(session, exit)
                        }
                    }, "nora-native-run").start()
                } catch (_: Throwable) {
                    session.returned = true
                    finishWhenIdle(session, -1)
                }
            }
        }

        override fun stop(owner: IEngineEvents) {
            synchronized(lock) {
                val session = ownedBy(owner) ?: return
                if (session.returned || !session.stopInFlight.compareAndSet(false, true)) return
                // JNI may itself block. Keep Binder available for retire() even then.
                Thread({
                    val result = runCatching { Tun2proxy.stop() }.getOrDefault(-1)
                    synchronized(lock) {
                        session.stopInFlight.set(false)
                        if (active !== session) return@Thread
                        runCatching { session.events.stopResult(result) }
                        if (session.returned) finishWhenIdle(session, session.exitCode)
                    }
                }, "nora-native-stop").start()
            }
        }

        override fun retire(owner: IEngineEvents) {
            synchronized(lock) {
                if (ownedBy(owner) != null) retireSelf()
            }
        }

        private fun ownedBy(events: IEngineEvents): NativeSession? =
            active?.takeIf { Binder.getCallingUid() == Process.myUid() && it.events.asBinder() == events.asBinder() }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        synchronized(lock) { if (active?.service === this) retireSelf() }
        super.onDestroy()
    }

    private class NativeSession(
        val service: NativeTunnelService,
        val events: IEngineEvents,
        val descriptor: ParcelFileDescriptor
    ) : IBinder.DeathRecipient {
        val stopInFlight = AtomicBoolean()
        var returned = false
        var exitCode = -1

        override fun binderDied() {
            synchronized(lock) { if (active === this) retireSelf() }
        }
    }

    private companion object {
        // Process-wide, including the gap between unbind and a new service instance.
        private val lock = Any()
        private var active: NativeSession? = null

        private fun finishWhenIdle(session: NativeSession, code: Int) {
            session.exitCode = code
            if (session.stopInFlight.get()) return
            runCatching { session.descriptor.close() }
            runCatching { session.events.asBinder().unlinkToDeath(session, 0) }
            active = null
            // Some JNI startup failures return before clearing their static
            // cancellation token. Require Binder death, not a reused process.
            if (code != 0) retireSelf()
            else runCatching { session.events.exited(code) }
        }

        private fun retireSelf() {
            // Never target a PID supplied by a caller or cached across sessions.
            Process.killProcess(Process.myPid())
        }
    }
}
