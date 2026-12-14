package io.github.tunameatball.scrcpyrelay.stats

/**
 * 전송 개선 전후를 견줄 영상 수치(0.1.25). 수신·디코드 경로에서 부르므로 프레임마다 할당하지 않는다(고정 고리·히스토그램).
 *
 * 1. 도착 지연: offset = 도착 시각 − pts. 최근 10초 offset 최솟값을 기준으로 delay = offset − 기준. 서버·폰 시계 차이와
 *    드리프트는 기준에 들어가 지워진다. 프레임이 온 때만 세므로 정지 화면(서버가 프레임을 안 냄 = src 멈춤)은 지연에 들지 않는다.
 *    100ms 넘게 늦은 프레임 비율(late100)은 텐센트 NSDI 논문의 멈춤 셈법이다.
 * 2. 키프레임·프레임 크기: 키프레임 시각·크기, 창 최대 프레임 크기. net 멈춤 줄에 직전 키프레임에서 지난 시간을 붙인다.
 * 3. 디코드→표시: 디코더 입력 시각(System.nanoTime) → setOnFrameRenderedListener 의 표시 시각. 콜백은 늦거나 빠질 수 있어 받은 수도 낸다.
 *
 * 스레드: onPacket·onDecoderInput 은 읽기 스레드, onRendered 는 표시 콜백 스레드, 창·요약 꺼내기는 읽기 스레드.
 */
class StreamMeter {
    // 1. 도착 지연(µs). 기준은 읽기 스레드만 만진다.
    private val baseline = SlidingMin(BASELINE_WINDOW_US)
    private val delayWin = Samples(overAt = LATE_US)
    private val delaySession = MsHistogram()
    private var delayMaxUs = 0L

    // 2. 키프레임·크기(읽기 스레드만)
    @Volatile private var lastKeyNs = 0L
    @Volatile private var lastKeyBytes = 0
    private var winFrameMax = 0
    private var winKeyN = 0
    private var winKeyMax = 0
    private var keyN = 0
    private var keyFlagN = 0
    private var keyGapSumMs = 0L
    private var keyGapN = 0
    private var lastKeyGapMs = -1L
    private var keyMax = 0
    private var frameMax = 0

    // 3. 디코드→표시(µs)
    private val inTimes = PtsTimes()
    private val dispWin = Samples()
    private val dispSession = MsHistogram()

    /** 새 인코딩 세션(메타 패킷·다시 연결): pts 가 새로 시작할 수 있어 기준과 키프레임 시각을 끊는다. 세션 누계는 남긴다. */
    fun resetTimeline() {
        baseline.reset()
        lastKeyNs = 0L
        inTimes.clear()
    }

    /** 프레임 패킷(설정 패킷 제외)을 다 읽은 순간. [key] 는 키프레임(헤더 플래그 또는 IDR NAL), [keyFlag] 는 헤더 플래그만. */
    fun onPacket(ptsUs: Long, arrivalNs: Long, bytes: Int, key: Boolean, keyFlag: Boolean) {
        val offset = arrivalNs / 1000 - ptsUs
        baseline.add(offset, arrivalNs / 1000)
        val delay = offset - (baseline.get() ?: offset)
        delayWin.add(delay)
        delaySession.add(delay / 1000)
        if (delay > delayMaxUs) delayMaxUs = delay

        if (bytes > winFrameMax) winFrameMax = bytes
        if (bytes > frameMax) frameMax = bytes
        if (key) {
            winKeyN++; keyN++
            if (keyFlag) keyFlagN++
            if (bytes > winKeyMax) winKeyMax = bytes
            if (bytes > keyMax) keyMax = bytes
            if (lastKeyNs > 0) {
                lastKeyGapMs = (arrivalNs - lastKeyNs) / 1_000_000
                keyGapSumMs += lastKeyGapMs; keyGapN++
            }
            lastKeyNs = arrivalNs; lastKeyBytes = bytes
        }
    }

    fun onDecoderInput(ptsUs: Long, nanoTime: Long) = inTimes.put(ptsUs, nanoTime)

    /** 표시 시각을 콜백이 준 값으로 잰 수와, 시계가 달라 콜백이 온 시각으로 잰 수(에뮬레이터 goldfish 는 다른 시계를 준다). */
    @Volatile private var clockRender = 0L
    @Volatile private var clockCallback = 0L

