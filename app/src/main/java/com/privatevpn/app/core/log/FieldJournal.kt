package com.privatevpn.app.core.log

import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.io.Closeable
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/** All mutations run on one writer thread. Never persist free-form log output. */
internal class FieldJournal(
    private val dir: File,
    private val segmentSize: Int = SEGMENT_BYTES,
    private val segments: Int = MAX_SEGMENTS,
    private val days: Int = RETENTION_DAYS,
    private val legacyDir: File? = null
) {
    private val fileName = Regex("""(\d{4}-\d{2}-\d{2})-([0-9]{10})\.jsonl""")
    private val timestampField = Regex(""""ts"\s*:\s*"([^"]{20,32})"""")
    private var day: LocalDate? = null
    private var file: File? = null
    private val retentionMillis = days * 86_400_000L
    private var nextExpiryAt = Long.MAX_VALUE

    private fun files(folder: File = dir) = folder.listFiles()?.filter {
        it.isFile && fileName.matches(it.name) && !java.nio.file.Files.isSymbolicLink(it.toPath())
    }?.sortedBy { it.name }.orEmpty()

    // Segments are private, chronological and immutable on the cutoff date.
    // Read the tail only on rotation, never walk every old event per new row.
    private val lastTimestamps = mutableMapOf<File, Long?>()

    private fun timestamp(line: String): Long? {
        val raw = timestampField.find(line)?.groupValues?.get(1) ?: return null
        return runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
    }

    private fun lastTimestamp(f: File): Long? {
        if (f in lastTimestamps) return lastTimestamps[f]
        val result = RandomAccessFile(f, "r").use { src ->
            val length = src.length()
            val block = ByteArray(minOf(8192L, length).toInt())
            src.seek(length - block.size)
            src.readFully(block)
            timestamp(String(block, Charsets.UTF_8).trimEnd().substringAfterLast('\n'))
        }
        lastTimestamps[f] = result
        return result
    }

    /** At export, strip any expired prefix of the partial date atomically.
     * Earlier exports keep their original, independent input descriptors. */
    private fun trimBoundary(f: File, cutoff: Long) {
        val temp = File(f.parentFile, f.name + ".pending")
        try {
            f.bufferedReader().use { reader ->
                val first = reader.readLine() ?: return
                if ((timestamp(first) ?: Long.MIN_VALUE) >= cutoff) return
                temp.bufferedWriter().use { writer ->
                    reader.forEachLine { row ->
                        if ((timestamp(row) ?: Long.MIN_VALUE) >= cutoff) {
                            writer.append(row).append('\n')
                        }
                    }
                }
            }
            if (temp.length() == 0L) check(f.delete())
            else java.nio.file.Files.move(temp.toPath(), f.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            lastTimestamps.remove(f)
        } finally {
            if (temp.isFile) temp.delete()
        }
    }

    private fun recentFiles(folder: File, at: Long, date: LocalDate, exporting: Boolean): List<File> {
        val first = date.minusDays(days.toLong()).toString()
        val today = date.toString()
        val cutoff = at - retentionMillis
        return files(folder).filter { f ->
            val label = f.name.take(10)
            when {
                label !in first..today -> check(f.delete())
                label == first -> {
                    val last = lastTimestamp(f)
                    if (last != null && last < cutoff) check(f.delete())
                    else {
                        if (exporting || last == null) trimBoundary(f, cutoff)
                        if (last != null) nextExpiryAt = minOf(nextExpiryAt, last + retentionMillis + 1)
                    }
                }
            }
            if (f.exists()) true else {
                lastTimestamps.remove(f)
                false
            }
        }
    }

    // Earlier test builds used an independent location with a larger quota.
    // Retain unexpired legacy files while there is space. Never export them.
    private fun trimLegacy(at: Long, date: LocalDate, remaining: Long, exporting: Boolean) {
        val folder = legacyDir ?: return
        if (!folder.isDirectory || java.nio.file.Files.isSymbolicLink(folder.toPath())) return
        var budget = remaining
        for (f in recentFiles(folder, at, date, exporting).asReversed()) {
            val size = f.length()
            if (size > budget) {
                check(f.delete())
                lastTimestamps.remove(f)
            } else {
                budget -= size
            }
        }
    }

    private fun rotate(at: Long, date: LocalDate, bytes: Int): File {
        check(dir.isDirectory || dir.mkdirs())
        nextExpiryAt = Long.MAX_VALUE
        val today = date.toString()
        val kept = recentFiles(dir, at, date, exporting = bytes == 0).toMutableList()
        // A single global ring lets busy days use the space from quieter days.
        val tail = kept.lastOrNull()?.takeIf { it.name.startsWith(today) }
        if (tail != null) {
            // Recover only the last, possibly interrupted write after process death.
            RandomAccessFile(tail, "rw").use { f ->
                var end = f.length()
                if (end > 0) {
                    f.seek(end - 1)
                    if (f.read() != 10) {
                        val buf = ByteArray(minOf(end, segmentSize.toLong()).toInt())
                        f.seek(end - buf.size)
                        f.readFully(buf)
                        val last = buf.indexOfLast { it.toInt() == 10 }
                        end = if (last == -1) 0 else end - buf.size + last + 1
                        f.setLength(end)
                    }
                }
            }
        }
        val reuse = tail != null && tail.length() + bytes <= segmentSize
        val available = if (reuse || bytes == 0) segments else segments - 1
        while (kept.size > available) {
            val oldest = kept.removeAt(0)
            check(oldest.delete())
            lastTimestamps.remove(oldest)
        }
        val occupied = kept.sumOf { if (reuse && it == tail) 0L else it.length() }
        val reserve = if (bytes == 0 && !reuse) 0 else 1
        trimLegacy(at, date, (segments - reserve.toLong()) * segmentSize - occupied, exporting = bytes == 0)
        if (reuse) return checkNotNull(tail)
        val number = (tail?.name?.substring(11, 21)?.toLong() ?: 0L) + 1
        return File(dir, today + "-" + number.toString().padStart(10, '0') + ".jsonl")
    }

    fun append(at: Long, line: String) {
        val date = Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC).toLocalDate()
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8)
        require(bytes.size <= segmentSize)
        var current = file
        if (date != day || at >= nextExpiryAt || current == null || !current.exists() || current.length() + bytes.size > segmentSize) {
            current = rotate(at, date, bytes.size)
            day = date
            file = current
        }
        try { current.appendBytes(bytes) } catch (e: Exception) { file = null; throw e }
    }

    fun snapshot(at: Long, open: Boolean = false): List<Part> {
        val date = Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC).toLocalDate()
        file = rotate(at, date, 0)
        day = date
        val parts = mutableListOf<Part>()
        try {
            for (f in files()) {
                val size = f.length()
                if (size == 0L) continue
                // The next export may compact the oldest surviving segment.
                // Keep only that one bounded slice in memory, so replacement
                // also works on filesystems that deny overwriting open files.
                val source = when {
                    !open -> null
                    parts.isEmpty() -> f.readBytes().inputStream()
                    else -> java.nio.file.Files.newInputStream(f.toPath())
                }
                parts.add(Part(f, size, source))
            }
            return parts
        } catch (e: Exception) {
            parts.forEach { it.close() }
            throw e
        }
    }

    data class Part(val file: File, val length: Long, val source: InputStream?) : Closeable {
        override fun close() { runCatching { source?.close() } }
    }

    companion object {
        const val RETENTION_DAYS = 7
        const val TOTAL_MB = 25
        const val MAX_ARCHIVE_BYTES = TOTAL_MB * 1_000_000L
        // At most 24,500,000 bytes of JSONL. Reserve 500 kB for ZIP headers,
        // the manifest and worst-case deflate overhead on incompressible input.
        const val SEGMENT_BYTES = 500_000
        const val MAX_SEGMENTS = 49

        private class BoundedOutput(private val delegate: OutputStream) : OutputStream() {
            private var left = MAX_ARCHIVE_BYTES
            override fun write(b: Int) {
                check(left >= 1)
                delegate.write(b)
                left--
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                check(len <= left)
                delegate.write(b, off, len)
                left -= len
            }
            override fun flush() = delegate.flush()
            override fun close() = delegate.close()
        }

        /** Stream the snapshot without keeping the log writer or the UI waiting on a document provider. */
        fun archive(
            out: OutputStream, parts: List<Part>, at: Long, dropped: Long,
            versionName: String? = null, versionCode: Long? = null
        ) {
            check(parts.isNotEmpty() && parts.size <= MAX_SEGMENTS)
            check(parts.all { it.length in 1..SEGMENT_BYTES.toLong() })
            ZipOutputStream(BoundedOutput(out.buffered())).use { zip ->
                zip.setLevel(5)
                zip.putNextEntry(ZipEntry("manifest.json"))
                val manifest = JSONObject().put("schema", 1).put("exported_utc", Instant.ofEpochMilli(at).toString())
                    .put("format", "UTF-8 JSON Lines").put("files", parts.size)
                    .put("raw_bytes", parts.sumOf { it.length }).put("dropped_this_process", dropped)
                    .put("retention_hours", RETENTION_DAYS * 24)
                    .put("total_limit_bytes", MAX_ARCHIVE_BYTES)
                    .put("version_name", versionName).put("version_code", versionCode)
                    .put("retention", "Oldest segments rotate first across all dates.")
                    .put("time", "ts = UTC ISO 8601, mono_ms = monotonic clock, run = process, session = VPN attempt")
                    .put("traffic", "krot_traffic = interval deltas. uid_traffic = app totals per session, not billing. Do not sum cumulative samples.")
                    .put("krot", "vpn_up/down and direct_up/down are packet counts. *_bytes are byte counts. dns_* count routing decisions, not unique sites.")
                    .put("timebase", "Timestamps use UTC. On process_start timezone_min = local offset. mono_ms uses Android elapsedRealtime.")
                    .put("privacy", "No packet bodies, DNS names, endpoints, profile names or credentials. Server position is relative to that subscription.")
                zip.write(manifest.toString(2).toByteArray())
                zip.closeEntry()
                val buf = ByteArray(32 * 1024)
                for (part in parts) {
                    zip.putNextEntry(ZipEntry("events/" + part.file.name))
                    (part.source ?: part.file.inputStream()).buffered().use { src ->
                        var remaining = part.length
                        while (remaining > 0) {
                            val n = src.read(buf, 0, minOf(remaining, buf.size.toLong()).toInt())
                            check(n > 0)
                            zip.write(buf, 0, n)
                            remaining -= n
                        }
                    }
                    zip.closeEntry()
                }
            }
        }
    }
}

