package io.github.tunameatball.scrcpyrelay.audio

/**
 * 소리 지연 줄이기(0.1.23, 지연만 줄인다). 실기기 0.1.22 LTE: av_parts 소리 300~360ms 중 AudioTrack 100ms·버퍼 113~180ms(목표 100).
 * 순수 함수라 JVM 시험에서 돈다.
 */

/**
 * 흔들림 목표 버퍼를 스스로 맞춘다(고정 Wi-Fi 60·셀룰러 100 을 바꿈).
 * - 시작: Wi-Fi 50, 셀룰러 70.
 * - underrun 이면 +20ms(2초에 한 번까지), 최대 200. 다만 그 underrun 을 만든 빈틈(최근 1초 도착 간격 최대)이 200ms 를 넘으면 올리지 않는다 —
 *   어떤 목표로도 못 덮는 멈춤이라 올려 봐야 지연만 는다(에뮬레이터: 267~305ms 빈틈마다 +20 해 2분 만에 50→200). 그런 underrun 은
 *   '30초 안정' 셈도 다시 시작하지 않는다. underrun 은 빈틈이 시작될 때 나고 그 빈틈 길이는 다음 패킷이 와야 알므로,
 *   부르는 쪽([UnderrunJudge])이 다음 패킷까지 기다렸다가 그 빈틈을 넘겨 준다.
 * - 30초 동안 underrun 이 없으면 −10ms(30초에 한 번), 바닥 40.
 * - 최근 오디오 도착 간격 p95 × 1.2 아래로는 내리지 않는다(그보다 낮으면 그만큼 올린다).
 * - 배운 바닥(0.5.0): 목표 T 에서 underrun 이 나 올렸으면 T+10 아래로는 내리지 않는다. 이 바닥은 마지막으로 배운 뒤 5분마다 −10 씩
 *   풀리고, 3분 동안 80ms 넘는 도착 빈틈이 없으면 통째로 없앤다(LTE→Wi-Fi 로 바뀐 뒤 높은 목표가 남지 않게).
 *   까닭: 실기기 LTE(udp 14.6분 기록)는 100~123ms 빈틈이 1~2분마다 오는데, 30초마다 −10 이 그보다 빨라 목표가 그 빈틈을 못 덮는
 *   곳까지 내려가 underrun → +20 → 다시 내림을 되풀이했다(14.6분에 바뀜 36·underrun 13). 같은 줄을 되살린 시험([JitterReplay])에서
 *   바뀜 33.6→10.0, underrun 11.6→4.4, 목표 평균 77→93ms. Wi-Fi(05:43, 빈틈 최대 52ms)는 underrun 이 없어 그대로다.
 */
