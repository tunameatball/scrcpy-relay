package io.github.tunameatball.scrcpyrelay.log

import io.github.tunameatball.scrcpyrelay.log.UploadPlan.ActiveAction
import io.github.tunameatball.scrcpyrelay.log.UploadPlan.ActiveState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

class UploadActiveTest {
    @Test fun actionByState() {
        assertEquals(ActiveAction.Full, UploadPlan.activeAction(null, "k", 100))
        assertEquals(ActiveAction.Full, UploadPlan.activeAction(ActiveState("old", 50, 30), "k", 100)) // 회전 뒤
        assertEquals(ActiveAction.Full, UploadPlan.activeAction(ActiveState("k", 200, 30), "k", 100)) // 폰 파일이 줄었다
        assertEquals(ActiveAction.Skip, UploadPlan.activeAction(ActiveState("k", 100, 30), "k", 100))
        assertEquals(ActiveAction.Append(60, 30), UploadPlan.activeAction(ActiveState("k", 60, 30), "k", 100))
    }

    @Test fun stateRoundTrip() {
        val s = ActiveState("1765350000000", 12345, 678)
        assertEquals(s, UploadPlan.decodeActive(UploadPlan.encodeActive(s)))
        assertNull(UploadPlan.decodeActive("x,1"))
        assertNull(UploadPlan.decodeActive(null))
    }

    @Test fun onlyCompleteLines() {
        assertEquals(0, UploadPlan.completeLines("half".toByteArray()))
        assertEquals(6, UploadPlan.completeLines("a\nbcd\nef".toByteArray()))
        assertEquals(2, UploadPlan.completeLines("a\n".toByteArray()))
    }

    @Test fun deferOnlyConnectAndPeriodicWithinGap() {
        assertTrue(UploadPlan.deferActive("connect", 40_000, 20_000))
        assertTrue(UploadPlan.deferActive("periodic", 40_000, 20_000))
        assertFalse(UploadPlan.deferActive("disconnect", 40_000, 20_000)) // 끊을 때(세션 요약)는 늘 올린다
        assertFalse(UploadPlan.deferActive("user_report", 40_000, 20_000))
        assertFalse(UploadPlan.deferActive("connect", 60_000, 20_000))
        assertFalse(UploadPlan.deferActive("connect", 40_000, 0))
    }

    /** 이어 붙인 gzip 멤버는 한 스트림으로 읽힌다(서버의 gzip -dc·zcat 처럼). */
    @Test fun concatenatedMembersReadAsOne() {
        fun gz(s: String) = ByteArrayOutputStream().also { b -> GZIPOutputStream(b).use { it.write(s.toByteArray()) } }.toByteArray()
        val joined = gz("line1\nline2\n") + gz("line3\n")
        assertEquals("line1\nline2\nline3\n", GZIPInputStream(ByteArrayInputStream(joined)).readBytes().decodeToString())
    }
}
