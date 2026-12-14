package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SegmentLogTest {
    private fun line(i: Int) = "%03d".format(i) + "x".repeat(96) // + 줄바꿈 = 100바이트

    @Test
    fun closesNumberedSegmentsWithStartTimeAndSeqOnlyGrows() {
        val dir = Files.createTempDirectory("seg").toFile()
        var t = 1_765_000_000_000L
        val closed = mutableListOf<Long>()
        val log = SegmentLog(dir, maxBytes = 1_000, now = { t }, onSegmentClosed = { seq, _ -> closed += seq })
        for (i in 0 until 25) { log.append(line(i)); t += 1_000 }
        // 10줄마다 닫힌다 → seq 1, 2 가 닫히고 active 에 5줄
        assertEquals(listOf(1L, 2L), closed)
        assertEquals(listOf(1L, 2L), log.segments().map { it.seq })
        assertTrue(log.segments()[0].file.name.matches(Regex("""seg-000001-\d{8}-\d{6}\.log""")))
        assertEquals(500, log.activeFile().length())
        assertEquals(3L, log.nextSeq())
        log.close()
        // 다시 열어도 seq 는 이어진다
        val again = SegmentLog(dir, maxBytes = 1_000, now = { t }, onSegmentClosed = { seq, _ -> closed += seq })
        for (i in 0 until 10) again.append(line(i))
        assertEquals(listOf(1L, 2L, 3L), closed)
    }

    @Test
    fun everyNewActiveStartsWithHeader() {
        val dir = Files.createTempDirectory("seg").toFile()
        var n = 0
        val log = SegmentLog(dir, maxBytes = 1_000, header = { "HEADER ${++n}" })
        for (i in 0 until 15) log.append(line(i))
        log.close()
        assertEquals("HEADER 1", log.segments()[0].file.readLines().first())
        assertEquals("HEADER 2", log.activeFile().readLines().first())
        // 다시 열어 이어 쓰면(비어 있지 않으면) 헤더를 또 쓰지 않는다
        val again = SegmentLog(dir, maxBytes = 1_000, header = { "HEADER X" })
        again.append(line(99))
        again.close()
        assertEquals(1, again.activeFile().readLines().count { it.startsWith("HEADER") })
    }

    @Test
    fun keepsAtMostFourClosedSegments() {
        val dir = Files.createTempDirectory("seg").toFile()
        val log = SegmentLog(dir, maxBytes = 1_000)
        for (i in 0 until 75) log.append(line(i)) // 7개가 닫힌다
        val segs = log.segments()
        assertEquals(listOf(4L, 5L, 6L, 7L), segs.map { it.seq })
        val total = segs.sumOf { it.file.length() } + log.activeFile().length()
        assertTrue(total <= 5_000)
    }

    @Test
    fun planUploadsPendingOldestFirstAndReportsGap() {
        val segs = listOf(4L, 5L, 6L, 7L).map { SegmentLog.Segment(it, File("seg-$it")) }
        val p = UploadPlan.plan(segs, lastUploadedSeq = 1)
        assertEquals(listOf(4L, 5L, 6L, 7L), p.toUpload.map { it.seq })
        assertEquals(2L..3L, p.lost)
        val q = UploadPlan.plan(segs, lastUploadedSeq = 5)
        assertEquals(listOf(6L, 7L), q.toUpload.map { it.seq })
        assertNull(q.lost)
        assertEquals(0, UploadPlan.plan(segs, 7).toUpload.size)
    }

    @Test
    fun inflightRoundTripAndBadValues() {
        val i = UploadPlan.Inflight(12, 1_765_000_000_123)
        assertEquals(i, UploadPlan.decodeInflight(UploadPlan.encodeInflight(i)))
        assertNull(UploadPlan.decodeInflight(null))
        assertNull(UploadPlan.decodeInflight("x,1"))
    }

    @Test
    fun exitReasonsAreDedupedByTimestamp() {
        data class E(val ts: Long)
        val list = listOf(E(300), E(100), E(200), E(50))
        assertEquals(listOf(E(200), E(300)), UploadPlan.newExits(list, lastLoggedMs = 100) { it.ts })
        assertEquals(emptyList<E>(), UploadPlan.newExits(list, lastLoggedMs = 300) { it.ts })
    }

    @Test
    fun appendHeaderMidFileAndOnEmptyFileNoDuplicate() {
        val dir = Files.createTempDirectory("seg").toFile()
        val log = SegmentLog(dir, maxBytes = 10_000, header = { "HEADER" })
        log.append("a")
        log.appendHeader(" reason=version_change from=0.1.17 code=18")
        log.append("b")
        log.sync()
        assertEquals(listOf("HEADER", "a", "HEADER reason=version_change from=0.1.17 code=18", "b"), log.activeFile().readLines())
        log.close()
        // 빈 파일에서 먼저 부르면 그 줄이 첫 줄이고 보통 Header 는 다시 붙지 않는다.
        val dir2 = Files.createTempDirectory("seg").toFile()
        val log2 = SegmentLog(dir2, maxBytes = 10_000, header = { "HEADER" })
        log2.appendHeader(" reason=version_change from=-")
        log2.append("a")
        assertEquals(listOf("HEADER reason=version_change from=-", "a"), log2.activeFile().readLines())
        log2.close()
    }
}
