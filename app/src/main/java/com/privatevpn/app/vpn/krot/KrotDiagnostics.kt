package com.privatevpn.app.vpn.krot

import com.privatevpn.app.core.log.FieldLog
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong

// elapsedRealtime includes suspend, which counts against the server's resume window.
// The fallback keeps the protocol harness usable on a JVM without the Android runtime.
internal fun krotNowMs(): Long = try {
    android.os.SystemClock.elapsedRealtime()
} catch (_: RuntimeException) {
    System.nanoTime() / 1_000_000L
}

internal enum class KrotPhase {
    DISPATCH, PROFILE, POLICY, TRANSPORT, PROBE_TUN, NETWORK, DNS, HTTPS, EXIT, DIRECT, TUN, ACTIVE
}

/** One record per transport attempt. No host, server response, ticket or error text. */
internal class KrotTransportTrace(
    private val resumeAttempt: Int,
    private val now: () -> Long = ::krotNowMs
) {
    private val started = now()
    private var tcpDone: Long? = null
    private var tlsDone: Long? = null
    private var retry = false
    private var rejected = false

    fun tcpRetry() { retry = true }
    fun tcpReady() { tcpDone = now() }
    fun tlsReady() { tlsDone = now() }
    fun resumeRejected() { rejected = true }

    fun fields(error: Throwable?, cancelled: Boolean): Array<Pair<String, Any?>> {
        val end = now()
        val tcp = tcpDone
        val tls = tlsDone
        return arrayOf(
            "resume_attempt" to resumeAttempt, "duration_ms" to (end - started),
            "tcp_ms" to ((tcp ?: end) - started),
            "tls_ms" to tcp?.let { (tls ?: end) - it },
            "handshake_ms" to tls?.let { end - it },
            "tcp_retry_timeout" to retry,
            "stage" to when {
                tcp == null -> "tcp"
                tls == null -> "tls"
                rejected -> "resume"
                else -> "handshake"
            },
            "result" to when {
                cancelled -> "cancelled"
                rejected -> "rejected"
                error == null -> "ok"
                error is SocketTimeoutException || error.cause is SocketTimeoutException -> "timeout"
                else -> "error"
            }
        )
    }

    fun finish(error: Throwable?, cancelled: Boolean) {
        val data = fields(error, cancelled)
        if (error == null || cancelled) FieldLog.event("krot_transport", *data)
        else FieldLog.failure("krot_transport", error, *data)
    }
}

/** Packet loops only increment counters. Snapshots and allocations happen on the timer or stop. */
internal class KrotCounters(private val now: () -> Long = ::krotNowMs) {
    val tunReadPackets = AtomicLong()
    val tunReadBytes = AtomicLong()
    val tunWritePackets = AtomicLong()
    val tunWriteBytes = AtomicLong()
    val krotUplinkPackets = AtomicLong()
    val krotUplinkBytes = AtomicLong()
    val krotDownlinkPackets = AtomicLong()
    val krotDownlinkBytes = AtomicLong()
    val directUp = AtomicLong()
    val directDown = AtomicLong()
    val directUpBytes = AtomicLong()
    val directDownBytes = AtomicLong()
    val droppedIpv6Packets = AtomicLong()
    val guardDrop = AtomicLong()
    val routeDrop = AtomicLong()
    val writeDrop = AtomicLong()
    val resumeAttempts = AtomicLong()
    val resumeSuccesses = AtomicLong()
    val losses = AtomicLong()
    val vpnDns = AtomicLong()
    val directDns = AtomicLong()
    val blockedDns = AtomicLong()
    val localDns = AtomicLong()
    val dnsFailures = AtomicLong()
    val dnsBusy = AtomicLong()

    /** Count classic DNS outbound UDP datagrams and TCP SYNs, including explicit resolvers. */
    fun countDnsPacket(packet: ByteArray, offset: Int) {
        if (offset < 20 || packet.size < offset + 8 || packet[2 + offset].toInt() != 0 ||
            packet[3 + offset].toInt() != 53) return
        val protocol = packet[9].toInt()
        if (protocol == 17 || (protocol == 6 && packet.size >= offset + 20 &&
                (packet[offset + 13].toInt() and 2) != 0)) {
            vpnDns.incrementAndGet()
        }
    }

    private val values = listOf(
        "vpn_up" to krotUplinkPackets, "vpn_down" to krotDownlinkPackets,
        "vpn_up_bytes" to krotUplinkBytes, "vpn_down_bytes" to krotDownlinkBytes,
        "direct_up" to directUp, "direct_down" to directDown,
        "direct_up_bytes" to directUpBytes, "direct_down_bytes" to directDownBytes,
        "guard_drop" to guardDrop, "route_drop" to routeDrop, "ipv6_drop" to droppedIpv6Packets,
        "write_drop" to writeDrop, "losses" to losses, "resume_attempts" to resumeAttempts,
        "resumed" to resumeSuccesses, "dns_vpn" to vpnDns, "dns_direct" to directDns,
        "dns_block" to blockedDns, "dns_local_replies" to localDns,
        "dns_errors" to dnsFailures, "dns_busy" to dnsBusy
    )
    private val previous = LongArray(values.size)
    private var start = now()
    private var finished = false

    @Synchronized
    fun snapshot(stop: Boolean): Array<Pair<String, Any?>>? {
        if (finished) return null
        finished = stop
        val end = now()
        val fields = ArrayList<Pair<String, Any?>>(values.size + 2)
        fields.add("duration_ms" to (end - start))
        fields.add("final" to stop)
        start = end
        values.forEachIndexed { index, (name, value) ->
            val total = value.get()
            fields.add(name to (total - previous[index]))
            previous[index] = total
        }
        return fields.toTypedArray()
    }
}
