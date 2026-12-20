package com.privatevpn.app.core.backend.krot

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

class KrotTransportSession(
    private val rawSocket: Socket,
    private val tlsSocket: SSLSocket,
    val secureStream: KrotSecureStream,
    val resumeTicket: String,
    val resumeAccepted: Boolean,
    val secureOptions: KrotSecureOptions
) : Closeable {
    override fun close() {
        // Abort any blocked TLS writes before trying to flush or notify shutdown.
        runCatching { rawSocket.close() }
        runCatching { tlsSocket.close() }
        runCatching { secureStream.close() }
    }
}

object KrotProtocol {
    private val secureRandom = SecureRandom()
    private val coverTemplates = listOf(
        CoverTemplate("/assets/", ".bin", "application/octet-stream", "*/*", "no-cache"),
        CoverTemplate("/api/v1/collect/", "", "application/octet-stream", "application/octet-stream,*/*;q=0.8", "no-store"),
        CoverTemplate("/edge/beacon/", "", "application/x-protobuf", "*/*", "no-store"),
        CoverTemplate("/sync/", "/events", "application/octet-stream", "*/*", "max-age=0"),
        CoverTemplate("/cdn/assets/", "/payload", "application/octet-stream", "*/*", "no-cache")
    )
    private val coverUserAgents = listOf(
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/125.0 Safari/537.36",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36",
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/125.0 Safari/537.36"
    )

    fun open(
        rawSocket: Socket,
        spec: KrotConnectionSpec,
        resumeTicket: String? = null,
        log: (String) -> Unit = {},
        onTlsReady: () -> Unit = {},
        tlsTimeoutMs: Int = HANDSHAKE_TIMEOUT_MS
    ): KrotTransportSession {
        val tlsName = spec.server.tlsName.ifBlank { spec.server.host }
        val tlsSocket = (SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(rawSocket, tlsName, spec.server.port, true) as SSLSocket
        tlsSocket.useClientMode = true
        tlsSocket.soTimeout = tlsTimeoutMs.coerceIn(1, HANDSHAKE_TIMEOUT_MS)
        tlsSocket.sslParameters = tlsSocket.sslParameters.withSni(tlsName)
        tlsSocket.startHandshake()
        tlsSocket.soTimeout = HANDSHAKE_TIMEOUT_MS
        onTlsReady()
        log("KRot TLS cover established")

        val keyPairGenerator = KeyPairGenerator.getInstance("EC")
        keyPairGenerator.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        val keyPair = keyPairGenerator.generateKeyPair()
        val clientPublic = keyPair.public.encoded
        val clientNonce = randomBytes(16)
        val hello = buildClientHello(spec, clientNonce, clientPublic, resumeTicket)

        val template = coverTemplates[secureRandom.nextInt(coverTemplates.size)]
        val coverPath = template.prefix + randomBytes(8).toHexLower() + template.suffix
        val header = buildString {
            append("POST ").append(coverPath).append(" HTTP/1.1\r\n")
            append("Host: ").append(spec.server.coverHost.ifBlank { tlsName }).append("\r\n")
            append("Connection: keep-alive\r\n")
            append("Cache-Control: ").append(template.cacheControl).append("\r\n")
            append("User-Agent: ").append(coverUserAgents[secureRandom.nextInt(coverUserAgents.size)]).append("\r\n")
            append("Accept: ").append(template.accept).append("\r\n")
            append("Accept-Language: en-US,en;q=0.9\r\n")
            append("Content-Type: ").append(template.contentType).append("\r\n")
            append("X-Request-ID: ").append(randomBytes(8).toHexLower()).append("\r\n")
            append("Content-Length: ").append(hello.size).append("\r\n")
            append("\r\n")
        }

        val output = tlsSocket.outputStream
        if (secureRandom.nextBoolean()) {
            output.write(header.toByteArray(StandardCharsets.US_ASCII))
            output.write(hello)
        } else {
            output.write(header.toByteArray(StandardCharsets.US_ASCII) + hello)
        }
        output.flush()
        log("KRot hidden bootstrap sent through HTTP cover")

        val response = readHttpResponse(tlsSocket.inputStream)
        require(response.header.startsWith("HTTP/1.1 200") || response.header.startsWith("HTTP/1.0 200")) {
            "KRot cover response was not HTTP 200"
        }
        val parsed = parseServerHello(response.body, spec, clientNonce)
        val serverCapabilities = parseServerCapabilities(parsed.capabilities)

        val serverPublic = KeyFactory.getInstance("EC")
            .generatePublic(X509EncodedKeySpec(parsed.publicKey))
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keyPair.private)
        agreement.doPhase(serverPublic, true)
        val rawShared = agreement.generateSecret()
        val dotNetShared = sha256(rawShared)

        tlsSocket.soTimeout = 0
        val secure = KrotSecureStream.createClient(
            input = tlsSocket.inputStream,
            output = output,
            shared = dotNetShared,
            credentialKey = spec.credentials.credentialKey,
            clientNonce = clientNonce,
            serverNonce = parsed.nonce,
            options = serverCapabilities.secureOptions
        )
        log("KRot hidden auth accepted; encrypted record layer ready")
        return KrotTransportSession(
            rawSocket = rawSocket,
            tlsSocket = tlsSocket,
            secureStream = secure,
            resumeTicket = serverCapabilities.ticket,
            resumeAccepted = serverCapabilities.accepted,
            secureOptions = serverCapabilities.secureOptions
        )
    }

