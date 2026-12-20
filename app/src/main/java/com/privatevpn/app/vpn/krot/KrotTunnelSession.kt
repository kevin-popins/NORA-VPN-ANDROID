package com.privatevpn.app.vpn.krot

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.privatevpn.app.vpn.dataplane.Tun2ProxyDataPlane
import com.privatevpn.app.vpn.dataplane.createPacketEndpoints
import com.privatevpn.app.vpn.dataplane.TunPacketPolicy
import com.privatevpn.app.core.backend.krot.KrotConnectionSpec
import com.privatevpn.app.core.backend.krot.KrotFrameType
import com.privatevpn.app.core.backend.krot.KrotProtocol
import com.privatevpn.app.core.backend.krot.KrotTransportSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Semaphore
import com.privatevpn.app.core.backend.krot.KrotRouting
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import com.privatevpn.app.core.log.FieldLog
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class KrotTunnelSession(
    private val direct: Tun2ProxyDataPlane,
    private val spec: KrotConnectionSpec,
    private val establishTunInterface: (Boolean) -> ParcelFileDescriptor,
    private val verify: (() -> Boolean) -> Unit,
    private val phase: (KrotPhase) -> Unit,
    private val probePolicy: TunPacketPolicy?,
    private val router: KrotPacketRouter?,
    private val mtu: Int,
    private val protectSocket: (Socket) -> Boolean,
    private val isNetworkAvailable: () -> Boolean,
    private val recovering: (Boolean) -> Unit,
    private val linkGeneration: () -> Long,
    private val log: (String) -> Unit,
    private val onFailure: (Throwable) -> Unit,
    private val packetPolicy: TunPacketPolicy? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopped = AtomicBoolean(true)
    private val failureReported = AtomicBoolean(false)
    private val counters = router?.counters ?: KrotCounters()
    private val resumeLock = ReentrantLock()
    private val link = KrotLinkGate()

    @Volatile
    private var transport: KrotTransportSession? = null

    @Volatile
    private var resumeTicket: String? = null

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile private var directSocket: ParcelFileDescriptor? = null
    @Volatile private var pendingSocket: Socket? = null
    private val cancelled = AtomicBoolean()
    @Volatile private var verifying = true
    @Volatile private var logicalSession = 0L
    private val dnsLimit = Semaphore(16)
    private val broadcast = spec.tunnel.broadcast()
    private val lifecycle = Any()
    private val outputLock = Any()

    fun cancelPending() {
        cancelled.set(true)
        link.signal()
        runCatching { pendingSocket?.close() }
    }

    private fun attachTun(probe: Boolean) = synchronized(lifecycle) {
        check(!stopped.get())
        val previous = tunInterface
        tunInterface = establishTunInterface(probe)
        verifying = probe
        previous?.close()
    }

    fun start() {
        check(stopped.compareAndSet(true, false)) { "KRot session is already running" }

        phase(KrotPhase.TRANSPORT)
        val openedTransport = openInitialKrot(
            cancelled::get, ::krotNowMs, { FieldLog.event("krot_tls_retry") }
        ) { timeout -> openTransport(resumeTicket = null, attempt = 0, tlsTimeoutMs = timeout) }
        synchronized(lifecycle) {
            if (stopped.get() || cancelled.get()) { openedTransport.close(); error("KRot cancelled") }
            transport = openedTransport
        }
        resumeTicket = openedTransport.resumeTicket.takeIf { it.isNotBlank() }
        log("KRot session established")
        if (resumeTicket != null) {
            log("KRot session_resume_v1 ticket received")
        }
        log(
            "KRot secure features: key_update_v1=${openedTransport.secureOptions.keyUpdateEnabled} " +
                "shape_padding_v1=${openedTransport.secureOptions.paddingEnabled}"
        )

        phase(KrotPhase.PROBE_TUN)
        attachTun(probe = true)
        startRelayLoops()
        verify { stopped.get() }
        check(counters.krotUplinkPackets.get() > 0 && counters.tunWritePackets.get() > 0) { "KRot bidirectional check failed" }
        log("KRot DNS and HTTPS verified through the encrypted relay")
        if (router != null) {
            phase(KrotPhase.DIRECT)
            val (socket, endpoint) = createPacketEndpoints()
            synchronized(lifecycle) {
                if (stopped.get()) {
                    socket.close()
                    endpoint.close()
                    error("KRot cancelled")
                }
                directSocket = socket
                endpoint.use { direct.startDirect(it.fd, mtu, ::reportFailure).getOrThrow() }
            }
        }
        phase(KrotPhase.TUN)
        attachTun(probe = false)
        directSocket?.let(::startDirectReader)
        startCounterLogger()
    }

    /** Retain the final descriptor without a reader after an unexpected loss.
     * Android keeps its routes until an explicit disconnect, retry or revocation.
     */
    fun stop(holdRoutes: Boolean = false): ParcelFileDescriptor? {
        if (!stopped.compareAndSet(false, true)) return null
        scope.cancel()
        cancelPending()
        val retained = synchronized(lifecycle) {
            val tun = tunInterface
            tunInterface = null
            if (holdRoutes && !verifying) tun else {
                runCatching { tun?.close() }
                null
            }
        }
        direct.stop()
        runCatching { directSocket?.close() }
        directSocket = null
        val current = transport
        transport = null
        if (current != null) {
            val closer = Thread({
                runCatching { current.secureStream.writeFrame(KrotFrameType.Close, ByteArray(0)) }
            }, "krot-close").apply { isDaemon = true; start() }
            runCatching { closer.join(200) }
            current.close()
        }
        logCounters(stop = true)
        return retained
    }

    private fun readPacket(fd: ParcelFileDescriptor, buffer: ByteArray): Int {
        val poll = StructPollfd().apply {
            this.fd = fd.fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        return try {
            if (Os.poll(arrayOf(poll), 200) == 0) 0 else {
                val n = Os.read(fd.fileDescriptor, buffer, 0, buffer.size)
                if (n <= 0) throw IOException("Packet interface closed")
                n
            }
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) 0 else throw e
        }
    }

    private fun writePacket(fd: ParcelFileDescriptor, packet: ByteArray): Boolean {
        return try {
            Os.write(fd.fileDescriptor, packet, 0, packet.size) == packet.size
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) false else throw e
        }
    }

    private fun deliver(packet: ByteArray, path: KrotPacketRouter.Path) {
        val output = tunInterface ?: return
        if (!verifying && router?.restore(packet, path) == false) {
            counters.routeDrop.incrementAndGet()
            return
        }
        KrotPacketTrace.repairIpv4Checksums(packet)
        synchronized(outputLock) {
            if (stopped.get() || tunInterface !== output) return
            try {
                if (writePacket(output, packet)) {
                    counters.tunWritePackets.incrementAndGet()
                    counters.tunWriteBytes.addAndGet(packet.size.toLong())
                    if (path == KrotPacketRouter.Path.DIRECT) {
                        counters.directDown.incrementAndGet()
                        counters.directDownBytes.addAndGet(packet.size.toLong())
                    }
                } else counters.writeDrop.incrementAndGet()
            } catch (error: Throwable) {
                if (tunInterface === output) throw error
            }
        }
    }

    private fun startDirectReader(fd: ParcelFileDescriptor) {
        scope.launch {
            val buffer = ByteArray(MAX_PACKET_SIZE)
            try {
                while (isActive && !stopped.get()) {
                    val length = readPacket(fd, buffer)
                    if (length > 0) deliver(buffer.copyOf(length), KrotPacketRouter.Path.DIRECT)
                }
            } catch (error: Throwable) { reportFailure(error) }
        }
    }

    private fun startRelayLoops() {
        scope.launch {
            val buffer = ByteArray(MAX_PACKET_SIZE)
            try {
                while (isActive && !stopped.get()) {
                    val packetSession = logicalSession
                    val input = tunInterface ?: break
                    val len = try {
                        readPacket(input, buffer)
                    } catch (error: Throwable) {
                        if (synchronized(lifecycle) { input !== tunInterface }) continue
                        throw error
                    }
                    if (len == 0 || input !== tunInterface) continue
                    val admission = if (verifying) probePolicy else packetPolicy
                    if (admission?.allowsPacket(buffer, len) == false) {
                        counters.guardDrop.incrementAndGet()
                        continue
                    }
                    val packet = buffer.copyOf(len)
                    counters.tunReadPackets.incrementAndGet()
                    counters.tunReadBytes.addAndGet(packet.size.toLong())
                    if (!KrotPacketTrace.isRoutableDestination(packet, broadcast)) {
                        if (KrotPacketTrace.version(packet) == 6) counters.droppedIpv6Packets.incrementAndGet()
                        else counters.routeDrop.incrementAndGet()
                        continue
                    }
                    val path = if (verifying || router == null) {
                        counters.countDnsPacket(packet, (packet[0].toInt() and 15) * 4)
                        KrotPacketRouter.Path.KROT
                    } else router.route(packet)
                    if (path == KrotPacketRouter.Path.DROP) {
                        counters.routeDrop.incrementAndGet()
                        continue
                    }
                    if (path == KrotPacketRouter.Path.LOCAL_DNS) {
                        if (!dnsLimit.tryAcquire()) {
                            counters.dnsBusy.incrementAndGet()
                            continue
                        }
                        scope.launch {
                            try {
                                val answer = checkNotNull(router).resolveDirect(packet) { host ->
                                    InetAddress.getAllByName(host).filterIsInstance<Inet4Address>()
                                        .map { KrotRouting.parseV4(checkNotNull(it.hostAddress)) }
                                }
                                if (answer != null) {
                                    counters.localDns.incrementAndGet()
                                    deliver(answer, KrotPacketRouter.Path.LOCAL_DNS)
                                }
                            } catch (error: Throwable) {
                                reportFailure(error)
                            } finally {
                                dnsLimit.release()
                            }
                        }
                        continue
                    }
                    KrotPacketTrace.repairIpv4Checksums(packet)
                    if (path == KrotPacketRouter.Path.DIRECT) {
                        if (writePacket(checkNotNull(directSocket), packet)) {
                            counters.directUp.incrementAndGet()
                            counters.directUpBytes.addAndGet(packet.size.toLong())
                        } else counters.writeDrop.incrementAndGet()
                        continue
                    }
                    counters.krotUplinkPackets.incrementAndGet()
                    counters.krotUplinkBytes.addAndGet(packet.size.toLong())
                    writeFrameWithResume(KrotFrameType.Packet, packet, packetSession)
                }
            } catch (error: Throwable) {
                reportFailure(error)
            }
        }

        scope.launch {
            try {
                while (isActive && !stopped.get()) {
                    val activeTransport = currentTransport()
                    val frame = try {
                        activeTransport.secureStream.readFrame()
                    } catch (error: Throwable) {
                        if (stopped.get()) throw error
                        if (resumeTransport(activeTransport, error, downlink = true)) continue
                        throw error
                    }
                    when (frame.type) {
                        KrotFrameType.Packet -> {
                            val packet = frame.payload
                            counters.krotDownlinkPackets.incrementAndGet()
                            counters.krotDownlinkBytes.addAndGet(packet.size.toLong())
                            deliver(packet, KrotPacketRouter.Path.KROT)
                        }

                        KrotFrameType.Ping -> writeFrameWithResume(KrotFrameType.Pong, ByteArray(0))
                        KrotFrameType.Pong -> Unit
                        KrotFrameType.Close -> {
                            if (!stopped.get() && !cancelled.get()) {
                                counters.losses.incrementAndGet()
                                FieldLog.event("krot_server_close")
                            }
                            reportFailure(IllegalStateException("KRot server closed the relay session"))
                            break
                        }

                        KrotFrameType.Resume,
                        // KrotSecureStream consumes negotiated KEY_UPDATE records before
                        // returning application frames. Keep this branch defensive.
                        KrotFrameType.KeyUpdate -> Unit
                    }
                }
            } catch (error: Throwable) {
                reportFailure(error)
            }
        }
    }

    private fun currentTransport(): KrotTransportSession = transport ?: resumeLock.withLock {
        transport ?: throw IOException("KRot transport is unavailable")
    }

    private fun writeFrameWithResume(type: KrotFrameType, payload: ByteArray, packetSession: Long = logicalSession) {
        val activeTransport = currentTransport()
        if (packetSession != logicalSession) {
            counters.writeDrop.incrementAndGet()
            return
        }
        try {
            activeTransport.secureStream.writeFrame(type, payload)
        } catch (error: Throwable) {
            if (stopped.get()) throw error
            if (!resumeTransport(activeTransport, error, downlink = false)) throw error
            val resumedTransport = transport ?: throw IOException("KRot resume did not attach a transport")
            // Never replay an old datagram into a different logical session.
            if (packetSession == logicalSession && resumedTransport.resumeAccepted) {
                resumedTransport.secureStream.writeFrame(type, payload)
            } else counters.writeDrop.incrementAndGet()
        }
    }

    fun networkChanged(online: Boolean) {
        link.signal()
        if (online || verifying || cancelled.get()) return
        val old = transport ?: return
        // Wake a read with no socket timeout if the last physical route vanished.
        // Leave the TUN and its rules alone. A quick Wi-Fi handover gets a grace period.
        scope.launch {
            delay(350)
            if (!stopped.get() && !cancelled.get() && old === transport && !isNetworkAvailable()) {
                try {
                    // Start recovery before closing the old channel. A local close
                    // may surface as an SSLException on the blocked reader.
                    val lost = java.net.SocketException("Physical network lost")
                    if (!resumeTransport(old, lost, downlink = true) && !cancelled.get()) reportFailure(lost)
                } catch (e: Exception) {
                    if (!cancelled.get()) reportFailure(e)
                }
            }
        }
    }

    private fun resumeTransport(
        failedTransport: KrotTransportSession,
        cause: Throwable,
        downlink: Boolean
    ): Boolean = resumeLock.withLock {
        if (stopped.get() || cancelled.get()) return false
        if (transport !== failedTransport) return transport != null
        // Never reinterpret protocol validation, authentication or revocation
        // failures as a dropped network. Admission has its own bounded checks.
        if (verifying || !isLinkError(cause)) return false
        val started = krotNowMs()
        val ticket = resumeTicket
        counters.losses.incrementAndGet()
        FieldLog.failure("krot_transport_loss", cause, "downlink" to downlink,
            "can_resume" to !ticket.isNullOrBlank(), "network" to isNetworkAvailable())
        transport = null
        failedTransport.close()
        recovering(true)
        val policy = KrotRecovery(::krotNowMs, { stopped.get() || cancelled.get() },
            isNetworkAvailable, link::waitFor)
        var result = "error"
        try {
            val opened = policy.restore(ticket, linkGeneration) { validTicket, index ->
                counters.resumeAttempts.incrementAndGet()
                openTransport(validTicket, index)
            } ?: run {
                result = if (cancelled.get() || stopped.get()) "cancelled" else "expired"
                return false
            }
            synchronized(lifecycle) {
                if (stopped.get() || cancelled.get()) {
                    opened.close()
                    result = "cancelled"
                    return false
                }
                // A server can successfully authenticate a new session even
                // when it can no longer resume the old one. Keep that session.
                resumeTicket = opened.resumeTicket.takeIf { it.isNotBlank() }
                    ?: ticket?.takeIf { opened.resumeAccepted }
                if (!opened.resumeAccepted) logicalSession++
                transport = opened
            }
            result = if (opened.resumeAccepted) "ok" else "fresh"
            if (opened.resumeAccepted) counters.resumeSuccesses.incrementAndGet()
            recovering(false)
            true
        } finally {
            FieldLog.event("krot_resume", "result" to result, "attempts" to policy.attempts,
                "waited_network" to policy.waitedForNetwork, "duration_ms" to (krotNowMs() - started))
        }
    }

    private fun openTransport(resumeTicket: String?, attempt: Int, tlsTimeoutMs: Int = 15_000): KrotTransportSession {
        val trace = KrotTransportTrace(attempt)
        var tlsStarted = false
        var tlsComplete = false
        try {
            val rawSocket = KrotTcpConnect.open(
                InetSocketAddress(spec.server.host, spec.server.port), attempt > 0, cancelled::get,
                { pendingSocket = it }, protectSocket, onRetry = trace::tcpRetry
            )
            trace.tcpReady()
            check(!cancelled.get())
            tlsStarted = true
            val opened = KrotProtocol.open(rawSocket, spec, resumeTicket, log, {
                tlsComplete = true
                trace.tlsReady()
            }, tlsTimeoutMs)
            if (cancelled.get() || stopped.get()) {
                opened.close()
                error("KRot cancelled")
            }
            trace.finish(null, false)
            return opened
        } catch (error: Throwable) {
            runCatching { pendingSocket?.close() }
            trace.finish(error, cancelled.get())
            if (tlsStarted && !tlsComplete && error is SocketTimeoutException) throw KrotTlsTimeout(error)
            throw error
        } finally {
            pendingSocket = null
        }
    }

    private fun startCounterLogger() {
        scope.launch {
            while (isActive && !stopped.get()) {
                delay(COUNTER_LOG_INTERVAL_MS)
                if (!stopped.get()) logCounters(stop = false)
            }
        }
    }

    private fun logCounters(stop: Boolean) {
        val fields = counters.snapshot(stop) ?: return
        FieldLog.event("krot_traffic", *fields)
        if (!stop) return
        log(
            "KRot data-plane counters: " +
                "tun_read_packets=${counters.tunReadPackets.get()} " +
                "tun_read_bytes=${counters.tunReadBytes.get()} " +
                "krot_uplink_packets=${counters.krotUplinkPackets.get()} " +
                "krot_uplink_bytes=${counters.krotUplinkBytes.get()} " +
                "krot_downlink_packets=${counters.krotDownlinkPackets.get()} " +
                "krot_downlink_bytes=${counters.krotDownlinkBytes.get()} " +
                "tun_write_packets=${counters.tunWritePackets.get()} " +
                "tun_write_bytes=${counters.tunWriteBytes.get()} " +
                "dropped_ipv6_packets=${counters.droppedIpv6Packets.get()} " +
                "resume_attempts=${counters.resumeAttempts.get()} " +
                "resume_successes=${counters.resumeSuccesses.get()} " +
                "local_dns=${counters.localDns.get()} direct_up=${counters.directUp.get()} direct_down=${counters.directDown.get()}"
        )
    }

    private fun reportFailure(error: Throwable) {
        if (stopped.get()) return
        if (failureReported.compareAndSet(false, true)) {
            if (!cancelled.get()) FieldLog.failure("krot_plane_error", error, "probe" to verifying)
            onFailure(error)
        }
    }

    private companion object {
        const val MAX_PACKET_SIZE: Int = 65_535
        const val COUNTER_LOG_INTERVAL_MS: Long = 60_000
    }
}