class TargetController(
    initialMs: Int,
    private val learnAboveMs: Int = LEARN_ABOVE_MS,
    private val learnHoldMs: Long = LEARN_HOLD_MS,
    private val learnQuietMs: Long = LEARN_QUIET_MS,
) {
    data class Change(val fromMs: Int, val toMs: Int, val why: String)

    var targetMs: Int = initialMs.coerceIn(FLOOR_MS, CEIL_MS); private set
    /** underrun 으로 배운 바닥(0 이면 없음). */
    var learnedFloorMs: Int = 0; private set
    private var lastUp = Long.MIN_VALUE / 2
    private var lastUnderrun = Long.MIN_VALUE / 2
    private var lastDown = Long.MIN_VALUE / 2
    private var lastLearn = Long.MIN_VALUE / 2
    private var lastSpike = Long.MIN_VALUE / 2
    private var started = false

    /** 재생 스레드가 underrun 을 셀 때. [recentGapMaxMs] 는 최근 1초 도착 간격 최대(모르면 null). 올렸으면 Change. */
    fun onUnderrun(nowMs: Long, recentGapMaxMs: Int? = null): Change? {
        if (recentGapMaxMs != null && recentGapMaxMs > CEIL_MS) return null
        lastUnderrun = nowMs
        if (nowMs - lastUp < UP_COOLDOWN_MS || targetMs >= CEIL_MS) return null
        lastUp = nowMs
        learnedFloorMs = maxOf(learnedFloorMs, minOf(targetMs + learnAboveMs, CEIL_MS))
        lastLearn = nowMs
        return set(targetMs + UP_STEP_MS, "up_underrun")
    }

    /**
     * 자주(수백 ms 마다) 부른다. [gapP95Ms] 는 최근 도착 간격 p95(모르면 null), [gapMaxMs] 는 지난 부름 뒤 도착 간격 최대(모르면 null,
     * 배운 바닥을 없앨 조용함을 보는 데만 쓴다).
     */
    fun tick(nowMs: Long, gapP95Ms: Int?, gapMaxMs: Int? = null): Change? {
        if (!started) { started = true; lastUnderrun = nowMs; lastDown = nowMs }
        if (gapMaxMs != null && gapMaxMs >= SPIKE_GAP_MS) lastSpike = nowMs
        if (learnedFloorMs > 0 && nowMs - maxOf(lastSpike, lastLearn) >= learnQuietMs) learnedFloorMs = 0
        if (learnedFloorMs > 0 && nowMs - lastLearn >= learnHoldMs) {
            lastLearn = nowMs
            learnedFloorMs = if (learnedFloorMs - DOWN_STEP_MS <= FLOOR_MS) 0 else learnedFloorMs - DOWN_STEP_MS
        }
        val gapFloor = gapP95Ms?.let { kotlin.math.ceil(it * GAP_FACTOR).toInt() } ?: 0
        val floor = maxOf(FLOOR_MS, minOf(gapFloor, CEIL_MS))
        if (targetMs < floor) return set(floor, "up_gap")
        val downTo = maxOf(floor, learnedFloorMs)
        if (nowMs - lastUnderrun >= STABLE_MS && nowMs - lastDown >= STABLE_MS && targetMs > downTo) {
            lastDown = nowMs
            return set(maxOf(targetMs - DOWN_STEP_MS, downTo), "down_stable")
        }
        return null
    }

    private fun set(ms: Int, why: String): Change? {
        val to = ms.coerceIn(FLOOR_MS, CEIL_MS)
        if (to == targetMs) return null
        val c = Change(targetMs, to, why)
        targetMs = to
        return c
    }

    companion object {
        const val INIT_WIFI_MS = 50
        const val INIT_CELL_MS = 70
        const val FLOOR_MS = 40
        const val CEIL_MS = 200
        const val UP_STEP_MS = 20
        const val DOWN_STEP_MS = 10
        const val UP_COOLDOWN_MS = 2_000L
        const val STABLE_MS = 30_000L
        const val GAP_FACTOR = 1.2
        /** 배운 바닥 = underrun 난 목표 + 이만큼. */
        const val LEARN_ABOVE_MS = 10
        /** 배운 바닥이 −10 풀리는 간격(새로 배우면 다시 센다). */
        const val LEARN_HOLD_MS = 300_000L
        /** 이만큼 [SPIKE_GAP_MS] 넘는 빈틈이 없으면 배운 바닥을 없앤다. 실기기 LTE 두 세션에서 80ms 넘는 빈틈 사이는 길어야 150초였다. */
        const val LEARN_QUIET_MS = 180_000L
        /** LTE 빈틈(84~123ms)과 Wi-Fi 흔들림(최대 52ms)을 가르는 값. */
        const val SPIKE_GAP_MS = 80

        /** DeviceMonitor.brief 의 transport 로 시작 목표를 정한다. */
        fun initialFor(brief: String): Int = if (io.github.tunameatball.scrcpyrelay.stats.NetKind.of(brief) == "cell") INIT_CELL_MS else INIT_WIFI_MS
    }
}

/** 최근 [windowMs] 의 오디오 패킷 도착 간격 p95. */
class GapWindow(private val windowMs: Long = 10_000) {
    private val t = ArrayDeque<Long>()
    private val g = ArrayDeque<Int>()

    @Synchronized fun add(nowMs: Long, gapMs: Int) {
        t.addLast(nowMs); g.addLast(gapMs)
        while (t.isNotEmpty() && nowMs - t.first() > windowMs) { t.removeFirst(); g.removeFirst() }
    }

    /** 마지막 패킷 도착 시각(ms). 없으면 null. */
    @Synchronized fun lastAt(): Long? = t.lastOrNull()

    /** [sinceMs] 뒤 간격 최대. 없으면 null. */
    @Synchronized fun maxSince(sinceMs: Long): Int? {
        var m: Int? = null
        for (i in t.indices) if (t[i] >= sinceMs) m = maxOf(m ?: 0, g[i])
        return m
    }

    /** 표본이 [minSamples] 보다 적으면 null. */
    @Synchronized fun p95(minSamples: Int = 50): Int? {
        if (g.size < minSamples) return null
        return io.github.tunameatball.scrcpyrelay.stats.Quantile.ofInts(g, 95)
    }
}

/**
 * AudioTrack 버퍼 크기. 용량은 늘 100ms 로 만들고, 저지연(perf=1)이면 쓰는 크기(setBufferSizeInFrames)를 ~20ms 로 줄인다.
 * 테스트 폰은 getMinBufferSize 가 19240바이트 = 100ms 라 "그 두 배" 는 200ms 가 된다 — 그래서 하드웨어 한 번 분량(burst,
 * PROPERTY_OUTPUT_FRAMES_PER_BUFFER)의 두 배와 20ms 중 큰 것을 쓴다. underrun 이 나면 두 배씩 늘려 용량까지.
 */
object TrackBuffer {
    const val CAPACITY_MS = 100
    const val LOW_LATENCY_MS = 20

    fun capacityFrames(sampleRate: Int, minBufFrames: Int): Int = maxOf(minBufFrames, sampleRate * CAPACITY_MS / 1000)

