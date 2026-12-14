package io.github.tunameatball.scrcpyrelay.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 디코더 스레드(push)와 재생 스레드(pull·shortFor)가 겹쳐도 버퍼 셈이 맞는지. pull 이 잠기지 않으면
 * size·head·headPtsUs 가 어긋난다.
 *
 * 불변식: 버림·끼움이 없으면 "맨 앞 pts + 남은 양 = 다음에 넣을 pts". 넣는 쪽은 수위가 200ms 아래일 때만 넣어 몰림 버림(목표 60+150)을
 * 일으키지 않고, nowMs 를 0 으로 고정해 흘림 고침(1초 평균)도 돌지 않게 한다. 그러면 head 를 움직이는 것은 pull 뿐이고, 셈을 하나라도
 * 잃으면 불변식이 깨진다. 패킷 480·조각 240 프레임(10·5ms)이라 µs 셈에 나머지가 없다.
 */
class AudioRegulatorRaceTest {
    private val packetFrames = 480
    private val packetUs = 10_000L

    @Test fun pushPullRaceKeepsAccounting() {
        repeat(5) { round -> runRound(round, packets = 40_000) }
    }

    private fun runRound(round: Int, packets: Int) {
        val r = AudioRegulator(targetMs = 60)
        val pkt = ShortArray(packetFrames * 2) { 1000 }
        val pushDone = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(1)
        var nextPts = 0L

        val pusher = Thread {
            try {
                start.await()
                var i = 0
                while (i < packets && failure.get() == null) {
                    if (r.levelMs < 200) {
                        r.push(pkt, nextPts)
                        nextPts += packetUs
                        i++
                    } else Thread.yield()
                }
            } catch (t: Throwable) { failure.compareAndSet(null, t) } finally { pushDone.set(true) }
        }
        val puller = Thread {
            try {
                start.await()
                val chunk = ShortArray(240 * 2)
                while (!pushDone.get() && failure.get() == null) {
                    r.shortFor(240)
                    r.pull(chunk, 0)
                    val lv = r.levelMs
                    check(lv in 0..2_000) { "level_ms=$lv" }
                }
            } catch (t: Throwable) { failure.compareAndSet(null, t) }
        }
        // Stats 줄을 내는 스레드처럼 읽기만 한다(읽다가 예외가 나면 안 된다).
        val reader = Thread {
            try {
                start.await()
                while (!pushDone.get() && failure.get() == null) {
                    r.levelMs; r.averageMs; r.playing; r.headPtsUs; r.underruns
                }
            } catch (t: Throwable) { failure.compareAndSet(null, t) }
        }
        listOf(pusher, puller, reader).forEach { it.start() }
        start.countDown()
        listOf(pusher, puller, reader).forEach { it.join(60_000) }

        assertNull("round $round", failure.get())
        assertEquals("round $round dropped", 0L, r.droppedFrames)
        assertEquals("round $round drift", 0L, r.driftFrames)
        val headPts = r.headPtsUs
        val levelUs = r.levelMs * 1_000L
        assertEquals("round $round head_pts=$headPts level_us=$levelUs underruns=${r.underruns}", nextPts, headPts + levelUs)
        assertTrue(nextPts == packets * packetUs)
    }
}