/** Retry only TCP SYN timeouts. Neither TLS nor authentication belongs inside
 * this loop. Resume already owns its retry policy. */
internal object KrotTcpConnect {
    fun open(
        address: InetSocketAddress,
        resume: Boolean,
        cancelled: () -> Boolean,
        pending: (Socket?) -> Unit,
        protect: (Socket) -> Boolean,
        socketFactory: () -> Socket = { Socket() },
        clock: () -> Long = { System.nanoTime() / 1_000_000L },
        onRetry: () -> Unit = {}
    ): Socket {
        val deadline = clock() + 12_000L
        repeat(if (resume) 1 else 2) { attempt ->
            val socket = socketFactory()
            pending(socket)
            try {
                check(!cancelled())
                socket.bind(null)
                check(protect(socket)) { "KRot socket protection failed" }
                socket.tcpNoDelay = true
                val remaining = deadline - clock()
                if (remaining <= 0) throw SocketTimeoutException()
                val timeout = if (resume) remaining else minOf(remaining, 6_000L)
                try {
                    socket.connect(address, timeout.toInt())
                    return socket
                } catch (error: SocketTimeoutException) {
                    if (resume || attempt != 0 || cancelled() || clock() >= deadline) throw error
                    onRetry()
                }
            } catch (error: Throwable) {
                runCatching { socket.close() }
                pending(null)
                throw error
            }
            runCatching { socket.close() }
            pending(null)
        }
        throw SocketTimeoutException()
    }
}

