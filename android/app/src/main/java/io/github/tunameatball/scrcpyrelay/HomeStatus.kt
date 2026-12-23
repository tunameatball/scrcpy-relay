package io.github.tunameatball.scrcpyrelay

import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.tunameatball.scrcpyrelay.log.Bg
import io.github.tunameatball.scrcpyrelay.connect.Endpoints
import io.github.tunameatball.scrcpyrelay.connect.TransportPref
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.relay.RelayStatus

/**
 * 첫 화면 상태 한 덩어리: 중계기 주소·상태·VPN 세 줄(앱은 늘 중계기로 붙는다). 문제가 있을 때만 색과 할 일 한 줄(결과와 영향).
 * 중계기는 보일 때 바로, 15초마다, 네트워크가 바뀌면([recheck]) 본다(한 번에 하나). 카드 전체를 누르면 설정 화면.
 * 주소를 고치는 것은 설정 화면(EndpointsSection)이 한다. 여기는 저장된 주소만 읽는다.
 */
class HomeStatus(
    private val a: ComponentActivity,
    private val saved: () -> Endpoints,
    private val canCheck: () -> Boolean,
) {
    private val server: TextView = a.findViewById(R.id.home_status_server)
    private val relay: TextView = a.findViewById(R.id.home_status_relay)
    private val dot: TextView = a.findViewById(R.id.home_status_relay_dot)
    private val vpn: TextView = a.findViewById(R.id.home_status_vpn)
    private val action: TextView = a.findViewById(R.id.home_status_action)
    private val card: View = a.findViewById(R.id.home_status)
    @Volatile private var running = false
    private var last: RelayStatus.Status? = null
    private var loggedState: RelayStatus.State? = null
    /** 보이는 동안 바로·15초마다. */
    private var tick: Job? = null

    fun onClick(f: () -> Unit) = card.setOnClickListener { f() }

    fun resume() {
        render()
        tick?.cancel()
        tick = a.lifecycleScope.launch { while (true) { recheck(); delay(15_000) } }
    }
    fun pause() { tick?.cancel(); tick = null }

    /** 저장된 값으로 다시 그리고 중계기를 확인한다(네트워크 바뀜·설정에서 돌아옴). */
    fun recheck() {
        render()
        if (running || !canCheck()) return
        val ep = saved()
        if (io.github.tunameatball.scrcpyrelay.vpn.VpnPath.bringingUp) { showRelay(Look.Busy(a.getString(R.string.relay_vpn_turning_on))); return }
        // 자동 켜기가 아직 결정·켜는 중: 터널이 오르기 전에 보면 잠깐 "꺼져 있음" 이 뜬다. 끝나면 onReady 가 다시 부른다.
        if (io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.pending) { if (last == null) showRelay(Look.Busy(a.getString(R.string.relay_checking))); return }
        val host = ep.host; val port = ep.port
        running = true
        if (last == null) showRelay(Look.Busy(a.getString(R.string.relay_checking)))
        // 확인 한 번은 화면이 닫혀도 끝까지 간다(running 을 풀어야 다음 확인이 된다).
        Bg.launch("home-relay", onError = { running = false }) {
            // 이름이면 IP 로 바꿔 본다: 캐시가 있으면 기다리지 않는다.
            val ip = io.github.tunameatball.scrcpyrelay.connect.HostResolver.forConnect(host).ip
            val st = if (ip == null) RelayStatus.Status(RelayStatus.State.NO_NAME)
                else RelayStatus.classify(enabled = true, inputValid = true, vpnUp = io.github.tunameatball.scrcpyrelay.log.VpnWatch.isUp(a), probe = RelayStatus.probe(ip, port))
            withContext(Dispatchers.Main) { running = false; show(st, "$host:$port") }
        }
    }

    /** 중계기 주소·VPN 줄(저장 값과 지금 VPN). */
    fun render() {
        val ep = saved()
        server.text = ep.text // "호스트:포트"(설정 칸과 같은 꼴)
        vpn.text = a.getString(when {
            io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelStore.has(a) && io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedTunnel.isUp -> R.string.home_vpn_embedded_on
            io.github.tunameatball.scrcpyrelay.log.VpnWatch.isUp(a) -> R.string.home_vpn_other_on
            io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.isOn(a) -> R.string.home_vpn_embedded_off
            io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelStore.has(a) -> R.string.home_vpn_off
            else -> R.string.home_vpn_no_config
        })
    }

    private fun show(st: RelayStatus.Status, addr: String?) {
        if (st.state != loggedState) AppLog.i("Relay", "status state=${st.state.logName} ms=${st.ms ?: "-"} addr=${addr ?: "-"} where=home")
        // 중계기에 닿는다: 첫 화면 연결 실패로 미뤄 둔 로그 올리기가 있으면 지금.
        if (st.state == RelayStatus.State.OK) io.github.tunameatball.scrcpyrelay.log.LogSync.onRelayOk()
        loggedState = st.state
        last = st
        showRelay(when (st.state) {
            RelayStatus.State.OK -> Look.Good(a.getString(R.string.relay_ok, st.ms ?: 0))
            RelayStatus.State.NO_RESPONSE -> Look.Bad(a.getString(R.string.relay_no_response))
            RelayStatus.State.REFUSED -> Look.Bad(a.getString(R.string.relay_refused))
            RelayStatus.State.ADB_DOWN -> Look.Warn(a.getString(R.string.relay_adb_down))
            RelayStatus.State.ADB_AUTH -> Look.Warn(a.getString(R.string.relay_adb_auth))
            RelayStatus.State.ADB_KEY -> Look.Warn(a.getString(R.string.relay_adb_key))
            RelayStatus.State.VERSION -> Look.Warn(a.getString(R.string.relay_version))
            // VPN 꺼짐은 아래 VPN 줄에만. 상태 줄은 중계기 상태만('확인 못 함').
            RelayStatus.State.VPN_OFF -> Look.Off(a.getString(R.string.relay_unchecked))
            RelayStatus.State.NO_NAME -> Look.Bad(a.getString(R.string.relay_no_name))
            RelayStatus.State.DISABLED, RelayStatus.State.HIDDEN -> Look.Busy(a.getString(R.string.relay_checking))
        })
        val act = actionFor(st.state)
        action.visibility = if (act == null) View.GONE else View.VISIBLE
        if (act != null) action.text = a.getString(act)
    }

    private sealed class Look(val text: String) {
        class Good(t: String) : Look(t); class Bad(t: String) : Look(t); class Warn(t: String) : Look(t)
        class Off(t: String) : Look(t); class Busy(t: String) : Look(t)
    }

    private fun showRelay(l: Look) {
        if (relay.text.toString() != l.text) relay.text = l.text
        val c = a.getColor(when (l) {
            is Look.Good -> R.color.ok; is Look.Bad -> R.color.error; is Look.Warn -> R.color.warn
            is Look.Off, is Look.Busy -> R.color.text_muted
        })
        dot.setTextColor(c)
        // 꽉 찬 점은 확인한 상태, 빈 원은 꺼진·사용 안 함
        dot.text = if (l is Look.Off) "○" else "●"
        relay.setTextColor(a.getColor(if (l is Look.Good || l is Look.Off || l is Look.Busy) R.color.text else if (l is Look.Bad) R.color.error else R.color.warn))
        if (l is Look.Busy || l is Look.Good || l is Look.Off) action.visibility = View.GONE
    }

    companion object {
        /** 문제일 때 할 일 한 줄(결과와 영향). 문제가 아니면 null. 중계기가 안 되면 연결할 길이 없다. */
        fun actionFor(state: RelayStatus.State): Int? = when (state) {
            RelayStatus.State.NO_RESPONSE, RelayStatus.State.REFUSED, RelayStatus.State.VERSION -> R.string.home_action_relay_down
            RelayStatus.State.ADB_DOWN -> R.string.home_action_adb_down
            RelayStatus.State.ADB_AUTH -> R.string.home_action_adb_auth
            RelayStatus.State.ADB_KEY -> R.string.home_action_adb_key
            RelayStatus.State.NO_NAME -> R.string.home_action_no_name
            else -> null
        }
    }
}