/** Only named metrics and short categorical tokens are part of the archive schema. */
internal object DiagnosticRecord {
    private val label = Regex("[A-Za-z][A-Za-z0-9_]{0,47}")
    private val category = Regex("[A-Za-z][A-Za-z0-9_-]{0,47}")
    private val disallowed = Regex("(?i)(^|_)(url|uri|token|key|password|secret|ip|host|domain|payload|header|raw|message|uuid|hwid|ssid|email|address|package|config|name|profile_id)(_|$)")
    private val frame = Regex("[A-Za-z0-9_$-]{1,64}")
    private val errorCode = Regex("""\b(?:VPN|XRAY|KROT|AWG|SUBS|BACKEND|SOCKS|TILE|UI|NOTIFY|IMPORT|SPLIT)-\d{3}\b""")
    fun code(message: String): String = errorCode.find(message.take(256))?.value ?: "unknown"

    fun encode(at: Long, mono: Long, run: String, session: Int, name: String,
               fields: Array<out Pair<String, Any?>>, error: Throwable? = null, lost: Long = 0, delayMs: Long = 0): String {
        val data = JSONObject()
        fields.take(24).forEach { (key, v) ->
            if (!label.matches(key) || disallowed.containsMatchIn(key)) return@forEach
            when (v) {
                is Boolean, is Int, is Long, is Short, is Byte -> data.put(key, v)
                is Double -> if (v.isFinite()) data.put(key, v)
                is Float -> if (v.isFinite()) data.put(key, v)
                is Enum<*> -> if (category.matches(v.name)) data.put(key, v.name)
                is String -> if (category.matches(v)) data.put(key, v)
            }
        }
        val row = JSONObject().put("ts", Instant.ofEpochMilli(at).toString()).put("mono_ms", mono)
            .put("run", run).put("session", session).put("event", name.takeIf(label::matches) ?: "invalid_event")
        if (data.length() > 0) row.put("data", data)
        if (lost > 0) row.put("lost_before", lost)
        if (delayMs > 50) row.put("queue_ms", delayMs)
        if (error != null) {
            val chain = generateSequence(error) { it.cause }.take(4).toList()
            row.put("error", chain.joinToString("/") { it.javaClass.simpleName.takeIf(label::matches) ?: "Exception" })
            val frames = chain.asReversed().asSequence().flatMap { it.stackTrace.asSequence() }
                .filter { it.className.startsWith("com.privatevpn.app.") && frame.matches(it.className.substringAfterLast('.')) && frame.matches(it.methodName) }.take(5)
                .map { it.className.substringAfterLast('.').take(64) + "." + it.methodName.take(48) + ":" + it.lineNumber }
                .toList()
            if (frames.isNotEmpty()) row.put("where", frames.joinToString(" > "))
        }
        return row.toString()
    }
}