private object KrotPacketTrace {
    fun version(packet: ByteArray): Int =
        if (packet.isEmpty()) -1 else (packet[0].toInt() ushr 4) and 0x0f

    fun isRoutableDestination(packet: ByteArray, broadcast: Int): Boolean {
        if (packet.size < 20 || version(packet) != 4) return false
        val a = packet[16].toInt() and 0xff
        val b = packet[17].toInt() and 0xff
        val c = packet[18].toInt() and 0xff
        val d = packet[19].toInt() and 0xff
        if (a >= 224) return false
        return ((a shl 24) or (b shl 16) or (c shl 8) or d) != broadcast
    }

    fun repairIpv4Checksums(packet: ByteArray) {
        if (version(packet) != 4 || packet.size < 20) return

        val headerLen = (packet[0].toInt() and 0x0f) * 4
        if (headerLen < 20 || packet.size < headerLen) return

        val totalLen = readU16(packet, 2)
        if (totalLen < headerLen || totalLen > packet.size) return

        val fragment = readU16(packet, 6)
        fixIpv4HeaderChecksum(packet, headerLen)
        if ((fragment and 0x3fff) != 0) return

        val transportLen = totalLen - headerLen
        if (transportLen <= 0) return

        when (packet[9].toInt() and 0xff) {
            1 -> {
                if (transportLen >= 4) {
                    packet[headerLen + 2] = 0
                    packet[headerLen + 3] = 0
                    writeChecksum(packet, headerLen + 2, computeChecksum(packet, headerLen, transportLen))
                }
            }

            6 -> {
                if (transportLen >= 20) {
                    packet[headerLen + 16] = 0
                    packet[headerLen + 17] = 0
                    writeChecksum(packet, headerLen + 16, computeTcpUdpChecksum(packet, headerLen, transportLen))
                }
            }

            17 -> {
                if (transportLen >= 8) {
                    packet[headerLen + 6] = 0
                    packet[headerLen + 7] = 0
                    var checksum = computeTcpUdpChecksum(packet, headerLen, transportLen)
                    if (checksum == 0) checksum = 0xffff
                    writeChecksum(packet, headerLen + 6, checksum)
                }
            }
        }
    }

