package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AnrTraceTest {
    private val trace = """
        ----- pid 1234 at 2026-12-12 15:00:00 -----
        Cmd line: io.github.tunameatball.scrcpyrelay

        "Signal Catcher" daemon prio=10 tid=2 Runnable
          at x.y(Z.java:1)

        "main" prio=5 tid=1 Sleeping
          | group="main" sCount=1
          at java.lang.Thread.sleep(Native method)
          at io.github.tunameatball.scrcpyrelay.ViewerActivity.onCreate(ViewerActivity.kt:10)

        "relay-ping" daemon prio=5 tid=20 Waiting
    """.trimIndent()

    @Test fun mainBlockOnly() {
        val (text, n) = AnrTrace.mainHead(trace.byteInputStream())!!
        assertEquals(4, n)
        assertEquals("\"main\" prio=5 tid=1 Sleeping\\n  | group=\"main\" sCount=1\\n  at java.lang.Thread.sleep(Native method)\\n" +
            "  at io.github.tunameatball.scrcpyrelay.ViewerActivity.onCreate(ViewerActivity.kt:10)", text)
    }

    @Test fun capsLines() {
        val many = "\"main\" tid=1\n" + (1..100).joinToString("\n") { "  at f$it(F.java:$it)" }
        assertEquals(40, AnrTrace.mainHead(many.byteInputStream())!!.second)
    }

    @Test fun noMainThread() {
        assertNull(AnrTrace.mainHead("\"other\" tid=3\n  at x\n".byteInputStream()))
    }
}