    private fun SSLParameters.withSni(host: String): SSLParameters {
        serverNames = listOf(SNIHostName(host))
        endpointIdentificationAlgorithm = "HTTPS"
        return this
    }

    private fun buildClientHello(
        spec: KrotConnectionSpec,
        nonce: ByteArray,
        publicKey: ByteArray,
        resumeTicket: String?
    ): ByteArray {
        val capabilities = buildCapabilityJson(spec, resumeTicket).toByteArray(StandardCharsets.UTF_8)
        val prefix = ByteArrayOutputStream().use { ms ->
            ms.write(nonce)
            ms.write(credentialTag(spec, nonce))
            ms.write(u16(publicKey.size))
            ms.write(publicKey)
            ms.write(u16(capabilities.size))
            ms.write(capabilities)
            ms.toByteArray()
        }
        return ByteArrayOutputStream().use { ms ->
            ms.write(prefix)
            ms.write(hmac(spec.credentialKeyBytes(), withLabel("nvp1 client hello", prefix)))
            ms.toByteArray()
        }
    }

    private fun parseServerHello(data: ByteArray, spec: KrotConnectionSpec, clientNonce: ByteArray): ParsedServerHello {
        require(data.size >= 16 + 2 + 2 + 32) { "KRot server hello is too short" }

        var offset = 0
        fun read(len: Int, label: String): ByteArray {
            require(offset + len <= data.size) { "Bad $label length" }
            return data.copyOfRange(offset, offset + len).also { offset += len }
        }
        fun readVariable(maxLength: Int, label: String): ByteArray {
            val lengthBytes = read(2, "$label length")
            val length = u16(lengthBytes, 0)
            require(length <= maxLength) { "$label is too large" }
            return read(length, label)
        }

        val nonce = read(16, "server nonce")
        val publicKey = readVariable(4096, "server public key")
        val capabilities = readVariable(8192, "server capabilities")
        val prefix = data.copyOfRange(0, offset)
        val mac = read(32, "server hello mac")
        val expected = hmac(
            spec.credentialKeyBytes(),
            withLabel("nvp1 server hello", clientNonce, prefix)
        )
        require(MessageDigest.isEqual(expected, mac)) { "Bad KRot server hello MAC" }
        require(offset == data.size) { "KRot server hello has trailing bytes" }
        return ParsedServerHello(nonce = nonce, publicKey = publicKey, capabilities = capabilities)
    }

    private fun credentialTag(spec: KrotConnectionSpec, nonce: ByteArray): ByteArray =
        hmac(
            spec.credentialKeyBytes(),
            withLabel(
                "nvp1 credential tag",
                spec.credentials.credentialId.toByteArray(StandardCharsets.UTF_8),
                nonce
            )
        ).copyOfRange(0, 16)

    private fun buildCapabilityJson(spec: KrotConnectionSpec, resumeTicket: String?): String =
        JSONObject()
            .put("transport_profile", spec.transportProfile)
            .put("relay", JSONArray().put("packet_v1"))
            .put(
                "commands",
                JSONArray()
                    .put("packet")
                    .put("ping")
                    .put("pong")
                    .put("close")
                    .put("resume")
                    .put("key_update")
            )
            .put("compliance", "NVP-1D")
            .put("session_resume_v1", true)
            .put("resume_ticket", resumeTicket.orEmpty())
            .put("bootstrap_ts_unix", System.currentTimeMillis() / 1_000L)
            .put("key_update_v1", true)
            .put("shape_padding_v1", true)
            .toString()