    private fun fixIpv4HeaderChecksum(packet: ByteArray, headerLen: Int) {
        packet[10] = 0
        packet[11] = 0
        writeChecksum(packet, 10, computeChecksum(packet, 0, headerLen))
    }

    private fun computeTcpUdpChecksum(packet: ByteArray, headerLen: Int, transportLen: Int): Int {
        var sum = 0
        sum = addWord(sum, packet, 12)
        sum = addWord(sum, packet, 14)
        sum = addWord(sum, packet, 16)
        sum = addWord(sum, packet, 18)
        sum += packet[9].toInt() and 0xff
        sum += transportLen
        sum = addSpan(sum, packet, headerLen, transportLen)
        return foldChecksum(sum)
    }

    private fun computeChecksum(packet: ByteArray, offset: Int, len: Int): Int =
        foldChecksum(addSpan(0, packet, offset, len))

    private fun addSpan(initial: Int, packet: ByteArray, offset: Int, len: Int): Int {
        var sum = initial
        var index = offset
        val end = offset + len
        while (index + 1 < end) {
            sum += readU16(packet, index)
            index += 2
        }
        if (index < end) {
            sum += (packet[index].toInt() and 0xff) shl 8
        }
        return sum
    }

    private fun addWord(sum: Int, packet: ByteArray, offset: Int): Int =
        sum + readU16(packet, offset)

    private fun foldChecksum(value: Int): Int {
        var sum = value
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xffff) + (sum ushr 16)
        }
        return sum.inv() and 0xffff
    }

    private fun writeChecksum(packet: ByteArray, offset: Int, checksum: Int) {
        packet[offset] = ((checksum ushr 8) and 0xff).toByte()
        packet[offset + 1] = (checksum and 0xff).toByte()
    }

    private fun readU16(packet: ByteArray, offset: Int): Int =
        ((packet[offset].toInt() and 0xff) shl 8) or (packet[offset + 1].toInt() and 0xff)
}