    /** [nanoTime] 은 콜백이 준 표시 시각, [nowNs] 는 콜백이 온 지금(System.nanoTime). */
    fun onRendered(ptsUs: Long, nanoTime: Long, nowNs: Long = System.nanoTime()) {
        val inNs = inTimes.find(ptsUs)
        if (inNs < 0) return
        // 표시 시각은 System.nanoTime 시계여야 한다. 5초 넘게 어긋나면 다른 시계라 콜백이 온 시각을 쓴다(그만큼 늦게 잰다).
        val at = if (kotlin.math.abs(nowNs - nanoTime) < CLOCK_SANE_NS) { clockRender++; nanoTime } else { clockCallback++; nowNs }
        val us = (at - inNs) / 1000
        dispWin.add(us)
        dispSession.add(us / 1000)
    }

    /** Stall 줄 꼬리: 멈춤이 시작된 [gapStartNs] 에 직전 키프레임에서 지난 ms 와 그 크기. 키프레임을 아직 못 봤으면 `-`. */
    fun stallKeyFields(gapStartNs: Long, endIsKey: Boolean): String {
        val k = lastKeyNs
        val since = if (k > 0 && gapStartNs >= k) ((gapStartNs - k) / 1_000_000).toString() else "-"
        return "since_key_ms=$since key_bytes=${if (k > 0) lastKeyBytes.toString() else "-"} end_is_key=$endIsKey"
    }

    /** Stats 줄 조각(5초 창). 창 셈을 비운다. 칸 차례는 [WINDOW_FIELDS]. */
    fun windowFields(): String {
        val d = delayWin.drain()
        val r = dispWin.drain()
        val s = "delay_p50_ms=${ms(d?.p50)} delay_p95_ms=${ms(d?.p95)} delay_max_ms=${ms(d?.max)} " +
            "late100_pct=${d?.let { Fmt.d1(it.over * 100.0 / it.n) } ?: "-"} " +
            "frame_max_bytes=$winFrameMax kf_n=$winKeyN kf_max_bytes=$winKeyMax kf_gap_ms=${lastKeyGapMs.takeIf { it >= 0 } ?: "-"} " +
            "disp_p50_ms=${ms(r?.p50)} disp_p95_ms=${ms(r?.p95)} disp_max_ms=${ms(r?.max)} disp_n=${r?.n ?: 0}"
        winFrameMax = 0; winKeyN = 0; winKeyMax = 0
        return s
    }

    /** Session summary 조각. 칸 차례는 [SUMMARY_FIELDS]. */
    fun summaryFields(): String {
        val d = delaySession.summary()
        val r = dispSession.summary()
        val n = delaySession.count()
        val late = delaySession.countOver(LATE_US / 1000)
        return "delay_p50_ms=${d?.first ?: "-"} delay_p95_ms=${d?.second ?: "-"} delay_max_ms=${if (n > 0) delayMaxUs / 1000 else "-"} " +
            "late100_pct=${if (n > 0) Fmt.d1(late * 100.0 / n) else "-"} late100_n=$late " +
            "kf_n=$keyN kf_flag_n=$keyFlagN kf_gap_avg_ms=${if (keyGapN > 0) keyGapSumMs / keyGapN else "-"} " +
            "kf_max_bytes=$keyMax frame_max_bytes=$frameMax " +
            "disp_p50_ms=${r?.first ?: "-"} disp_p95_ms=${r?.second ?: "-"} disp_n=${dispSession.count()} " +
            "disp_clock=${when { clockRender == 0L && clockCallback == 0L -> "-"; clockCallback == 0L -> "render"; clockRender == 0L -> "callback"; else -> "mixed" }}"
    }

    companion object {
        const val BASELINE_WINDOW_US = 10_000_000L
        /** 이보다 늦게 온 프레임을 멈춤으로 센다(µs). */
        const val LATE_US = 100_000L
        const val CLOCK_SANE_NS = 5_000_000_000L

        val WINDOW_FIELDS = listOf("delay_p50_ms", "delay_p95_ms", "delay_max_ms", "late100_pct", "frame_max_bytes", "kf_n",
            "kf_max_bytes", "kf_gap_ms", "disp_p50_ms", "disp_p95_ms", "disp_max_ms", "disp_n")
        val SUMMARY_FIELDS = listOf("delay_p50_ms", "delay_p95_ms", "delay_max_ms", "late100_pct", "late100_n", "kf_n", "kf_flag_n",
            "kf_gap_avg_ms", "kf_max_bytes", "frame_max_bytes", "disp_p50_ms", "disp_p95_ms", "disp_n", "disp_clock")

        private fun ms(us: Long?): String = us?.let { Fmt.d1(it / 1000.0) } ?: "-"
    }
}
