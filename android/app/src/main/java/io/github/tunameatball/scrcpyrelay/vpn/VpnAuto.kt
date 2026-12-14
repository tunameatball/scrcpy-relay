package io.github.tunameatball.scrcpyrelay.vpn

import android.content.Context
import android.os.SystemClock
import io.github.tunameatball.scrcpyrelay.log.AppLog

/**
 * VPN 자동 켜기(1.0.2): 앱 설정의 VPN 이 켜져 있으면 앱을 열 때 켠다. 처음 깔면 꺼져 있고(설정이 있어도),
 * 설정을 가져와도 저절로 켜지 않는다. 사용자가 설정 화면에서 켠다.
 * - 켬: 앱을 열 때(launch)와 나갔다 돌아왔는데 꺼져 있을 때(resume) 앱의 WireGuard 터널을 켠다. 연결 때 안 켜져 있으면 연결이 켠다.
 * - 끔: 앱이 VPN 을 켜지 않는다(다른 VPN 앱은 사용자 몫). 연결이 안 닿으면 "VPN 이 꺼져 있어요" 와 [설정 열기].
 * - 끄는 때는 그대로([io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelLifecycle]: 뒤로 = 바로, 홈 = 60초 뒤).
 * 예전의 "연결 때 안 닿으면 켜기(WireGuard 앱에 부탁하기 포함)" 판단은 이 단추로 대신한다.
 * 판단은 안드로이드와 떨어져 있어 단위 시험으로 본다(VpnAutoTest).
 */
object VpnAuto {
    const val KEY = "vpn_auto"

    /** 앱을 열 때·돌아올 때 할 일. */
    enum class Step { UP, OFF, NO_CONFIG, ALREADY_UP, TURNING_ON, OTHER_VPN, CONSENT_NEEDED }

    /**
     * [otherVpnUp]: 이 앱의 터널이 아닌 VPN 이 켜져 있다(켜면 그 VPN 이 꺼지니 묻지 않고 바꾸지 않는다, 연결 때 묻는다).
     * [consentNeeded]: 안드로이드 VPN 허용을 아직 받지 않았다(앱을 열자마자 시스템 창을 띄우지 않는다, 연결 때 묻는다).
     */
    fun decide(on: Boolean, hasConfig: Boolean, ourUp: Boolean, turningOn: Boolean, otherVpnUp: Boolean, consentNeeded: Boolean): Step = when {
        !on -> Step.OFF
        !hasConfig -> Step.NO_CONFIG
        ourUp -> Step.ALREADY_UP
        turningOn -> Step.TURNING_ON
        otherVpnUp -> Step.OTHER_VPN
        consentNeeded -> Step.CONSENT_NEEDED
        else -> Step.UP
    }

    /** 처음 한 번(새로 깜): 늘 끔(설정이 있어도). 이미 정했으면([stored] != null) null. */
    fun initial(stored: Boolean?): Boolean? = if (stored != null) null else false

    /** 쓰는 값: 설정이 없으면 늘 꺼짐(켜 둔 채 설정을 지웠어도). */
    fun effective(stored: Boolean, hasConfig: Boolean): Boolean = stored && hasConfig

    // ---- 안드로이드 쪽 ----

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("main", Context.MODE_PRIVATE)
    private fun hasConfig(ctx: Context) = io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelStore.has(ctx)

    fun isOn(ctx: Context): Boolean = effective(prefs(ctx).getBoolean(KEY, false), hasConfig(ctx))

    /** 앱 시작(RedroidApp): 처음이면 기본값을 정한다. 설정 가져오기(1.0.0 이전)가 끝난 뒤 부른다. */
    fun migrateOnce(ctx: Context) {
        val p = prefs(ctx)
        val has = hasConfig(ctx)
        initial(if (p.contains(KEY)) p.getBoolean(KEY, false) else null)?.let {
            p.edit().putBoolean(KEY, it).apply()
            AppLog.i("Vpn", "auto_default on=$it has_config=$has why=first_run")
        }
    }

    /** 설정 화면의 단추 등. */
    fun set(ctx: Context, on: Boolean, from: String) {
        prefs(ctx).edit().putBoolean(KEY, on).apply()
        AppLog.i("Vpn", "auto_set on=$on from=$from has_config=${hasConfig(ctx)}")
    }

    fun onConfigCleared(ctx: Context) {
        if (prefs(ctx).getBoolean(KEY, false)) set(ctx, false, "config_cleared")
    }

    /**
     * 첫 화면이 보일 때. [why] = launch(이 프로세스에서 처음)·resume. 켜야 하면 켜고(막히는 호출, 일하는 스레드에서) 결과를 남긴다.
     * 로그: `Vpn auto_up why= result=ok|fail ms=` 또는 `Vpn auto_skip why= reason=`(끔·설정 없음은 남기지 않는다).
     */
    /**
     * 첫 화면이 보일 때 자동 켜기가 아직 결정·켜는 중이다(1.0.10). 첫 화면의 중계기 상태 확인은 그동안 하지 않는다:
     * 터널이 오르기 전에 보면 잠깐 "꺼져 있음"(빨강)이 떴다(실기기: refused → 0.09초 뒤 Tunnel up).
     * 화면 스레드가 [onAppVisible] 을 띄우기 직전에 [markPending], 끝나면 풀고 [io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedPath.onReady] 로 다시 보게 한다.
     */
    @Volatile private var pendingAt = 0L
    const val PENDING_MAX_MS = 10_000L

    /** 자동 켜기가 켜져 있을 때만 표시한다(꺼져 있으면 기다릴 것이 없다). */
    fun markPending(ctx: Context) { if (isOn(ctx)) pendingAt = SystemClock.elapsedRealtime() }

    /** 결정·켜기가 끝나지 않았다(10초가 넘으면 기다리지 않는다 — 막혀도 상태 확인이 멈추지 않게). */
    val pending: Boolean get() = pendingAt != 0L && SystemClock.elapsedRealtime() - pendingAt < PENDING_MAX_MS

    fun onAppVisible(ctx: Context, why: String) {
        val wasPending = pendingAt != 0L
        try { onAppVisibleBody(ctx, why) } finally {
            if (wasPending) {
                pendingAt = 0L
                // 켜기를 했으면 EmbeddedPath 가 이미 불렀다. 그 밖(끔·설정 없음·이미 켜짐·다른 VPN·동의 필요)도 기다린 상태 확인을 바로 다시.
                if (!io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedPath.bringingUp) io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedPath.onReady?.invoke()
            }
        }
    }

    private fun onAppVisibleBody(ctx: Context, why: String) {
        val t = io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedTunnel
        val ours = t.isUp
        val step = decide(isOn(ctx), hasConfig(ctx), ours, t.turningOn,
            otherVpnUp = !ours && io.github.tunameatball.scrcpyrelay.log.VpnWatch.isUp(ctx),
            consentNeeded = runCatching { t.consentIntent(ctx) != null }.getOrDefault(true))
        when (step) {
            Step.OFF, Step.NO_CONFIG, Step.ALREADY_UP -> {}
            Step.UP -> {
                val t0 = SystemClock.elapsedRealtime()
                val ok = io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedPath.autoUp(ctx, "auto_$why")
                AppLog.i("Vpn", "auto_up why=$why result=${if (ok) "ok" else "fail"} ms=${SystemClock.elapsedRealtime() - t0}" +
                    if (ok) "" else " err=${t.lastError ?: "-"}")
            }
            else -> AppLog.i("Vpn", "auto_skip why=$why reason=${step.name.lowercase()}")
        }
    }
}
