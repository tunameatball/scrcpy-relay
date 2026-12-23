package io.github.tunameatball.scrcpyrelay.connect

import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import io.github.tunameatball.scrcpyrelay.R
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.relay.RelayStatus

/**
 * 설정 화면 중계기 상태 한 줄(점·글·↻)의 그리기. 언제 확인하는지는 EndpointsSection 이 정한다.
 * 글이 바뀔 때만 바꿔 라이브 영역이 같은 값을 15초마다 다시 읽지 않게 한다.
 */
class RelayStatusRow(private val a: ComponentActivity) {
    val row: View = a.findViewById(R.id.relay_status)
    private val dot: TextView = a.findViewById(R.id.relay_dot)
    private val text: TextView = a.findViewById(R.id.relay_status_text)
    val refresh: View = a.findViewById(R.id.relay_refresh)
    private var spin: android.animation.ObjectAnimator? = null
    private var loggedState: RelayStatus.State? = null

    /** 마지막으로 그린 결과. null 이면 다음 확인 동안 "확인 중…" 을 보인다. */
    var last: RelayStatus.Status? = null

    /** "확인 중…" 한 줄. */
    fun checking() = set("●", R.color.text_muted, a.getString(R.string.relay_checking), a.getString(R.string.relay_checking))

    /** 내장 터널을 켜고 닿기를 보는 중: 응답 없음·거부 대신 "VPN 켜는 중…". */
    fun vpnTurningOn() = set("●", R.color.text_muted, a.getString(R.string.relay_vpn_turning_on), a.getString(R.string.relay_vpn_turning_on))

    /** 확인 결과. [fieldErrorShown] 이면 칸 오류 줄이 이 줄 자리를 쓰고 있다. */
    fun render(st: RelayStatus.Status, addr: String?, fieldErrorShown: Boolean) {
        if (st.state != loggedState) AppLog.i("Relay", "status state=${st.state.logName} ms=${st.ms ?: "-"} addr=${addr ?: "-"}")
        loggedState = st.state
        last = st
        if (st.state == RelayStatus.State.HIDDEN) { row.visibility = View.INVISIBLE; return }
        if (!fieldErrorShown) row.visibility = View.VISIBLE
        val (d, color, t) = when (st.state) {
            RelayStatus.State.OK -> Triple("●", R.color.ok, a.getString(R.string.relay_ok, st.ms ?: 0))
            RelayStatus.State.NO_RESPONSE -> Triple("●", R.color.error, a.getString(R.string.relay_no_response))
            RelayStatus.State.REFUSED -> Triple("●", R.color.error, a.getString(R.string.relay_refused))
            RelayStatus.State.ADB_DOWN -> Triple("●", R.color.warn, a.getString(R.string.relay_adb_down))
            RelayStatus.State.ADB_AUTH -> Triple("●", R.color.warn, a.getString(R.string.relay_adb_auth))
            RelayStatus.State.ADB_KEY -> Triple("●", R.color.warn, a.getString(R.string.relay_adb_key))
            RelayStatus.State.VERSION -> Triple("●", R.color.warn, a.getString(R.string.relay_version))
            RelayStatus.State.NO_NAME -> Triple("●", R.color.error, a.getString(R.string.relay_no_name))
            // 내장 VPN 설정이 있으면 상태를 보려고 터널을 켜지 않는다(15초마다 켜면 배터리·데이터 낭비): 연결할 때 켠다.
            RelayStatus.State.VPN_OFF -> Triple("○", R.color.text_muted, a.getString(
                if (io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelStore.has(a)) R.string.relay_vpn_off_embedded else R.string.relay_vpn_off))
            RelayStatus.State.DISABLED -> Triple("●", R.color.text_muted, a.getString(R.string.relay_checking))
            RelayStatus.State.HIDDEN -> return
        }
        val spoken = if (st.state == RelayStatus.State.OK) a.getString(R.string.relay_ok_spoken, st.ms ?: 0) else t
        set(d, color, t, spoken)
    }

    fun startSpin() {
        if (spin == null) spin = android.animation.ObjectAnimator.ofFloat(refresh, View.ROTATION, 0f, 360f).apply {
            duration = 700; repeatCount = android.animation.ValueAnimator.INFINITE; interpolator = android.view.animation.LinearInterpolator()
        }
        spin?.start()
        (refresh as TextView).setTextColor(a.getColor(R.color.accent)) // 확인 중에는 강조색
    }

    fun stopSpin() {
        spin?.cancel()
        refresh.animate().rotation(0f).setDuration(150).start()
        (refresh as TextView).setTextColor(a.getColor(R.color.text_muted)) // 쉴 때는 흐리게
    }

    /** ↻ 결과: 같은 값이어도 눌렀다는 것이 보이게 글을 한 번 강조한다. */
    fun flash() {
        text.alpha = 0.2f
        text.animate().alpha(1f).setDuration(350).start()
        dot.scaleX = 1.8f; dot.scaleY = 1.8f
        dot.animate().scaleX(1f).scaleY(1f).setDuration(350).start()
    }

    /** 칸이 잘못됐으면 ↻ 는 쓸 수 없다. */
    fun setRefreshUsable(usable: Boolean) {
        refresh.isEnabled = usable
        refresh.alpha = if (usable) 1f else 0.38f
    }

    /** 글이 바뀔 때만 바꾼다. */
    private fun set(d: String, color: Int, t: String, spoken: String) {
        dot.text = d
        dot.setTextColor(a.getColor(color))
        text.setTextColor(a.getColor(if (color == R.color.ok || color == R.color.text_muted) R.color.text_muted else color))
        val desc = a.getString(R.string.relay_status_spoken, spoken)
        if (text.text.toString() != t) text.text = t
        if (row.contentDescription?.toString() != desc) row.contentDescription = desc
    }
}