    private fun parseServerCapabilities(capabilities: ByteArray): KrotServerCapabilities = runCatching {
        val root = JSONObject(String(capabilities, StandardCharsets.UTF_8))
        KrotServerCapabilities(
            ticket = root.optString("resume_ticket").trim(),
            accepted = root.optBoolean("resume_accepted", false),
            secureOptions = KrotSecureOptions(
                keyUpdateEnabled = root.optBoolean("key_update_v1", false),
                paddingEnabled = root.optBoolean("shape_padding_v1", false),
                paddingMinBytes = root.optInt("frame_padding_min_bytes", 0),
                paddingMaxBytes = root.optInt("frame_padding_max_bytes", 0),
                keyUpdateMinPackets = root.optInt("key_update_min_packets", 128),
                keyUpdateMaxPackets = root.optInt("key_update_max_packets", 384),
                keyUpdateMinBytes = root.optLong("key_update_min_bytes", 256 * 1024L),
                keyUpdateMaxBytes = root.optLong("key_update_max_bytes", 2 * 1024 * 1024L),
                keyUpdateMinSeconds = root.optInt("key_update_min_seconds", 180),
                keyUpdateMaxSeconds = root.optInt("key_update_max_seconds", 600)
            ).normalize()
        )
    }.getOrDefault(KrotServerCapabilities())

    private fun readHttpResponse(input: InputStream): HttpResponse {
        val headerBytes = ArrayList<Byte>(512)
        while (true) {
            val next = input.read()
            if (next < 0) throw EOFException("KRot HTTP cover response ended before headers")
            headerBytes += next.toByte()
            val n = headerBytes.size
            if (
                n >= 4 &&
                headerBytes[n - 4] == '\r'.code.toByte() &&
                headerBytes[n - 3] == '\n'.code.toByte() &&
                headerBytes[n - 2] == '\r'.code.toByte() &&
                headerBytes[n - 1] == '\n'.code.toByte()
            ) {
                break
            }
            require(n <= 8192) { "KRot HTTP cover response header too large" }
        }

        val header = String(headerBytes.toByteArray(), StandardCharsets.US_ASCII)
        val contentLength = header.lineSequence()
            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
            ?.substringAfter(':')
            ?.trim()
            ?.toIntOrNull()
            ?: throw IllegalStateException("KRot HTTP cover response has no Content-Length")
        require(contentLength in 1..65535) { "KRot HTTP cover response body length is invalid" }
        return HttpResponse(header = header, body = readExact(input, contentLength))
    }

    private fun randomBytes(len: Int): ByteArray = ByteArray(len).also(secureRandom::nextBytes)

    private data class HttpResponse(val header: String, val body: ByteArray)
    private data class CoverTemplate(
        val prefix: String,
        val suffix: String,
        val contentType: String,
        val accept: String,
        val cacheControl: String
    )
    private data class ParsedServerHello(
        val nonce: ByteArray,
        val publicKey: ByteArray,
        val capabilities: ByteArray
    )

    private data class KrotServerCapabilities(
        val ticket: String = "",
        val accepted: Boolean = false,
        val secureOptions: KrotSecureOptions = KrotSecureOptions.Disabled
    )

    private const val HANDSHAKE_TIMEOUT_MS = 15_000
}

enum class KrotFrameType(val code: Int) {
    Packet(1),
    Ping(2),
    Pong(3),
    Close(4),
    Resume(5),
    KeyUpdate(6);

    companion object {
        fun fromCode(code: Int): KrotFrameType? = entries.firstOrNull { it.code == code }
    }
}

data class KrotFrame(
    val type: KrotFrameType,
    val payload: ByteArray
)