    /** 처음 쓸 크기(프레임). perf 1 = 저지연을 받음. */
    fun initialFrames(perf: Int, sampleRate: Int, burstFrames: Int?, capacity: Int): Int =
        if (perf != 1) capacity
        else maxOf(sampleRate * LOW_LATENCY_MS / 1000, 2 * (burstFrames ?: 0)).coerceAtMost(capacity)

    /** underrun 이면 다음 크기. 이미 용량이면 null. */
    fun onUnderrun(current: Int, capacity: Int): Int? = if (current >= capacity) null else minOf(current * 2, capacity)

    /**
     * 조절기가 비어 갈 때 AudioTrack 큐가 이만큼(프레임) **넘게** 남았으면 조용함을 넣지 않고 기다린다(0.6.2, hold).
     * 출력이 다음에 가져갈 한 번(burst 2개)이나 재생 스레드 두 덩어리 중 큰 것을 남기면 AudioTrack 자신은 비지 않는다.
     * 큐는 쓰는 크기까지만 차므로 쓰는 크기 − 한 덩어리를 넘지 않게 한다(그래야 켜질 수 있다). 0.6.0 의 20ms([HOLD_MAX_MS])보다 높이지 않는다:
     * 쓰는 크기 100ms·burst 22.7ms 인 에뮬레이터에서 20ms 로 track underrun 0 이었고, 45ms 로 올리니 hold 가 덜 켜져 underrun 이 늘었다(A/B).
     * 0.6.0 의 고정 20ms 는 쓰는 크기가 20ms 인 테스트 폰(BT·스피커)에서 큐가 늘 18~20ms 라 한 번도 켜지지 않았다(aud_hold_ms 늘 0).
     */
    fun holdMinFrames(bufFrames: Int, burstFrames: Int?, chunkFrames: Int, sampleRate: Int = 48_000): Int =
        maxOf(2 * (burstFrames ?: 0), 2 * chunkFrames)
            .coerceAtMost(sampleRate * HOLD_MAX_MS / 1000)
            .coerceAtMost(bufFrames - chunkFrames)
            .coerceAtLeast(chunkFrames)

    /** hold 문턱의 위(0.6.0 의 고정값). */
    const val HOLD_MAX_MS = 20
}

/**
 * underrun 이 '덮을 수 있는 흔들림' 인지 '멈춤' 인지 가른다. underrun 은 빈틈이 시작될 때 나서, 그때 본 최근 간격은 정상(~21ms)이다
 * (에뮬레이터: underrun 뒤 100~300ms 에 몰려 와 drop, Stall 260~550ms). 그래서 underrun 뒤 첫 패킷이 오면 그 사이 가장 긴 간격으로
 * 판단하고, 1초가 넘도록 안 오면 멈춤으로 본다.
 */
class UnderrunJudge(private val giveUpMs: Long = 1_000) {
    private var pendingAt = -1L

    fun onUnderrun(nowMs: Long) { if (pendingAt < 0) pendingAt = nowMs }

    /**
     * 자주 부른다. [lastArrivalMs] 는 마지막 패킷 도착, [gapMaxSince] 는 그 시각 뒤 간격 최대를 주는 함수.
     * 판단이 섰으면 (underrun 시각, 빈틈 ms — 멈춤이면 Int.MAX_VALUE), 아직이면 null.
     */
    fun poll(nowMs: Long, lastArrivalMs: Long?, gapMaxSince: (Long) -> Int?): Pair<Long, Int>? {
        val at = pendingAt
        if (at < 0) return null
        if (lastArrivalMs != null && lastArrivalMs > at) {
            pendingAt = -1
            return at to (gapMaxSince(at) ?: 0)
        }
        if (nowMs - at > giveUpMs) { pendingAt = -1; return at to Int.MAX_VALUE }
        return null
    }
}

/** AudioTrack 출력 지연 셈(0.1.25). */
object OutputLatency {
    fun ms(frames: Long, sampleRate: Int): Int = (frames * 1000 / sampleRate).toInt()

    /**
     * 써 넣은 프레임 중 아직 스피커로 나가지 않은 양(ms). 타임스탬프는 (재생 위치, 그때 nanoTime) 짝이라 지금까지 흐른 만큼 재생 위치를 앞당긴다.
     * 음수(타임스탬프가 앞섬)는 0.
     */
    fun playMs(written: Long, tsFrame: Long, tsNanoTime: Long, nowNanoTime: Long, sampleRate: Int): Int {
        val played = tsFrame + (nowNanoTime - tsNanoTime) * sampleRate / 1_000_000_000L
        return ms((written - played).coerceAtLeast(0), sampleRate)
    }

    fun perfName(mode: Int): String = when (mode) {
        android.media.AudioTrack.PERFORMANCE_MODE_NONE -> "none"
        android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY -> "low_latency"
        android.media.AudioTrack.PERFORMANCE_MODE_POWER_SAVING -> "power_saving"
        else -> "?$mode"
    }
}
