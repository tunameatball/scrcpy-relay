package io.github.tunameatball.scrcpyrelay.vpn

/**
 * 서버에 닿는지 보기와 그 결과 꼴(0.1.24, 1.0.2 부터 닿는지만). VPN 을 켜는 길은 내장 터널([io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedPath])
 * 하나이고, 여기 [ensure] 는 VPN 자동 켜기가 꺼져 있을 때([VpnPath]) 켜지 않고 닿는지만 본다. 화면 일(동의 묻기, 안내)은
 * 부르는 쪽이 [Result] 를 보고 한다. 안드로이드와 떨어져 있어 [Port] 를 가짜로 바꿔 단위 시험으로 순서를 본다.
 *
 * 보기용([Purpose.VIEW])이고 닿았으면 끝에 길 데우기([Warmup])를 한다: VPN 이 막 올라온 길은 RTT 가 1초를 넘는데도
 * TCP connect 가 되어 "닿음" 으로 보였다(0.1.23 실기기 LTE: 켠 직후 핑 평균 1.4초, 영상 2.3초 멈춤).
 */
object WgPath {
    /** [VIEW] 보기(연결·다시 연결): Connect 줄을 남기고 닿으면 길을 데운다. [PROBE] 그 밖의 확인: 줄·데우기 없음. */
    enum class Purpose { VIEW, PROBE }

    enum class Outcome {
        REACHABLE, UNREACHABLE,
        /** 내장 터널(0.3.0): VPN 연결 동의(VpnService.prepare)가 필요하다. 화면이 묻는다. */
        CONSENT_NEEDED,
        /** 내장 터널: 다른 VPN 이 켜져 있는데 서버에 안 닿는다. 바꿀지 화면이 묻는다(안드로이드는 VPN 하나만). */
        SWITCH_NEEDED,
    }

    /** 화면에 보일 단계. [TURNING_ON] 켜는 중, [WARMING] 길 데우는 중. */
    enum class Stage { TURNING_ON, WARMING }

    /**
     * [who] 는 로그 이름(connect, reconnect).
     */
    class Request(
        val who: String,
        val purpose: Purpose,
        val cancelled: () -> Boolean = { false },
        /** 내장 터널: 사용자가 다른 VPN 을 바꾸기로 했다(0.3.0). */
        val allowSwitch: Boolean = false,
        val onStage: (Stage) -> Unit = {},
    )

    /** [firstError] 는 처음 닿는지 볼 때 난 예외. */
    data class Result(val outcome: Outcome, val firstError: Throwable? = null, val warm: Warmup.Result? = null) {
        val reachable get() = outcome == Outcome.REACHABLE
        /** 로그의 wg= 값. */
        val wg: String get() = when (outcome) {
            Outcome.REACHABLE -> "not_needed"
            Outcome.UNREACHABLE -> "unreachable"
            Outcome.CONSENT_NEEDED -> "embedded_consent_needed"
            Outcome.SWITCH_NEEDED -> "embedded_switch_needed"
        }
        /** 어떤 길이었는지(external·direct·embedded·auto_off). */
        var route: String? = null
    }

    /** 안드로이드와 떨어진 조작부. 실제는 [WireGuard.port]. */
    interface Port : Warmup.Clock {
        /** 로그에 쓸 "host=.. port=..". */
        val target: String
        /** TCP 로 닿는지(1.5초). 닿으면 null, 아니면 그 예외(거절 포함, 판단은 [ReachRule]). */
        fun reach(): Throwable?
        /** 지금 VPN 이 켜져 있나(내장 터널 또는 기본 망이 VPN). 거절을 닿음으로 볼지 정한다. */
        fun vpnUp(): Boolean
        /** VPN 이 올라온 지 얼마나 됐는지와 누가 켰는지(app|other). 이 프로세스에서 본 적 없으면 null. */
        fun sinceVpnUp(): Pair<Long, String>?
        fun log(tag: String, fields: String)
    }

    fun ensure(p: Port, req: Request): Result {
        val r = reach(p, req)
        if (req.purpose != Purpose.VIEW || !r.reachable) return r
        val since = p.sinceVpnUp()
        val warm = Warmup.run(p, since?.first, req.cancelled) { req.onStage(Stage.WARMING) }
        p.log("Connect", "warmup ${warm.describe()}${since?.let { " by=${it.second}" } ?: ""} who=${req.who}")
        return r.copy(warm = warm)
    }

