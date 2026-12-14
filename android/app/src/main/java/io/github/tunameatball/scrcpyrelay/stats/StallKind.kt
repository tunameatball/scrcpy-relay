package io.github.tunameatball.scrcpyrelay.stats

/**
 * 영상 패킷 멈춤의 까닭 가르기(0.1.21). 도착 간격이 길 때, 그 사이 프레임 시각(pts) 간격도 길면 서버가 프레임을 안 만든 것(src),
 * pts 는 촘촘한데 늦게 왔으면 망이 붙잡은 것(net). scrcpy 인코더는 화면이 멈춰도 100ms 마다 프레임을 되풀이하므로
 * pts 간격은 보통 ~117ms 이하다. 0.1.20 실기기: `Stall kind=net gap_ms=1006` 인데 src_max_ms=950 — 앱이 차갑게
 * 시작하며 서버 디스크·CPU 가 차 인코더가 멈춘 것이었다.
 */
object StallKind {
    /** pts 간격이 도착 간격의 이만큼 이상이면 서버 쪽. */
    const val SRC_SHARE = 0.7

    /** 첫 화면 뒤 이 시간까지의 멈춤은 연결·디코더가 데워지는 빈틈이다(0.1.21). */
    const val STARTUP_MS = 3_000L

    /**
     * 세션 시작 구간인지. [firstFrameAtMs] 는 이 세션 첫 화면 시각(없으면 null = 아직 첫 화면 전).
     * 실기기: 세션 대부분이 첫 화면 앞 2초~뒤 5초에 0.26~0.53초 멈춤 하나로 시작했다.
     * capture_reset 으로 다시 붙으면 새 세션이라 다시 첫 화면부터 센다.
     */
    fun isStartup(firstFrameAtMs: Long?, nowMs: Long): Boolean =
        firstFrameAtMs == null || nowMs - firstFrameAtMs < STARTUP_MS

    /**
     * 화면 빈틈 [renderStartNs, renderEndNs) 에서 패킷이 안 온 빈틈 [netStartNs, netEndNs) 과 겹친 부분을 뺀 ms(0.1.26).
     * 패킷이 안 와서 화면도 못 바뀐 것은 net·src 멈춤이 이미 셌다. 남은 몫이 임계값을 넘을 때만 render 멈춤이다
     * (실기기 0.1.25: net 멈춤 24번이 모두 render 로 한 번 더 찍혀 summary 가 같은 사건을 두 번 셌다).
     */
    fun renderOnlyMs(renderStartNs: Long, renderEndNs: Long, netStartNs: Long, netEndNs: Long): Long {
        val overlap = (minOf(renderEndNs, netEndNs) - maxOf(renderStartNs, netStartNs)).coerceAtLeast(0)
        return (renderEndNs - renderStartNs - overlap) / 1_000_000
    }

    /**
     * 도착 빈틈 중 앱이 읽지 않고 바빴던 ms(0.5.0, Stall 줄의 app_busy_ms). 앞 패킷을 읽은 때([lastArrivalNs])부터 다음 readPacket 을
     * 부른 때([readCallNs])까지다. 이 동안은 앞 패킷 처리(첫 IDR 이면 디코더 만들기)라 망 탓이 아니다. 패킷은 udp-recv 큐·TCP 버퍼에서 기다린다.
     * 실기기 0.3.1: startup cause=net gap_ms=717 이 실은 디코더 만들기 713ms 였다. 앞 패킷이 없으면 "-".
     */
    fun appBusyMs(lastArrivalNs: Long, readCallNs: Long): String =
        if (lastArrivalNs <= 0) "-" else ((readCallNs - lastArrivalNs).coerceAtLeast(0) / 1_000_000).toString()

    /**
     * [ptsGapMs] 가 null 이면(설정 패킷·세션 처음) 망으로 본다. [lossFreeze] = 이 빈틈이 UDP 손실로 얼었다가 키로 풀린 것:
     * 버린 프레임 탓에 pts 간격도 길어 src 로 보이지만 원천은 프레임을 냈다 — loss.
     */
    fun classify(arrivalGapMs: Long, ptsGapMs: Long?, lossFreeze: Boolean = false): String = when {
        lossFreeze -> "loss"
        ptsGapMs != null && arrivalGapMs > 0 && ptsGapMs >= arrivalGapMs * SRC_SHARE -> "src"
        else -> "net"
    }
}
