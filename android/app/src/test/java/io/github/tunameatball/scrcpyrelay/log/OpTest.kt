package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class OpTest {
    private val lines = mutableListOf<String>()
    private var t = 0L
    private fun <T> op(name: String, block: () -> T): T =
        Op.run("Tag", name, fields = { r: T? -> if (r != null) "value=$r" else "" }, now = { t }, log = { tag, m -> lines += "$tag $m" }, block = block)

    @Test fun okLineHasMsAndResult() {
        assertEquals(42, op("compute") { t += 15; 42 })
        assertEquals("Tag compute ms=15 result=ok value=42", lines.single())
    }

    @Test fun exceptionIsLoggedThenRethrown() {
        try { op("explode") { t += 7; error("boom") }; fail() } catch (_: IllegalStateException) {}
        assertEquals("Tag explode ms=7 result=fail err=IllegalStateException", lines.single())
    }

    @Test fun timeoutAndCancelled() {
        try { op("slow") { t += 3_000; throw java.net.SocketTimeoutException() } } catch (_: Exception) {}
        try { op("stop") { throw InterruptedException() } } catch (_: InterruptedException) {}
        assertEquals("Tag slow ms=3000 result=timeout err=SocketTimeoutException", lines[0])
        assertEquals("Tag stop ms=0 result=cancelled err=InterruptedException", lines[1])
        assertEquals("timeout", Op.resultOf(StageTimeout()))
    }
}

/** 이름에 Timeout 이 든 예외는 timeout 으로 본다. */
private class StageTimeout : java.io.IOException("stage timeout")
