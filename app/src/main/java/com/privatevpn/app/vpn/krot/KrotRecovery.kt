package com.privatevpn.app.vpn.krot

import java.io.EOFException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLException
import kotlin.concurrent.withLock

/** Sleep without polling a dead network. Signals are independent of the transport lock. */
internal class KrotLinkGate {
    private val lock = ReentrantLock()
    private val change = lock.newCondition()

    fun signal() = lock.withLock { change.signalAll() }

    fun waitFor(ms: Long, until: () -> Boolean) = lock.withLock {
        var left = ms * 1_000_000L
        while (left > 0 && !until()) left = change.awaitNanos(left)
    }
}

internal fun isLinkError(error: Throwable): Boolean {
    if (error is SSLException) return false
    return error is SocketException || error is SocketTimeoutException ||
        error is EOFException || error is UnknownHostException
}

/** Retry once only when TLS timed out before the client hello carrying credentials. */
internal inline fun <T> openInitialKrot(
    cancelled: () -> Boolean,
    now: () -> Long,
    onRetry: () -> Unit,
    open: (tlsTimeoutMs: Int) -> T
): T {
    val end = now() + 15_000L
    try {
        return open(7_500)
    } catch (e: KrotTlsTimeout) {
        val remaining = end - now()
        if (cancelled() || remaining <= 0) throw e
        onRetry()
        if (cancelled()) throw e
        return open(minOf(7_500L, remaining).toInt())
    }
}

internal class KrotTlsTimeout(cause: Throwable) : SocketTimeoutException("KRot TLS timeout") {
    init { initCause(cause) }
}

/** Time on a disconnected link consumes the old ticket's grace period, not the
 * first attempt on the next usable network. The original TUN stays installed. */
internal class KrotRecovery(
    private val now: () -> Long,
    private val cancelled: () -> Boolean,
    private val online: () -> Boolean,
    private val waitFor: (Long, () -> Boolean) -> Unit
) {
    var attempts = 0
        private set
    var waitedForNetwork = false
        private set

    fun <T : AutoCloseable> restore(
        ticket: String?,
        generation: () -> Long = { 0L },
        open: (String?, Int) -> T
    ): T? {
        val start = now()
        val resumeUntil = start + GRACE_MS
        var onlineDeadline = resumeUntil
        var failures = 0
        var link = generation()
        while (!cancelled()) {
            if (!online()) {
                waitedForNetwork = true
                waitFor(30_000L) { cancelled() || online() }
                if (!online()) continue
                failures = 0
                onlineDeadline = now() + GRACE_MS
            }
            // A handover can start and finish while a socket is blocked, or
            // while Android is asleep. Only the new link gets a fresh budget.
            val current = generation()
            if (link != current) {
                failures = 0
                link = current
                onlineDeadline = now() + GRACE_MS
            }
            if (cancelled() || now() >= onlineDeadline) break
            attempts++
            val validTicket = ticket?.takeIf { it.isNotBlank() && now() < resumeUntil }
            try {
                val opened = open(validTicket, attempts)
                if (cancelled()) {
                    opened.close()
                    return null
                }
                return opened
            } catch (error: Exception) {
                if (cancelled()) break
                if (!isLinkError(error)) throw error
                failures++
                val delay = minOf(4_000L, 250L shl minOf(failures - 1, 4))
                val remaining = onlineDeadline - now()
                if (remaining > 0) waitFor(minOf(delay, remaining)) { cancelled() || generation() != link || !online() }
            }
        }
        return null
    }

    private companion object {
        const val GRACE_MS = 85_000L
    }
}
