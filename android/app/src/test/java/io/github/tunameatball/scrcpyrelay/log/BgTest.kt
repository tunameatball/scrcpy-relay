package io.github.tunameatball.scrcpyrelay.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BgTest {
    @Test fun ioErrorInBodyIsCaughtAndReported() {
        var got: Throwable? = null
        Bg.guard("t", onError = { got = it }) { throw java.io.InterruptedIOException("read interrupted by close() on another thread") }
        assertTrue(got is java.io.InterruptedIOException)
    }

    @Test fun interruptEndsQuietly() {
        var got: Throwable? = null
        Bg.guard("t", onError = { got = it }) { throw InterruptedException() }
        assertNull(got)
    }

    @Test fun threadDoesNotReachUncaughtHandler() {
        val uncaught = java.util.concurrent.atomic.AtomicInteger()
        val t = Bg.thread("t") { throw IllegalStateException("x") }
        t.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, _ -> uncaught.incrementAndGet() }
        t.join(2_000)
        assertEquals(0, uncaught.get())
    }

    @Test fun launchCatchesAndReports() {
        val got = java.util.concurrent.LinkedBlockingQueue<Throwable>()
        val job = Bg.launch("t", onError = { got.add(it) }) { throw IllegalStateException("x") }
        kotlinx.coroutines.runBlocking { job.join() }
        assertTrue(got.poll(2, java.util.concurrent.TimeUnit.SECONDS) is IllegalStateException)
    }

    @Test fun launchCancelIsQuiet() {
        var got: Throwable? = null
        val job = Bg.launch("t", onError = { got = it }) { kotlinx.coroutines.delay(10_000) }
        kotlinx.coroutines.runBlocking { job.cancel(); job.join() }
        assertNull(got)
        assertTrue(job.isCancelled)
    }
}