data class KrotSecureOptions(
    val keyUpdateEnabled: Boolean,
    val paddingEnabled: Boolean,
    val paddingMinBytes: Int,
    val paddingMaxBytes: Int,
    val keyUpdateMinPackets: Int,
    val keyUpdateMaxPackets: Int,
    val keyUpdateMinBytes: Long,
    val keyUpdateMaxBytes: Long,
    val keyUpdateMinSeconds: Int,
    val keyUpdateMaxSeconds: Int
) {
    fun normalize(): KrotSecureOptions {
        val paddingMin = paddingMinBytes.coerceIn(0, 512)
        val paddingMax = paddingMaxBytes.coerceAtLeast(paddingMin).coerceAtMost(512)
        val packetMin = keyUpdateMinPackets.coerceIn(8, 1_000_000)
        val packetMax = keyUpdateMaxPackets.coerceAtLeast(packetMin).coerceAtMost(1_000_000)
        val byteMin = keyUpdateMinBytes.coerceIn(4_096L, 1L shl 34)
        val byteMax = keyUpdateMaxBytes.coerceAtLeast(byteMin).coerceAtMost(1L shl 34)
        val secondsMin = keyUpdateMinSeconds.coerceIn(30, 86_400)
        val secondsMax = keyUpdateMaxSeconds.coerceAtLeast(secondsMin).coerceAtMost(86_400)
        return copy(
            paddingMinBytes = paddingMin,
            paddingMaxBytes = paddingMax,
            keyUpdateMinPackets = packetMin,
            keyUpdateMaxPackets = packetMax,
            keyUpdateMinBytes = byteMin,
            keyUpdateMaxBytes = byteMax,
            keyUpdateMinSeconds = secondsMin,
            keyUpdateMaxSeconds = secondsMax
        )
    }

    companion object {
        val Disabled = KrotSecureOptions(
            keyUpdateEnabled = false,
            paddingEnabled = false,
            paddingMinBytes = 0,
            paddingMaxBytes = 0,
            keyUpdateMinPackets = 128,
            keyUpdateMaxPackets = 384,
            keyUpdateMinBytes = 256 * 1024L,
            keyUpdateMaxBytes = 2 * 1024 * 1024L,
            keyUpdateMinSeconds = 180,
            keyUpdateMaxSeconds = 600
        )
    }
}

