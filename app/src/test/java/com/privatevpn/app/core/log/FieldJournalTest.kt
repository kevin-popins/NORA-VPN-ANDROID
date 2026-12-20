package com.privatevpn.app.core.log

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.zip.ZipInputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FieldJournalTest {
    @get:Rule val folder = TemporaryFolder()
    private val t = Instant.parse("2026-12-01T22:00:00Z").toEpochMilli()
    private val day = 86_400_000L

    private fun unzip(bytes: ByteArray): Map<String, String> {
        val result = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                result[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        return result
    }

    @Test fun sevenDaysRollingAndSimulatedWeek() {
        val dir = folder.newFolder()
        val journal = FieldJournal(dir)
        for (d in 0..7) {
            for (minute in 0 until 1440) {
                val at = t - 22 * 3_600_000L + d * day + minute * 60_000L
                journal.append(at, """{"ts":"${Instant.ofEpochMilli(at)}","minute":$minute,"day":$d,"payload":"${"a".repeat(790)}"}""")
            }
        }
        val snap = FieldJournal(dir).snapshot(t + 7 * day + 2 * 3_600_000L - 1)
        assertEquals(7, snap.map { it.file.name.take(10) }.toSet().size)
        assertFalse(snap.first().file.name.startsWith("2026-12-01"))
        assertTrue(snap.sumOf { it.length } <= 25_000_000L)
        assertEquals(7 * 1440, snap.sumOf { it.file.readLines().size })
        val zip = ByteArrayOutputStream()
        FieldJournal.archive(zip, snap, t + 7 * day + 2 * 3_600_000L - 1, 0, "2.3.4", 123L)
        val files = unzip(zip.toByteArray())
        assertEquals(snap.size + 1, files.size)
        assertTrue(zip.size() < 1_000_000)
        val info = JSONObject(files.getValue("manifest.json"))
        assertEquals(1, info.getInt("schema"))
        assertEquals(168, info.getInt("retention_hours"))
        assertEquals(25_000_000L, info.getLong("total_limit_bytes"))
        assertEquals("2.3.4", info.getString("version_name"))
        assertEquals(123, info.getInt("version_code"))
    }

    private fun event(time: Long) = """{"ts":"${Instant.ofEpochMilli(time)}","value":$time}"""

    @Test fun slidingWindowKeepsMillisecondBoundaryAndPartOfTheEighthDate() {
        val dir = folder.newFolder()
        val j = FieldJournal(dir)
        for (time in listOf(t - 1, t, t + 1, t + 10)) j.append(time, event(time))
        repeat(7) { i -> j.append(t + (i + 1) * day, event(t + (i + 1) * day)) }
        val snap = j.snapshot(t + 7 * day, open = true)
        assertEquals(8, snap.size)
        assertEquals(listOf(event(t), event(t + 1), event(t + 10)), snap.first().file.readLines())
        j.append(t + 7 * day + 1, event(t + 7 * day + 1))
        val after = j.snapshot(t + 7 * day + 1)
        assertEquals(listOf(event(t + 1), event(t + 10)), after.first().file.readLines())
        val zipped = ByteArrayOutputStream()
        FieldJournal.archive(zipped, snap, t + 7 * day, 0)
        val oldData = unzip(zipped.toByteArray()).getValue("events/" + snap.first().file.name)
        assertEquals(listOf(event(t), event(t + 1), event(t + 10)), oldData.trim().lines())
    }

    @Test fun agedJournalIsTrimmedEvenWithoutAnotherWriteAfterRestart() {
        val dir = folder.newFolder()
        val j = FieldJournal(dir)
        for (time in listOf(t - 2, t, t + 10)) j.append(time, event(time))
        val next = FieldJournal(dir)
        val first = next.snapshot(t + 7 * day)
        assertEquals(listOf(event(t), event(t + 10)), first.single().file.readLines())
        val later = next.snapshot(t + 7 * day + 1)
        assertEquals(listOf(event(t + 10)), later.single().file.readLines())
        assertTrue(next.snapshot(t + 7 * day + 11).isEmpty())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
        next.append(t + 7 * day + 12, event(t + 7 * day + 12))
        assertEquals(1, next.snapshot(t + 7 * day + 12).size)
    }

    @Test fun rollingArchiveKeepsFreshTailAfterOverflowRestartAndFurtherWeeks() {
        val dir = folder.newFolder()
        val segmentSize = 256
        val segments = 10
        fun reopen() = FieldJournal(dir, segmentSize, segments)
        var journal = reopen()
        fun exported(now: Long): List<Long> {
            val parts = journal.snapshot(now, open = true)
            assertTrue(parts.size <= segments)
            assertTrue(parts.sumOf { it.length } <= segmentSize.toLong() * segments)
            val zip = ByteArrayOutputStream()
            FieldJournal.archive(zip, parts, now, 0)
            assertTrue(zip.size() <= 25_000_000)
            val entries = unzip(zip.toByteArray())
            assertEquals(parts.sumOf { it.length }, JSONObject(entries.getValue("manifest.json")).getLong("raw_bytes"))
            val times = entries.filterKeys { it.startsWith("events/") }.values.flatMap { content ->
                content.trim().lines().map { Instant.parse(JSONObject(it).getString("ts")).toEpochMilli() }
            }
            assertTrue(times.all { it in (now - 7 * day)..now })
            assertEquals(now, times.last())
            return times
        }

        // Fill and exceed the ring before the first week is over.
        for (i in 250 downTo 2) journal.append(t - i, event(t - i))
        val filled = exported(t - 2)
        assertEquals(segments, dir.listFiles().orEmpty().size)
        assertFalse(t - 250 in filled)
        journal = reopen()
        assertEquals(filled, exported(t - 2))
        for (d in 0..15) {
            val now = t + d * day
            journal.append(now - 1, event(now - 1))
            journal.append(now, event(now))
            if (d >= 7) {
                journal = reopen()
                val boundary = now - 7 * day
                val atCutoff = exported(now)
                assertFalse(boundary - 1 in atCutoff)
                assertTrue(boundary in atCutoff)
                assertTrue(boundary + 1 in atCutoff)
            }
            journal.append(now + 1, event(now + 1))
            if (d >= 7) assertEquals(now + 1 - 7 * day, exported(now + 1).first())
        }
    }

    @Test fun busyDayUsesWholeBudgetAndArchiveStaysBelow25MB() {
        val dir = folder.newFolder()
        val journal = FieldJournal(dir)
        val random = java.util.Random(37)
        val segment = ByteArray(FieldJournal.SEGMENT_BYTES)
        // Worst case for DEFLATE. Deliberately use random bytes instead of compressible JSON.
        repeat(FieldJournal.MAX_SEGMENTS) { index ->
            random.nextBytes(segment)
            segment[segment.lastIndex] = 10
            File(dir, "2026-12-01-${(index + 1).toString().padStart(10, '0')}.jsonl").writeBytes(segment)
        }
        val snapshot = journal.snapshot(t, open = true)
        val rawBytes = snapshot.sumOf { it.length }
        assertTrue(rawBytes in 24_000_000L..25_000_000L)
        val archive = folder.newFile("export.zip")
        archive.outputStream().use { FieldJournal.archive(it, snapshot, t, 3) }
        assertTrue(archive.length() in 24_000_000L..25_000_000L)
        var bytes = 0L
        ZipInputStream(archive.inputStream().buffered()).use { src ->
            assertEquals("manifest.json", src.nextEntry.name)
            val manifest = JSONObject(src.readBytes().toString(Charsets.UTF_8))
            assertEquals(rawBytes, manifest.getLong("raw_bytes"))
            val buffer = ByteArray(32768)
            while (src.nextEntry != null) {
                while (true) {
                    val n = src.read(buffer)
                    if (n < 0) break
                    bytes += n
                }
            }
        }
        assertEquals(rawBytes, bytes)
        journal.append(t + 1, "{}")
        val next = journal.snapshot(t + 1)
        assertEquals(snapshot.size, next.size)
        assertFalse(snapshot.first().file.exists())
        assertEquals("{}\n", next.last().file.readText())
    }

    @Test fun upgradeKeepsLegacyOnlyWithinQuotaAndNeverExportsIt() {
        val legacy = folder.newFolder("old")
        val dir = folder.newFolder("new")
        val unrelated = File(legacy, "unrelated.dat").apply { writeText("keep") }
        val stale = File(legacy, "2026-11-24-0000000001.jsonl").apply { writeText("stale") }
        val kept = File(legacy, "2026-12-01-0000000001.jsonl").apply { writeText("private_test_entry") }
        val old = File(legacy, "2026-11-30-0000000001.jsonl").apply { writeText("x".repeat(200)) }
        val journal = FieldJournal(dir, 100, 3, legacyDir = legacy)
        journal.append(t, """{"event":"process_start"}""")
        assertTrue(unrelated.exists())
        assertTrue(kept.exists())
        assertFalse(old.exists())
        assertFalse(stale.exists())
        val zip = ByteArrayOutputStream()
        FieldJournal.archive(zip, journal.snapshot(t, open = true), t, 0)
        val output = unzip(zip.toByteArray())
        assertEquals(2, output.size)
        assertEquals("process_start", JSONObject(output.values.last()).getString("event"))
        assertFalse(output.values.any { it.contains("private_test_entry") })
        journal.append(t + 7 * day, "{}")
        assertFalse(kept.exists())
        assertTrue(unrelated.exists())
    }

    @Test fun singleBusyDayEvictsOldestAcrossDates() {
        val dir = folder.newFolder()
        val journal = FieldJournal(dir, 32, 3)
        val line = "x".repeat(31)
        journal.append(t, line)
        journal.append(t + day, line)
        journal.append(t + day, line)
        journal.append(t + day, line)
        val latest = journal.snapshot(t + day)
        assertEquals(3, latest.size)
        assertTrue(latest.all { it.file.name.startsWith("2026-12-02") })
        assertEquals(96L, latest.sumOf { it.length })
    }

    @Test fun boundedWhenFloodedAndSurvivesProcessRestart() {
        val dir = folder.newFolder()
        val j = FieldJournal(dir, 256, 3)
        repeat(1500) { j.append(t, """{"msg":"${"x".repeat(68)}","index":$it}""") }
        val parts = FieldJournal(dir, 256, 3).snapshot(t)
        assertEquals(3, parts.size)
        assertTrue(parts.all { it.length in 1..256 })
        assertEquals(1499, JSONObject(parts.last().file.readLines().last()).getInt("index"))
    }

    @Test fun interruptedLineRecoveredAfterReopen() {
        val dir = folder.newFolder()
        val j = FieldJournal(dir)
        j.append(t, """{"good":true}""")
        j.snapshot(t).single().file.appendText("{broken")
        val next = FieldJournal(dir)
        next.append(t+1, """{"new":true}""")
        val lines = next.snapshot(t).single().file.readLines()
        assertEquals(2, lines.size)
        lines.forEach { JSONObject(it) }
    }

    @Test fun archiveRemainsConsistentWhenOldFilesAreEvicted() {
        val dir = folder.newFolder()
        val j = FieldJournal(dir, 80, 2)
        repeat(8) { j.append(t, """{"n":$it}""") }
        val before = j.snapshot(t,open=true)
        repeat(100) { j.append(t, """{"n":$it}""") }
        assertFalse(before.single().file.exists())
        val zip = ByteArrayOutputStream()
        FieldJournal.archive(zip,before,t,3)
        val files = unzip(zip.toByteArray())
        assertEquals(8, files.values.last().trim().lines().size)
        assertEquals(3,JSONObject(files.getValue("manifest.json")).getInt("dropped_this_process"))
    }

    @Test fun secretsAndDynamicErrorsCannotLeak() {
        val error = IllegalStateException("vpn://SECRET?token=testing", java.net.SocketTimeoutException("host 198.51.100.5"))
        error.stackTrace = arrayOf(StackTraceElement("com.privatevpn.app.A", "run", "source", 4))
        val encoded = DiagnosticRecord.encode(t,1,"internal",2,"vpn_error",arrayOf(
            "code" to "KROT-101", "url" to "SECRET", "token" to "SECRET",
            "message" to "SECRET", "invalid" to "198.51.100.5", "ssid" to "SECRET",
            "input" to "nora1.INVALID", "count" to 4, "dns_vpn" to 2L, "pass" to true,
            "stage" to "transport", "bad" to "abc\n123"
        ), error)
        val row = JSONObject(encoded)
        assertFalse(encoded.contains("SECRET"))
        assertFalse(encoded.contains("198.51"))
        assertFalse(encoded.contains("nora1."))
        assertFalse(encoded.contains("testing"))
        assertTrue(row.getString("error").contains("SocketTimeoutException"))
        assertEquals("KROT-101",row.getJSONObject("data").getString("code"))
        assertEquals("KROT-101", DiagnosticRecord.code("Код ошибки: KROT-101. Адрес 198.51.100.5"))
        assertEquals(2,row.getJSONObject("data").getInt("dns_vpn"))
    }
}
