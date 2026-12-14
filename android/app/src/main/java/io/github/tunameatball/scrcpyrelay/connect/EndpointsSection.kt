package io.github.tunameatball.scrcpyrelay.connect

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.tunameatball.scrcpyrelay.R
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.Bg
import io.github.tunameatball.scrcpyrelay.log.DelayedRunner
import io.github.tunameatball.scrcpyrelay.relay.RelayCheckScheduler
import io.github.tunameatball.scrcpyrelay.relay.RelayStatus

/**
 * 설정 화면의 "연결 주소" 묶음(0.2.1, 0.6.0 부터 중계기 주소·포트 하나): 칸별 검사, [기본값으로], 중계기 상태 확인(15초마다·고친 뒤 0.6초·↻).
 * 상태 줄 그리기는 [RelayStatusRow](0.6.5 에서 나눔). 화면은 [validateForConnect]·[setEnabled]·[resume]·[pause] 만 부른다.
 * [canCheck] 가 false 면(화면이 뒤에 있음·연결 중) 중계기를 확인하지 않는다.
 */
class EndpointsSection(
    private val a: ComponentActivity,
    private val saved: () -> Endpoints,
    private val canCheck: () -> Boolean,
    private val onGo: () -> Unit,
) {
    /** "호스트:포트" 한 칸(1.0.7). */
    private val relayHost: EditText = a.findViewById(R.id.relay_host)
    private val relayError: TextView = a.findViewById(R.id.relay_error)
    private val status = RelayStatusRow(a)
    private val resetButton: View = a.findViewById(R.id.endpoints_reset)
    private val later = DelayedRunner(a.lifecycleScope)
    /** 칸을 코드로 채우는 중(따라가기·기본값으로): 그때의 글 바뀜은 사용자가 고친 것이 아니다. */
    private var filling = false

    private fun fill(e: Endpoints) {
        filling = true
        relayHost.setText(e.text)
        filling = false
        showFieldError(null)
    }

    /** 칸을 고쳤다: 그 줄 오류를 지우고, 0.6초 동안 입력이 없으면 칸 검사·중계기 상태 확인. */
    private fun onEndpointEdited(relayChanged: Boolean) {
        updateResetVisibility()
        if (relayChanged) {
            relayReq++ // 예전 값으로 받은 늦은 응답을 버리게
            // 앞 값의 상태는 지금 칸과 맞지 않는다: 곧바로 "확인 중…" 으로(0.6초 뒤 확인).
            status.last = null
            if (relayError.visibility != View.VISIBLE) status.checking()
            relayCheck.input()
        }
        later.post(600, editSettled)
    }

    /** 0.6초 동안 입력이 없음: 칸 검사(오류 줄). 중계기 확인은 [relayCheck] 가 따로 디바운스한다. */
    private val editSettled = Runnable { validateFields(focus = false) }

    /** 포커스가 빠짐·다음: 기다리지 않고 검사·확인. */
    private fun settleNow() {
        later.cancel(editSettled)
        validateFields(focus = false)
        relayCheck.inputDone()
    }

    private fun updateResetVisibility() {
        val e = readFields()
        resetButton.visibility = if (e == null || !e.isDefault) View.VISIBLE else View.INVISIBLE
        status.setRefreshUsable(e != null)
    }

    /** 칸을 읽는다. 잘못된 칸이 있으면 null(오류는 [validateFields] 가 보인다). */
    private fun readFields(): Endpoints? = EndpointsInput.read(relayHost.text.toString())

    /**
     * 칸별 검사(0.2.1): 잘못된 칸 바로 아래 한 줄에 이유를 보이고, [focus] 면 그 칸으로 옮긴다.
     * 모두 맞으면 Endpoints.
     */
    private fun validateFields(focus: Boolean): Endpoints? {
        val r: Pair<EditText, Int>? = when ((HostPort.parse(relayHost.text.toString()) as? HostPort.Parsed.Bad)?.why) {
            null -> null
            "empty" -> relayHost to R.string.err_addr_empty
            "port" -> relayHost to R.string.err_port
            else -> relayHost to R.string.err_host
        }
        showFieldError(r)
        if (focus) r?.first?.let { it.requestFocus(); it.selectAll() }
        return if (r == null) readFields() else null
    }

    private fun showFieldError(err: Pair<EditText, Int>?) {
        relayHost.setBackgroundResource(if (err != null) R.drawable.field_error else R.drawable.field)
        if (err == null) { relayError.visibility = View.INVISIBLE; status.row.visibility = View.VISIBLE; return }
        // 오류 줄은 TalkBack 이 바뀐 글을 스스로 읽게 둔다(0.5.0: announceForAccessibility 는 Android 16 에서 deprecated).
        relayError.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        relayError.text = a.getString(err.second)
        relayError.visibility = View.VISIBLE
        status.row.visibility = View.INVISIBLE // 칸 오류가 있으면 상태를 숨긴다
    }

    // 중계기 상태: 보이는 동안 15초마다, 고친 뒤 0.6초(포커스가 빠지거나 다음을 누르면 바로), onResume, ↻.
    // 횟수 규칙(디바운스·1초 간격·한 번에 하나·대기 1개)은 RelayCheckScheduler 하나가 맡는다. 연결 중에는 하지 않는다.
    // 요청 번호([relayReq])가 바뀌었으면(확인하는 사이 칸을 고침) 늦게 온 결과를 버리고 지금 값으로 다시 확인한다.
    private var relayReq = 0
    private val relayCheck = RelayCheckScheduler(
        now = { android.os.SystemClock.elapsedRealtime() },
        post = { d, r -> later.post(d, r) },
        cancel = { r -> later.cancel(r) },
        run = { manual -> runRelayCheck(manual) },
    )
    /** 보이는 동안 바로·15초마다. */
    private var relayTick: Job? = null

    /** 확인 하나(스케줄러가 부른다). 끝나면 반드시 relayCheck.finished(). */
    private fun runRelayCheck(manual: Boolean) {
        if (!canCheck()) { status.stopSpin(); relayCheck.finished(); return }
        // 내장 터널을 켜고 닿기를 보는 중(0.3.2): 응답 없음·거부 대신 "VPN 켜는 중…". 닿으면 첫 화면이 다시 확인을 부른다.
        if (io.github.tunameatball.scrcpyrelay.vpn.VpnPath.bringingUp) {
            status.last = null
            status.vpnTurningOn()
            status.stopSpin(); relayCheck.finished(); return
        }
        val ri = readFields()
        if (ri == null) {
            render(RelayStatus.classify(enabled = true, inputValid = false, vpnUp = true, probe = null), null)
            status.stopSpin()
            relayCheck.finished()
            return
        }
        val req = relayReq
        status.startSpin()
        // 15초 확인은 깜빡이지 않게 앞 값을 둔다. ↻·값을 고친 뒤면 이미 "확인 중…" 이다.
        if (status.last == null) status.checking()
        val host = ri.host; val port = ri.port
        Bg.launch("relay-status", a.lifecycleScope, onError = { a.runOnUiThread { status.stopSpin(); relayCheck.finished() } }) {
            // 이름이면 IP 로(1.0.7): 캐시가 있으면 기다리지 않고, 처음 보는 이름만 최대 1.5초. 못 풀면 "주소 이름을 찾지 못함".
            val ip = HostResolver.forConnect(host).ip
            val vpn = io.github.tunameatball.scrcpyrelay.log.VpnWatch.isUp(a)
            val st = if (ip == null) RelayStatus.Status(RelayStatus.State.NO_NAME)
                else RelayStatus.classify(enabled = true, inputValid = true, vpnUp = vpn, probe = RelayStatus.probe(ip, port))
            withContext(Dispatchers.Main) {
                val current = req == relayReq && readFields() == Endpoints(host, port)
                val flash = manual || relayCheck.takeManualDuringRun()
                if (current) {
                    if (flash) status.last = null // 같은 결과라도 다시 그려 강조한다
                    render(st, "$host:$port")
                    if (flash) status.flash()
                }
                status.stopSpin()
                relayCheck.finished()
                if (!current) relayCheck.request(manual = flash) // 늦은 응답은 버리고 지금 값으로 한 번 더
            }
        }
    }

    private fun render(st: RelayStatus.Status, addr: String?) = status.render(st, addr, fieldErrorShown = relayError.visibility == View.VISIBLE)

    // 모든 속성(relayCheck·editSettled 등)이 만들어진 뒤에 칸을 채우고 듣기 시작한다.
    init {
        status.refresh.setOnClickListener {
            it.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            // 눌렸다는 표시는 바로: 돌고 "확인 중…". 확인 중이면 새로 보내지 않고 끝난 결과를 강조한다(RelayCheckScheduler).
            status.startSpin()
            status.checking()
            relayCheck.manual()
        }
        // 주소는 영문으로 친다: 폰 키보드에 영어 배열을 권한다(한글 배열이면 "abc" 가 조합된다, 1.0.7).
        relayHost.imeHintLocales = android.os.LocaleList(java.util.Locale.US)
        fill(saved())
        for (f in listOf(relayHost)) {
            f.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { if (!filling) onEndpointEdited(relayChanged = true) }
            })
            // 칸에서 포커스가 빠지거나 키보드의 다음을 누르면 0.6초를 기다리지 않고 바로 검사·확인한다.
            f.setOnFocusChangeListener { _, has -> if (!has && later.pending(editSettled)) settleNow() }
        }
        relayHost.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) { if (later.pending(editSettled)) settleNow(); onGo(); true } else false
        }
        resetButton.setOnClickListener {
            fill(Endpoints())
            AppLog.i("Config", "endpoints_reset_pressed")
            onEndpointEdited(relayChanged = true)
        }
        updateResetVisibility()
    }

    /** 네트워크가 바뀌었거나 터널이 닿았다(0.3.2): 중계기 상태를 다시 본다(1초 간격·한 번에 하나 규칙은 스케줄러). */
    fun recheck() = relayCheck.request(manual = false)

    /** 보일 때: 중계기 상태를 바로, 그 뒤 15초마다. */
    fun resume() {
        relayTick?.cancel()
        relayTick = a.lifecycleScope.launch { while (true) { relayCheck.periodic(); delay(15_000) } }
    }

    fun pause() {
        relayTick?.cancel(); relayTick = null
        later.cancel(editSettled)
        relayCheck.stop()
    }

    fun destroy() { relayTick?.cancel(); relayTick = null }

    /** [연결] 전: 칸을 검사해(틀린 칸으로 포커스) 맞으면 Endpoints. */
    fun validateForConnect(): Endpoints? = validateFields(focus = true)

    /**
     * 설정 화면을 떠날 때(0.4.0): 칸이 맞으면 저장한다(틀린 칸이 있으면 저장하지 않고 false). 바뀐 것만 남긴다.
     */
    fun saveIfValid(): Boolean {
        val ep = readFields() ?: return false
        val prefs = a.getSharedPreferences("main", android.content.Context.MODE_PRIVATE)
        val before = saved()
        if (before != ep) {
            AppLog.i("Config", "endpoints_changed adb=- relay=${before.relay}>${ep.relay} where=settings")
            EndpointPrefs.save(prefs, ep)
            AppLog.setServerHost(ep.host)
        }
        return true
    }

    /** 연결 확인 중에는 칸과 [기본값으로] 를 막는다. */
    fun setEnabled(enabled: Boolean) {
        relayHost.isEnabled = enabled
        resetButton.isEnabled = enabled
    }
}