    private fun reach(p: Port, req: Request): Result {
        val view = req.purpose == Purpose.VIEW
        val r0 = p.nowMs()
        val raw = p.reach()
        val vpnUp = raw != null && p.vpnUp()
        val first = ReachRule.effective(raw, vpnUp)
        val reachMs = p.nowMs() - r0
        val why = ReachRule.fields(raw, vpnUp)
        if (first == null) {
            if (view) p.log("Connect", "reach ok ${p.target} who=${req.who} ms=$reachMs result=ok$why")
            return Result(Outcome.REACHABLE)
        }
        if (view) p.log("Connect", "reach fail ${p.target} err=${first.javaClass.simpleName} who=${req.who} ms=$reachMs " +
            "result=${io.github.tunameatball.scrcpyrelay.log.Op.resultOf(first)}$why")
        return Result(Outcome.UNREACHABLE, firstError = first)
    }
}

/**
 * 길 데우기(0.1.24). VPN 이 최근 [RECENT_MS] 안에 올라왔으면 같은 TCP connect 를 [INTERVAL_MS] 간격으로 해서 걸린 시간을 잰다.
 * [FAST_MS] 이하가 [NEED_FAST] 번 잇따르면 통과, [MAX_MS] 가 지나면 그냥 통과한다(연결을 막지 않는다).
 */
object Warmup {
    const val RECENT_MS = 15_000L
    const val INTERVAL_MS = 200L
    const val FAST_MS = 150L
    const val NEED_FAST = 2
    const val MAX_MS = 3_000L
    const val PROBE_TIMEOUT_MS = 1_500L

    interface Clock {
        fun nowMs(): Long
        fun sleep(ms: Long)
        /** 데우기 한 번: TCP connect 에 걸린 ms, 실패하면 null. */
        fun probeMs(timeoutMs: Int): Long?
    }

    /** [result] 은 ok|timeout|skipped|cancelled. [samples] 는 잰 ms(실패는 null). */
    data class Result(val result: String, val ms: Long, val samples: List<Long?>, val reason: String) {
        val ran get() = result != "skipped"
        fun describe() = "result=$result ms=$ms samples=${if (samples.isEmpty()) "-" else samples.joinToString(",") { it?.toString() ?: "x" }} reason=$reason"
    }

    /** [sinceUpMs]: VPN 이 올라온 지 지난 ms(모르면 null). [onStart] 는 실제로 데우기 시작할 때 한 번. */
    fun run(c: Clock, sinceUpMs: Long?, cancelled: () -> Boolean = { false }, onStart: () -> Unit = {}): Result {
        if (sinceUpMs == null) return Result("skipped", 0, emptyList(), "no_vpn_up_seen")
        if (sinceUpMs > RECENT_MS) return Result("skipped", 0, emptyList(), "not_recent since_up_ms=$sinceUpMs")
        onStart()
        val reason = "recent_up since_up_ms=$sinceUpMs"
        val t0 = c.nowMs()
        val samples = mutableListOf<Long?>()
        var fast = 0
        while (true) {
            if (cancelled()) return Result("cancelled", c.nowMs() - t0, samples, reason)
            val left = MAX_MS - (c.nowMs() - t0)
            if (left <= 0) return Result("timeout", c.nowMs() - t0, samples, reason)
            val ms = c.probeMs(minOf(left, PROBE_TIMEOUT_MS).toInt())
            samples += ms
            fast = if (ms != null && ms <= FAST_MS) fast + 1 else 0
            if (fast >= NEED_FAST) return Result("ok", c.nowMs() - t0, samples, reason)
            val wait = minOf(INTERVAL_MS, MAX_MS - (c.nowMs() - t0))
            if (wait > 0) c.sleep(wait)
        }
    }
}

/**
 * 연결 거절(ECONNREFUSED)을 "길은 닿음" 으로 볼지(0.6.1). 거절은 누군가 답했다는 뜻이지만 그게 우리 서버인지는 VPN 이 켜져 있을 때만
 * 믿는다. VPN 이 켜져 있으면 중계기만 내려간 것(0.6.0: 다시 연결이 VPN 을 켜려 8초를 기다리던 것)이라 닿음으로,
 * 꺼져 있으면 지금 망(사내 Wi-Fi 의 10.x·방화벽 등)이 답한 것이라 안 닿음으로 보고 터널을 켠다(0.6.0 은 여기서 터널을 켜지 않았다).
 */
object ReachRule {
    fun isRefused(t: Throwable): Boolean =
        t is java.net.ConnectException && (t.message?.contains("ECONNREFUSED") == true || t.message?.contains("Connection refused") == true)

    /** 판단에 쓸 결과: 거절이면서 VPN 이 켜져 있으면 닿음(null), 아니면 [raw] 그대로. */
    fun effective(raw: Throwable?, vpnUp: Boolean): Throwable? = raw?.takeUnless { isRefused(it) && vpnUp }

    /** reach 줄에 붙일 칸: 거절이었으면 ` refused=1 vpn_up=0|1`, 아니면 빈 글. */
    fun fields(raw: Throwable?, vpnUp: Boolean): String =
        if (raw != null && isRefused(raw)) " refused=1 vpn_up=${if (vpnUp) 1 else 0}" else ""
}