class KrotSecureStream(
    private val input: InputStream,
    private val output: OutputStream,
    private val seed: ByteArray,
    private val sendInfo: String,
    private val recvInfo: String,
    options: KrotSecureOptions
) : Closeable {
    private val options = options.normalize()
    private var sendKey = deriveTrafficKey(sendInfo, 0)
    private var recvKey = deriveTrafficKey(recvInfo, 0)
    private var sendSeq: Long = 0L
    private var recvSeq: Long = 0L
    private var sendEpoch: Int = 0
    private var recvEpoch: Int = 0
    private var sentFramesSinceKeyUpdate = 0
    private var sentBytesSinceKeyUpdate = 0L
    private var nextKeyUpdateFrames = Int.MAX_VALUE
    private var nextKeyUpdateBytes = Long.MAX_VALUE
    private var nextKeyUpdateAtMs = Long.MAX_VALUE
    private val writeLock = Any()
    private val entropy = SecureRandom()

    init {
        scheduleNextKeyUpdate()
    }

    fun writeFrame(type: KrotFrameType, payload: ByteArray) {
        require(payload.size <= 65535) { "KRot frame is too large" }
        synchronized(writeLock) {
            if (type != KrotFrameType.KeyUpdate && shouldSendKeyUpdate()) {
                writeKeyUpdateLocked()
            }
            writeFrameLocked(type, payload, allowPadding = type != KrotFrameType.KeyUpdate)
            if (type != KrotFrameType.KeyUpdate) {
                sentFramesSinceKeyUpdate += 1
                sentBytesSinceKeyUpdate += payload.size.toLong()
            }
        }
    }

    fun readFrame(): KrotFrame {
        while (true) {
            val frame = readOneFrame()
            if (frame.type != KrotFrameType.KeyUpdate) return frame
            require(options.keyUpdateEnabled) { "Unexpected KRot key update frame" }
            require(frame.payload.size == 4) { "Bad KRot key update frame" }
            val nextEpoch = readU32(frame.payload, 0)
            require(nextEpoch == recvEpoch + 1) { "Unexpected KRot key update epoch" }
            advanceRecvEpoch(nextEpoch)
        }
    }

    private fun readOneFrame(): KrotFrame {
        val lenBuf = readExact(input, 4)
        val len = readU32(lenBuf, 0)
        val maxLength = 5 + 65535 + (if (options.paddingEnabled) options.paddingMaxBytes else 0) + 16
        require(len in 21..maxLength) { "Bad KRot encrypted record length" }
        val encrypted = readExact(input, len)
        val seq = recvSeq++
        val plain = decrypt(recvKey, recvEpoch, seq, encrypted)
        require(plain.size >= 5) { "Bad KRot frame length" }
        val type = KrotFrameType.fromCode(plain[0].toInt() and 0xff)
            ?: throw IllegalStateException("Unknown KRot frame type ${plain[0].toInt() and 0xff}")
        val payloadLen = readU32(plain, 1)
        require(payloadLen <= plain.size - 5) { "Bad KRot payload length" }
        val paddingLen = plain.size - 5 - payloadLen
        require(paddingLen == 0 || (options.paddingEnabled && paddingLen <= options.paddingMaxBytes)) {
            "Unexpected KRot frame padding"
        }
        return KrotFrame(type = type, payload = plain.copyOfRange(5, 5 + payloadLen))
    }

    private fun writeFrameLocked(type: KrotFrameType, payload: ByteArray, allowPadding: Boolean) {
        val paddingLength = if (allowPadding) choosePaddingLength(type, payload.size) else 0
        val plain = ByteArray(1 + 4 + payload.size + paddingLength)
        plain[0] = type.code.toByte()
        writeU32(plain, 1, payload.size.toLong())
        payload.copyInto(plain, destinationOffset = 5)
        if (paddingLength > 0) {
            val padding = ByteArray(paddingLength).also { entropy.nextBytes(it) }
            padding.copyInto(plain, destinationOffset = 5 + payload.size)
        }
        val seq = sendSeq++
        val encrypted = encrypt(sendKey, sendEpoch, seq, plain)
        val len = ByteArray(4)
        writeU32(len, 0, encrypted.size.toLong())
        // Hand the complete record to TLS in one write instead of a separate four-byte record.
        output.write(len + encrypted)
        output.flush()
    }

    private fun writeKeyUpdateLocked() {
        val nextEpoch = sendEpoch + 1
        val payload = ByteArray(4)
        writeU32(payload, 0, nextEpoch.toLong())
        writeFrameLocked(KrotFrameType.KeyUpdate, payload, allowPadding = false)
        advanceSendEpoch(nextEpoch)
    }

    private fun shouldSendKeyUpdate(): Boolean = options.keyUpdateEnabled && (
        sentFramesSinceKeyUpdate >= nextKeyUpdateFrames ||
            sentBytesSinceKeyUpdate >= nextKeyUpdateBytes ||
            System.currentTimeMillis() >= nextKeyUpdateAtMs
        )

    private fun choosePaddingLength(type: KrotFrameType, payloadLength: Int): Int {
        if (!options.paddingEnabled || options.paddingMaxBytes <= 0 || type == KrotFrameType.Close) return 0
        val minimum = if (payloadLength <= 96) {
            maxOf(options.paddingMinBytes, minOf(options.paddingMaxBytes, 16))
        } else {
            options.paddingMinBytes
        }
        return randomInt(minimum, options.paddingMaxBytes)
    }

    private fun advanceSendEpoch(nextEpoch: Int) {
        sendKey = deriveTrafficKey(sendInfo, nextEpoch)
        sendEpoch = nextEpoch
        sendSeq = 0L
        sentFramesSinceKeyUpdate = 0
        sentBytesSinceKeyUpdate = 0L
        scheduleNextKeyUpdate()
    }

    private fun advanceRecvEpoch(nextEpoch: Int) {
        recvKey = deriveTrafficKey(recvInfo, nextEpoch)
        recvEpoch = nextEpoch
        recvSeq = 0L
    }

    private fun scheduleNextKeyUpdate() {
        if (!options.keyUpdateEnabled) return
        nextKeyUpdateFrames = randomInt(options.keyUpdateMinPackets, options.keyUpdateMaxPackets)
        nextKeyUpdateBytes = randomLong(options.keyUpdateMinBytes, options.keyUpdateMaxBytes)
        nextKeyUpdateAtMs = System.currentTimeMillis() + randomLong(
            options.keyUpdateMinSeconds * 1_000L,
            options.keyUpdateMaxSeconds * 1_000L
        )
    }

    private fun randomInt(min: Int, max: Int): Int =
        if (max <= min) min else entropy.nextInt(max - min + 1) + min

    private fun randomLong(min: Long, max: Long): Long {
        if (max <= min) return min
        val range = max - min + 1
        var candidate: Long
        do {
            candidate = entropy.nextLong().ushr(1)
        } while (candidate >= Long.MAX_VALUE - (Long.MAX_VALUE % range))
        return min + candidate % range
    }

    private fun deriveTrafficKey(info: String, epoch: Int): ByteArray =
        hkdf(seed, "$info epoch $epoch", 32)

    override fun close() {
        runCatching { output.flush() }
    }

    companion object {
        fun createClient(
            input: InputStream,
            output: OutputStream,
            shared: ByteArray,
            credentialKey: String,
            clientNonce: ByteArray,
            serverNonce: ByteArray,
            options: KrotSecureOptions
        ): KrotSecureStream {
            val seed = buildSeed(shared, credentialKey, clientNonce, serverNonce)
            return KrotSecureStream(
                input = input,
                output = output,
                seed = seed,
                sendInfo = "nvp1 c2s",
                recvInfo = "nvp1 s2c",
                options = options
            )
        }

        private fun buildSeed(
            shared: ByteArray,
            credentialKey: String,
            clientNonce: ByteArray,
            serverNonce: ByteArray
        ): ByteArray {
            val keyBytes = Base64.getDecoder().decode(credentialKey.trim())
            return sha256(shared + keyBytes + clientNonce + serverNonce)
        }

        private fun hkdf(ikm: ByteArray, info: String, len: Int): ByteArray {
            val prk = hmac(ByteArray(32), ikm)
            val okm = ByteArray(len)
            var previous = ByteArray(0)
            var written = 0
            var counter = 1
            while (written < len) {
                previous = hmac(prk, previous + info.toByteArray(StandardCharsets.US_ASCII) + byteArrayOf(counter.toByte()))
                val take = minOf(previous.size, len - written)
                previous.copyInto(okm, destinationOffset = written, endIndex = take)
                written += take
                counter += 1
            }
            return okm
        }
    }
}

