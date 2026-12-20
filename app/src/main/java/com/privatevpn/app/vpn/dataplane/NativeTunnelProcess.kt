package com.privatevpn.app.vpn.dataplane

import com.privatevpn.app.core.log.FieldLog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal interface NativeWorker : AutoCloseable {
    fun start(fd: Int, url: String, mtu: Int)
    val terminated: Boolean
    fun requestStop()
    fun retire()
    fun awaitSignal(timeoutMs: Long): Int?
}

/** All commands target one Binder incarnation. A service reconnect must never
 * attach the old callback to the next native worker. */
internal class NativeTunnelProcess(
    context: Context,
    private val onExit: (Int) -> Unit
) : NativeWorker, ServiceConnection, IBinder.DeathRecipient {
    private val app = context.applicationContext
    private val service = AtomicReference<IBinder?>()
    private val connected = CountDownLatch(1)
    private val started = CountDownLatch(1)
    private val events = LinkedBlockingQueue<Int>()
    private val closed = AtomicBoolean()
    private val ended = AtomicBoolean()
    private var bound = false
    private var submitted = false

    private val callback = object : IEngineEvents.Stub() {
        override fun started() = started.countDown()
        override fun stopResult(code: Int) { events.offer(code) }
        override fun exited(code: Int) = complete(code, "return")
        override fun rejected() = complete(-1, "rejected")
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (closed.get() || !service.compareAndSet(null, binder)) return
        try {
            binder.linkToDeath(this, 0)
            if (closed.get()) binder.unlinkToDeath(this, 0)
        } catch (_: Exception) {
            complete(-1, "death_link")
        } finally {
            connected.countDown()
        }
    }

    override fun binderDied() = complete(-1, "binder_died")
    override fun onServiceDisconnected(name: ComponentName) {
        if (service.get()?.isBinderAlive == false) complete(-1, "disconnected")
    }

    override fun onNullBinding(name: ComponentName) = complete(-1, "null_binding")
    override fun onBindingDied(name: ComponentName) {
        if (service.get()?.isBinderAlive != true) complete(-1, "binding_died")
    }

    private fun complete(code: Int, reason: String) {
        if (!ended.compareAndSet(false, true)) return
        connected.countDown()
        started.countDown()
        events.offer(code)
        if (!closed.get()) onExit(code)
        FieldLog.event("native_engine_exit", "reason" to reason, "exit_code" to code)
    }

    override val terminated: Boolean
        get() = !submitted || ended.get() || service.get()?.isBinderAlive == false

    override fun start(fd: Int, url: String, mtu: Int) {
        val startedAt = System.nanoTime()
        bound = app.bindService(Intent(app, NativeTunnelService::class.java), this, Context.BIND_AUTO_CREATE)
        if (!bound || !connected.await(3500, TimeUnit.MILLISECONDS) || ended.get()) {
            FieldLog.event("native_bind_failed", "bound" to bound, "ended" to ended.get())
            throw IOException("Native engine could not bind")
        }
        ParcelFileDescriptor.fromFd(fd).use { descriptor ->
            INativeEngine.Stub.asInterface(checkNotNull(service.get())).start(descriptor, url, mtu, callback)
            submitted = true
        }
        if (!started.await(2, TimeUnit.SECONDS) || terminated) {
            FieldLog.event("native_start_failed", "ended" to ended.get())
            throw IOException("Native engine failed to start")
        }
        FieldLog.event("native_start_ack", "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L)
    }

    override fun requestStop() = INativeEngine.Stub.asInterface(service.get()).stop(callback)
    override fun retire() = INativeEngine.Stub.asInterface(service.get()).retire(callback)
    override fun awaitSignal(timeoutMs: Long): Int? = events.poll(timeoutMs, TimeUnit.MILLISECONDS)

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { service.get()?.unlinkToDeath(this, 0) }
            if (bound) runCatching { app.unbindService(this) }
        }
    }
}

/** A zero code means cancellation was requested. Only native return (including
 * a pending stop call) or process death can prove that ownership has ended. */
internal class NativeStopPolicy(
    private val retryMillis: Long = 120,
    private val graceMillis: Long = 850,
    private val retireMillis: Long = 900
) {
    fun stop(worker: NativeWorker, log: (String) -> Unit): Boolean {
        var interrupted = false
        val startedAt = System.nanoTime()
        var attempts = 0
        var lastStatus: Int? = null
        var retired = false
        fun result(confirmed: Boolean): Boolean {
            FieldLog.event(
                "native_stop_result", "attempts" to attempts, "last_status" to lastStatus,
                "retire_requested" to retired, "confirmed" to confirmed, "interrupted" to interrupted,
                "elapsed_ms" to (System.nanoTime() - startedAt) / 1_000_000L
            )
            return confirmed
        }
        fun waitFor(ms: Long, returnOnStatus: Boolean): Int? {
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms)
            while (!worker.terminated) {
                val remaining = end - System.nanoTime()
                if (remaining <= 0) break
                try {
                    val status = worker.awaitSignal(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
                    if (status != null && returnOnStatus) return status
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            return null
        }
        try {
            for (attempt in 1..3) {
                if (worker.terminated) return result(true)
                attempts = attempt
                runCatching { worker.requestStop() }.onFailure {
                    FieldLog.failure("native_stop_request_failed", it, "attempt" to attempt)
                    log("Native stop request failed")
                }
                val status = waitFor(retryMillis, true)
                lastStatus = status
                if (worker.terminated) return result(true)
                if (status == 0) break
                log("Native stop attempt $attempt: " + (status ?: "timeout"))
            }
            waitFor(graceMillis, false)
            if (!worker.terminated) {
                log("Native shutdown timed out, retiring isolated engine")
                retired = true
                FieldLog.event("native_retire_requested", "attempts" to attempts, "last_status" to lastStatus)
                runCatching { worker.retire() }.onFailure {
                    FieldLog.failure("native_retire_failed", it)
                    log("Native retirement failed")
                }
                waitFor(retireMillis, false)
            }
            return result(worker.terminated)
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
