package io.github.tunameatball.scrcpyrelay.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRegulatorTest {
    private val sr = 48_000
    /** AAC 한 프레임(1024) 크기의 상수 소리. */
    private fun pkt(frames: Int = 1024, v: Short = 1000) = ShortArray(frames * 2) { v }
    private fun ms(frames: Int) = frames * 1000L / sr
    private val chunk = ShortArray(240 * 2) // 5ms

    /** 고르게 오고 고르게 나가면: 목표까지 찬 뒤 재생, 버림·빔·흘림 고침 없음. */
    @Test fun steadyFlow() {
        val r = AudioRegulator(targetMs = 60)
        var pts = 0L
        var t = 0L
        var pulledFrames = 0L
        var pushedFrames = 0L
        // 21.33ms 마다 1024 프레임, 5ms 마다 240 프레임을 꺼낸다. 10초.
        while (t < 10_000) {
            if (pushedFrames * 1000 / sr <= t) {
                assertEquals(0, r.push(pkt(), pts)); pts += 1024 * 1_000_000L / sr; pushedFrames += 1024
            }
            if (t % 5 == 0L) { r.pull(chunk, t); pulledFrames += 240 }
            t++
        }
        assertTrue(r.playing)
        assertEquals(0L, r.droppedFrames)
        assertEquals(0, r.underruns)
        assertEquals(0L, r.driftFrames)
        assertTrue("level ${r.levelMs}", r.levelMs in 40..90)
    }

    /** 처음엔 목표까지 조용함, 찬 뒤엔 소리가 나온다(처음 2ms 는 키운다). */
    @Test fun waitsForTargetThenFadesIn() {
        val r = AudioRegulator(targetMs = 60)
        r.push(pkt(), 0)
        r.pull(chunk, 0)
        assertFalse(r.playing)
        assertTrue(chunk.all { it == 0.toShort() })
        r.push(pkt(), 21_333); r.push(pkt(), 42_666)
        r.pull(chunk, 5)
        assertTrue(r.playing)
        assertEquals(0, chunk[0].toInt())
        assertEquals(1000, chunk[2 * 200].toInt())
    }

    /** 300ms 몰려 오면 목표(60ms)까지 버리고 버린 ms 를 돌려준다. */
    @Test fun burstDropsToTarget() {
        val r = AudioRegulator(targetMs = 60)
        var dropped = 0
        repeat(10) { i -> dropped += r.push(pkt(), i * 21_333L) } // 213ms > 60+150
        assertTrue("dropped $dropped", dropped in 140..160)
        assertEquals(60, r.levelMs)
        assertTrue(r.droppedFrames > 0)
    }

    /** 다 비면 있는 만큼 내고 조용함, underrun 하나. 다시 목표까지 차야 재생. */
    @Test fun emptyIsUnderrun() {
        val r = AudioRegulator(targetMs = 60)
        repeat(3) { r.push(pkt(), it * 21_333L) } // 64ms
        repeat(12) { r.pull(chunk, it * 5L) } // 60ms
        assertEquals(0, r.underruns)
        r.pull(chunk, 60)
        assertEquals(1, r.underruns)
        assertFalse(r.playing)
        assertEquals(0, chunk[chunk.size - 1].toInt())
        r.push(pkt(), 64_000)
        r.pull(chunk, 70)
        assertFalse("목표 전에는 다시 재생하지 않는다", r.playing)
    }

    /** 1초 평균이 목표보다 20ms 이상 많으면 0.5% 이하로 더 꺼내 줄인다. */
    @Test fun driftAboveTargetConsumesMore() {
        val r = AudioRegulator(targetMs = 60)
        // 110ms 를 넣어 두고, 꺼내는 만큼만 채워 평균 ~100ms 를 유지한다.
        repeat(5) { r.push(pkt(1056), it * 22_000L) }
        var t = 0L
        var pts = 110_000L
        while (t < 1_500) {
            r.pull(chunk, t)
            r.push(pkt(240), pts); pts += 5_000
            t += 5
        }
        assertTrue("drift ${r.driftFrames}", r.driftFrames > 0)
        // 한 번에 240 의 0.5% = 1 프레임 이하
        assertTrue(r.driftFrames <= (1_500 / 5))
        assertEquals(0L, r.droppedFrames)
    }

    /** 평균이 목표보다 20ms 이상 적으면 덜 꺼내 늘린다. */
    @Test fun driftBelowTargetConsumesLess() {
        val r = AudioRegulator(targetMs = 100)
        repeat(5) { r.push(pkt(1056), it * 22_000L) } // 110ms → 재생 시작
        r.pull(chunk, 0)
        assertTrue(r.playing)
        r.targetMs = 140 // 목표가 올라갔다(셀룰러로 바뀜 등)
        var t = 0L
        var pts = 110_000L
        while (t < 1_500) {
            r.pull(chunk, t)
            r.push(pkt(240), pts); pts += 5_000
            t += 5
        }
        assertTrue("drift ${r.driftFrames}", r.driftFrames < 0)
    }

    /** 쌓인 몫 안에서만 버린다(1초 평균 기준, 20ms 미만은 그대로). */
    @Test fun dropForSyncUsesExcessOnly() {
        val r = AudioRegulator(targetMs = 60)
        repeat(9) { r.push(pkt(), it * 21_333L) } // 192ms, 평균 없음 → 순간 수위
        val fixed = r.dropForSync(250)
        assertTrue("fixed $fixed", fixed in 120..135)
        assertEquals(60, r.levelMs)
        assertEquals(0, r.dropForSync(250)) // 더 버릴 몫이 없다
    }

    /** 1초 평균은 목표 근처인데 순간 수위만 높으면(막 몰려 왔을 때) 버리지 않는다. */
    @Test fun dropForSyncIgnoresMomentaryLevel() {
        val r = AudioRegulator(targetMs = 60)
        repeat(3) { r.push(pkt(), it * 21_333L) }
        var t = 0L
        var pts = 64_000L
        while (t < 1_200) { r.pull(chunk, t); r.push(pkt(240), pts); pts += 5_000; t += 5 }
        repeat(6) { r.push(pkt(), pts); pts += 21_333 }
        assertEquals(0, r.dropForSync(260))
    }

    /** 조용함을 끼우면 pts 도 그만큼 앞당겨진다(최대 500ms). */
    @Test fun insertForSyncShiftsPts() {
        val r = AudioRegulator(targetMs = 60)
        repeat(3) { r.push(pkt(), 1_000_000L + it * 21_333L) }
        val before = r.headPtsUs
        assertEquals(300, r.insertForSync(300))
        assertEquals(before - 300_000, r.headPtsUs)
        assertEquals(64 + 300, r.levelMs)
        assertEquals(500, r.insertForSync(900))
    }

    /** 늘 ~196ms(재생 장치 지연)에 ±40ms 흔들림이면 기준이 그만큼 서고 고침은 0번. */
    @Test fun judgeSteadyBaselineNoFix() {
        val j = AvJudge()
        var fixes = 0
        val rnd = java.util.Random(1)
        var t = 0L
        while (t < 600_000) {
            val d = 196 + rnd.nextInt(81) - 40 + (if (rnd.nextInt(50) == 0) 90 else 0)
            if (j.onSample(d, t, t, true) != null) fixes++
            t += 100
        }
        assertEquals(0, fixes)
        assertTrue("base ${j.baseMs}", j.baseMs in 186..206)
    }

    /** 기준보다 +250ms 가 3초 이어지면 버림. 기준 전엔 아무것도 안 한다. */
    @Test fun judgeExcessDrops() {
        val j = AvJudge()
        var t = 0L
        while (t < 13_000) { assertNull(j.onSample(200, t, t, true)); t += 100 }
        assertNull(j.onSample(200, t, t, true))
        assertEquals(200, j.baseMs)
        var fix: AvJudge.Fix? = null
        val from = t
        while (fix == null && t < from + 10_000) { t += 100; fix = j.onSample(450, t, t, true) }
        assertEquals(AvJudge.Fix.Drop(250), fix)
        assertTrue(t - from >= 3_000)
    }

    /** 영상이 멈춘 동안의 음의 차이(영상이 늦음)로는 조용함을 끼우지 않는다. 영상이 멀쩡하면 끼운다. */
    @Test fun judgeNoInsertWhileVideoStalled() {
        val j = AvJudge()
        var t = 0L
        while (t <= 13_000) { j.onSample(190, t, t, true); t += 100 }
        val from = t
        while (t < from + 10_000) { assertNull(j.onSample(-1_800, t, t, false)); t += 100 }
        var fix: AvJudge.Fix? = null
        while (fix == null && t < from + 20_000) { fix = j.onSample(-200, t, t, true); t += 100 }
        assertEquals(AvJudge.Fix.Insert(390), fix)
    }

    /** 고친 뒤에도 안 돌아오면 간격이 3→6→12→24→30초로 늘고, 돌아오면 3초로. */
    @Test fun judgeBackoff() {
        val j = AvJudge()
        var t = 0L
        while (t <= 13_000) { j.onSample(200, t, t, true); t += 100 }
        val fixTimes = ArrayList<Long>()
        val end = t + 120_000
        while (t < end) { if (j.onSample(600, t, t, true) != null) fixTimes += t; t += 100 }
        val gaps = fixTimes.zipWithNext { a, b -> b - a }
        assertTrue("gaps $gaps", gaps.size >= 4)
        assertEquals(listOf(6_000L, 12_000L, 24_000L, 30_000L), gaps.take(4).map { (it / 1000) * 1000 })
        assertEquals(30_000L, j.intervalMs)
        // 돌아오면 간격이 3초로
        val until = t + 5_000
        while (t < until) { j.onSample(210, t, t, true); t += 100 }
        assertEquals(3_000L, j.intervalMs)
    }

    /** 영상 건강: 200ms 넘는 빈틈 뒤 1초는 아직 아니다. */
    @Test fun videoHealth() {
        val s = AvSync()
        assertFalse(s.videoHealthy(0))
        var t = 1_000_000L
        repeat(100) { s.onVideoDrawn(t, t); t += 16_667 }
        assertTrue(s.videoHealthy(t))
        assertFalse(s.videoHealthy(t + 250_000)) // 그 뒤 250ms 안 그림
        t += 500_000; s.onVideoDrawn(t, t) // 500ms 빈틈 뒤 다시
        assertFalse(s.videoHealthy(t + 10_000))
        repeat(70) { t += 16_667; s.onVideoDrawn(t, t) }
        assertTrue(s.videoHealthy(t))
    }

    /** 멈춤 뒤 밀린 프레임을 몰아 그리며 늦음이 줄어 가는 동안은 건강하지 않다(프레임 간격은 고르더라도). */
    @Test fun videoCatchingUpIsNotHealthy() {
        val s = AvSync()
        var arrive = 1_000_000L
        var pts = 0L
        repeat(60) { s.onVideoPacket(pts, arrive); s.onVideoDrawn(pts, arrive + 10_000); pts += 16_667; arrive += 16_667 }
        assertTrue(s.videoHealthy(arrive))
        // 1.3초 늦은 프레임부터 120fps 로 몰아 그려 3초에 걸쳐 따라잡는다(빈틈은 없다).
        var drawn = arrive + 1_300_000
        var t = 0
        while (t < 180) {
            s.onVideoDrawn(pts, drawn); pts += 16_667; drawn += 8_333; t++
            if (t in 130..150) assertFalse("t=$t", s.videoHealthy(drawn))
        }
    }

    /** 영상·소리 pts 시계가 달라도(여기선 5초 차이) 흐름마다 기준을 잡아 차이를 잰다. */
    @Test fun avSyncUsesPerStreamOffsets() {
        val s = AvSync()
        assertNull(s.diffMs(0, 0))
        // 망 지연 20ms 로 도착. 영상 pts 는 0 부터, 소리 pts 는 5_000_000 부터.
        for (i in 0 until 50) {
            s.onVideoPacket(i * 16_667L, 20_000 + i * 16_667L)
            s.onAudioPacket(5_000_000 + i * 21_333L, 20_000 + i * 21_333L)
        }
        // 영상은 도착 10ms 뒤 그림. 소리는 도착 80ms 뒤 들림.
        s.onVideoDrawn(49 * 16_667L, 20_000 + 49 * 16_667L + 10_000)
        val now = 2_000_000L
        val playingPts = 5_000_000 + (now - 20_000 - 80_000)
        assertEquals(70, s.diffMs(playingPts, now))
    }

    @Test fun header() {
        assertNull(AudioHeader.disabledReason(0x00616163))
        assertNull(AudioHeader.disabledReason(0x00726177)) // raw(0.5.1)
        assertEquals("raw", AudioHeader.name(0x00726177))
        assertEquals("aac", AudioHeader.name(0x00616163))
        assertEquals("server_disabled", AudioHeader.disabledReason(0))
        assertEquals("server_error", AudioHeader.disabledReason(1))
        assertNull(AudioHeader.disabledReason(0x666c6163)) // flac(0.6.0, 중계기 인코드)
        assertNull(AudioHeader.disabledReason(0x6f707573)) // opus
        assertEquals("flac", AudioHeader.name(0x666c6163))
        assertEquals("opus", AudioHeader.name(0x6f707573))
        assertEquals("codec_12345678", AudioHeader.disabledReason(0x12345678))
    }

    /** OpusHead pre-skip(LE u16, 10~11번) → csd-1 ns. 312샘플 = 6.5ms. */
    @Test fun opusPreSkip() {
        val head = "OpusHead".toByteArray() + byteArrayOf(1, 2, 0x38, 0x01, 0x80.toByte(), 0xbb.toByte(), 0, 0, 0, 0, 0)
        assertEquals(6_500_000L, AudioHeader.opusPreSkipNs(head))
        assertEquals(0L, AudioHeader.opusPreSkipNs(ByteArray(5)))
    }

    /** capture_reset 으로 세션이 닫힐 때 dadb 가 던지는 예외는 닫힘이지 소리 고장이 아니다. */
    @Test fun closedStreamIsNotFailure() {
        assertTrue(AudioHeader.isStreamClosed(java.io.EOFException()))
        assertTrue(AudioHeader.isStreamClosed(IllegalStateException("Not listening for localId: 2113368116")))
        assertFalse(AudioHeader.isStreamClosed(IllegalStateException("codec in wrong state")))
        assertFalse(AudioHeader.isStreamClosed(RuntimeException("x")))
    }

    /** 버퍼를 바꾸는 공개 메서드는 모두 동기화된다: 디코더 스레드(push)와 재생 스레드(pull)가 같이 부른다. */
    @Test fun mutatorsAreSynchronized() {
        val c = AudioRegulator::class.java
        for (m in listOf(
            c.getMethod("push", ShortArray::class.java, Long::class.javaPrimitiveType),
            c.getMethod("pull", ShortArray::class.java, Long::class.javaPrimitiveType),
            c.getMethod("shortFor", Int::class.javaPrimitiveType),
            c.getMethod("dropForSync", Int::class.javaPrimitiveType),
            c.getMethod("insertForSync", Int::class.javaPrimitiveType),
        )) assertTrue(m.name, java.lang.reflect.Modifier.isSynchronized(m.modifiers))
    }

    /** 두 스레드가 동시에 넣고 꺼내도 고리 버퍼가 깨지지 않는다(예외 없음, 수위는 0..용량 안). */
    @Test fun pushAndPullFromTwoThreads() {
        val r = AudioRegulator(targetMs = 40, capacityMs = 200)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val pusher = Thread {
            try {
                var pts = 0L
                val p = pkt(480)
                while (!stop.get()) { r.push(p, pts); pts += 10_000 }
            } catch (t: Throwable) { errors += t }
        }
        val puller = Thread {
            try {
                val out = ShortArray(240 * 2)
                var t = 0L
                while (!stop.get()) {
                    r.pull(out, t++)
                    r.shortFor(240)
                    if (t % 97 == 0L) { r.dropForSync(5); r.insertForSync(5) }
                    val lv = r.levelMs
                    if (lv < 0 || lv > 200) throw AssertionError("level $lv")
                }
            } catch (t: Throwable) { errors += t }
        }
        pusher.start(); puller.start()
        Thread.sleep(1_500)
        stop.set(true)
        pusher.join(5_000); puller.join(5_000)
        assertTrue(errors.joinToString { it.toString() }, errors.isEmpty())
    }
}