private fun encrypt(key: ByteArray, epoch: Int, seq: Long, plain: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce(epoch, seq)))
    cipher.updateAAD(associatedData(epoch, seq))
    return cipher.doFinal(plain)
}

private fun decrypt(key: ByteArray, epoch: Int, seq: Long, encrypted: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce(epoch, seq)))
    cipher.updateAAD(associatedData(epoch, seq))
    return cipher.doFinal(encrypted)
}

private fun withLabel(label: String, vararg parts: ByteArray): ByteArray =
    ByteArrayOutputStream().use { ms ->
        ms.write(label.toByteArray(StandardCharsets.US_ASCII))
        ms.write(0)
        parts.forEach(ms::write)
        ms.toByteArray()
    }

private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

private fun sha256(value: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(value)

private fun nonce(epoch: Int, seq: Long): ByteArray = ByteArray(12).also {
    writeU32(it, 0, epoch.toLong())
    writeU64(it, 4, seq)
}

private fun associatedData(epoch: Int, seq: Long): ByteArray = ByteArray(12).also {
    writeU32(it, 0, epoch.toLong())
    writeU64(it, 4, seq)
}

private fun readExact(input: InputStream, len: Int): ByteArray {
    val buf = ByteArray(len)
    var offset = 0
    while (offset < len) {
        val read = input.read(buf, offset, len - offset)
        if (read < 0) throw EOFException("Unexpected end of KRot stream")
        offset += read
    }
    return buf
}

private fun writeU16(value: Int): ByteArray = u16(value)

private fun u16(value: Int): ByteArray =
    byteArrayOf(((value ushr 8) and 0xff).toByte(), (value and 0xff).toByte())

private fun u16(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

private fun readU32(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xff) shl 24) or
        ((bytes[offset + 1].toInt() and 0xff) shl 16) or
        ((bytes[offset + 2].toInt() and 0xff) shl 8) or
        (bytes[offset + 3].toInt() and 0xff)

private fun writeU32(bytes: ByteArray, offset: Int, value: Long) {
    bytes[offset] = ((value ushr 24) and 0xff).toByte()
    bytes[offset + 1] = ((value ushr 16) and 0xff).toByte()
    bytes[offset + 2] = ((value ushr 8) and 0xff).toByte()
    bytes[offset + 3] = (value and 0xff).toByte()
}

private fun writeU64(bytes: ByteArray, offset: Int, value: Long) {
    for (index in 0 until 8) {
        bytes[offset + index] = ((value ushr (56 - index * 8)) and 0xff).toByte()
    }
}

private fun ByteArray.toHexLower(): String = joinToString(separator = "") { byte ->
    (byte.toInt() and 0xff).toString(16).padStart(2, '0')
}
