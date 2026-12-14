package io.github.tunameatball.scrcpyrelay.stats

import android.content.Context
import io.github.tunameatball.scrcpyrelay.log.AppLog

/**
 * 보기 세션의 멈춤 줄과 세션 요약(0.1.15~, 0.3.1 에서 ViewerActivity 에서 나눔). 줄 이름·칸은 그대로다(Stall kind=·detail,
 * Session summary). 연결 고리는 패킷·출력·5초 창마다 알려 주고, 세션 끝에 [logSummary] 를 부른다.
 */
class SessionRecorder(
    private val ctx: Context,
    private val closing: () -> Boolean,
    private val maxFps: () -> Int,
    private val decoder: () -> io.github.tunameatball.scrcpyrelay.VideoDecoder?,
    /** 지금 세션의 중계기 세션 id(줄 끝 relay_id=). */
    private val relayId: () -> String = { "-" },
) {
    /** 이 세션의 첫 화면 시각(elapsedRealtime ms). 0 이면 아직 첫 화면 전. 시작 구간 멈춤을 따로 세려고(0.1.21). */
    @Volatile var firstFrameAtMs = 0L
    private val stallLimiter = StallLimiter()

    /** 멈춤 한 줄: 일어난 그 순간을 남긴다(5초 평균으로는 1초 멈춤이 안 보인다). 20줄/5초로 제한. */
    fun stall(kind: String, gapMs: Long, ptsGapMs: Long? = null, extra: String = "") {
        // 끊기를 누른 뒤(화면을 닫는 중)의 빈틈은 멈춤이 아니다.
        if (closing()) return
        val nowMs = android.os.SystemClock.elapsedRealtime()
        // 첫 화면 전·뒤 3초는 연결·디코더가 데워지는 빈틈이라 startup 으로 따로 센다(사용자가 느끼는 끊김이 아니다).
        val startup = StallKind.isStartup(firstFrameAtMs.takeIf { it > 0 }, nowMs)
        val counted = if (startup) "startup" else kind
        synchronized(stallCount) {
            stallCount[counted] = (stallCount[counted] ?: 0) + 1
            stallTotalMs[counted] = (stallTotalMs[counted] ?: 0L) + gapMs
        }
        val (ok, droppedBefore) = stallLimiter.allow(nowMs)
        if (!ok) return
        val pts = if (kind == "render") "" else " pts_gap_ms=${ptsGapMs ?: "-"}"
        val shownKind = if (startup) "startup cause=$kind" else kind
        AppLog.i("Stall", "kind=$shownKind gap_ms=$gapMs$pts fps_setting=${maxFps()} ${io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.brief}" +
            (if (extra.isNotEmpty()) " $extra" else "") +
            (if (droppedBefore > 0) " dropped_prev_window=$droppedBefore" else "") + " relay_id=${relayId()}")
        // 자세히: 지난 2초 패킷 도착, 디코더 입력 줄·출력 대기, 직전 1초 터치 수 — "안 왔다 / 몰려 왔다 / 디코더가 막혔다" 를 가르려고.
        val now = android.os.SystemClock.elapsedRealtimeNanos()
        val w = packetHistory.window(now)
        val d = decoder()
        val touches = synchronized(touchTimes) { touchTimes.count { now - it <= 1_000_000_000L } }
        AppLog.i("Stall", "detail kind=$counted pkts_2s=${w.count} bytes_2s=${w.bytes} max_gap_ms=${w.maxGapMs} " +
            "top_gaps_ms=${w.topGapsMs.joinToString(",").ifEmpty { "-" }} " +
            "dec_in_queue=${d?.inQueueNow() ?: "-"} dec_since_out_ms=${d?.msSinceLastOutput() ?: "-"} touch_1s=$touches")
    }

    /**
     * 세션이 멈춘 채 끝났다: 다음 패킷이 오지 않아 [stall] 로 세지 못한 마지막 빈틈을 한 번 센다(요약의 stall_* 에 든다).
     * 끊기를 누른 뒤에도 센다 — 멈춰서 끊었을 수 있다. 줄 제한은 거치지 않는다(세션마다 많아야 한 줄).
     * 줄: `Stall open_at_end gap_ms= kind=<센 종류> reason=<세션 끝 까닭> …`. 종류는 pts 를 몰라 net(첫 화면 전·뒤 3초면 startup).
     */
    fun openAtEnd(gapMs: Long, reason: String, extra: String) {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val counted = if (StallKind.isStartup(firstFrameAtMs.takeIf { it > 0 }, nowMs)) "startup" else StallKind.classify(gapMs, null)
        synchronized(stallCount) {
            stallCount[counted] = (stallCount[counted] ?: 0) + 1
            stallTotalMs[counted] = (stallTotalMs[counted] ?: 0L) + gapMs
        }
        val d = decoder()
        AppLog.i("Stall", "open_at_end gap_ms=$gapMs kind=$counted reason=${AppLog.q(reason)} fps_setting=${maxFps()} ${io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.brief} " +
            "dec_since_out_ms=${d?.msSinceLastOutput() ?: "-"} $extra relay_id=${relayId()}")
    }

    /** 마지막으로 패킷이 오래 안 온 빈틈(elapsedRealtimeNanos). render 멈춤에서 이 몫을 뺀다(0.1.26). */
    @Volatile private var netGapStartNs = 0L
    @Volatile private var netGapEndNs = 0L

    /** 디코더 출력 스레드: 화면 빈틈 중 패킷 빈틈과 겹치지 않은 몫이 임계값을 넘을 때만 render 멈춤으로 센다. */
    fun renderGap(gapMs: Long) {
        val end = android.os.SystemClock.elapsedRealtimeNanos()
        val own = StallKind.renderOnlyMs(end - gapMs * 1_000_000, end, netGapStartNs, netGapEndNs)
        if (own >= io.github.tunameatball.scrcpyrelay.VideoDecoder.RENDER_GAP_STALL_MS) stall("render", gapMs)
        else synchronized(stallCount) { stallCount["render_in_net"] = (stallCount["render_in_net"] ?: 0) + 1 }
    }

    // ── 세션 요약(0.1.15) ──
    val packetHistory = PacketHistory()
    @Volatile private var sessionGaps = MsHistogram()
    @Volatile private var lastOutNs = 0L
    private val stallCount = HashMap<String, Int>()
    private val stallTotalMs = HashMap<String, Long>()
    private var rssiAcc = MinAvg()
    private var dbmAcc = MinAvg()
    private var fpsSum = 0.0
    private var fpsN = 0
    private var fpsMin = Double.MAX_VALUE
    private var bytesTotal = 0L
    private var srcGapTotal = 0L
    /** 세션 동안 본 망 종류(차례대로, 겹침 없이). 바뀌었으면 `wifi>cell` 꼴. */
    private val netSeen = LinkedHashSet<String>()
    /** 터치 시각(직전 1초 터치 수를 멈춤 줄에). 터치 처리 스레드가 넣는다. */
    val touchTimes = ArrayDeque<Long>()

    /** 새 세션 시작. */
    fun reset() {
        sessionGaps = MsHistogram()
        lastOutNs = 0L
        synchronized(stallCount) { stallCount.clear(); stallTotalMs.clear() }
        rssiAcc = MinAvg()
        dbmAcc = MinAvg()
        fpsSum = 0.0; fpsN = 0; fpsMin = Double.MAX_VALUE
        bytesTotal = 0L; srcGapTotal = 0L
        netSeen.clear()
    }

    fun accumulateWindow(renderFps: Double, bytes: Long, srcGaps: Int, net: String) {
        netSeen += net
        if (!renderFps.isNaN()) { fpsSum += renderFps; fpsN++; if (renderFps < fpsMin) fpsMin = renderFps }
        bytesTotal += bytes
        srcGapTotal += srcGaps
        io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.lastRssi?.let { rssiAcc.add(it) }
        io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.lastDbm?.let { dbmAcc.add(it) }
    }

    /** 세션 끝 요약 한 줄. 5초 창 단위로 모은 값이라 5초 못 간 세션은 fps·bytes 가 비거나 0 이다. */
    fun logSummary(lengthMs: Long, frames: Long, video: String, audio: String) {
        val g = synchronized(sessionGaps) { sessionGaps.summary() }
        val stalls = synchronized(stallCount) {
            listOf("render", "net", "src", "startup").joinToString(" ") { k -> "stall_${k}_n=${stallCount[k] ?: 0} stall_${k}_ms=${stallTotalMs[k] ?: 0}" }
        }
        val f = Fmt::d1
        val net = if (netSeen.isEmpty()) NetKind.of(io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.brief) else netSeen.joinToString(">")
        AppLog.i("Session", "summary length_ms=$lengthMs frames=$frames net=$net fps_avg=${if (fpsN > 0) f(fpsSum / fpsN) else "-"} " +
            "fps_min=${if (fpsN > 0) f(fpsMin) else "-"} $stalls stall_render_in_net_n=${synchronized(stallCount) { stallCount["render_in_net"] ?: 0 }} bytes=$bytesTotal src_gap_n=$srcGapTotal " +
            "render_gap_p50_ms=${g?.first ?: "-"} render_gap_p95_ms=${g?.second ?: "-"} render_gap_max_ms=${g?.third ?: "-"} " +
            "rssi=${AppLog.q(rssiAcc.text())} dbm=${AppLog.q(dbmAcc.text())} fps_setting=${maxFps()} adb_open_n=0 ${tunnelSummary()} $video $audio relay_id=${relayId()}")
    }

    /** 내장 터널 통계 기준(보기 시작 때). */
    @Volatile private var tunnelBase: Triple<Long, Long, Long>? = null

    /** 보기 시작 때 내장 터널 바이트 기준을 잡는다(요약의 tunnel_rx/tx 는 그 뒤 몫). */
    fun markTunnelBase() { tunnelBase = io.github.tunameatball.scrcpyrelay.vpn.VpnPath.statsBase(ctx) }

    /** 디코더 출력 한 장(그림 간격 분포). */
    fun onOutput(atNs: Long) {
        if (lastOutNs > 0) sessionGaps.add((atNs - lastOutNs) / 1_000_000)
        lastOutNs = atNs
    }

    /** 패킷이 오래 안 온 빈틈을 적는다(render 멈춤에서 이 몫을 뺀다). */
    fun markNetGap(startNs: Long, endNs: Long) { netGapStartNs = startNs; netGapEndNs = endNs }

    private fun tunnelSummary(): String = io.github.tunameatball.scrcpyrelay.vpn.VpnPath.summaryField(ctx, tunnelBase)
}
