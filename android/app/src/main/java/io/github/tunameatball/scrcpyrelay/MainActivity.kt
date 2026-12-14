package io.github.tunameatball.scrcpyrelay

import io.github.tunameatball.scrcpyrelay.vpn.WgPath
import io.github.tunameatball.scrcpyrelay.connect.Endpoints
import io.github.tunameatball.scrcpyrelay.connect.EndpointPrefs
import io.github.tunameatball.scrcpyrelay.connect.TransportPref
import io.github.tunameatball.scrcpyrelay.vpn.tunnel.showPhrased
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.Bg

/**
 * 연결 화면: 서버 주소와 "연결" 버튼. 마지막 주소를 기억한다.
 * 영상 화면으로 넘어가기 전에 TCP 로 닿는지만 먼저 본다(3초). 안 닿으면 이유를 여기서 보여 준다.
 */
class MainActivity : androidx.activity.ComponentActivity() {
    private lateinit var connect: Button
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView

    /** 연결 확인(닿는지 보기). 앱 범위: VPN 동의 창에 다녀오거나 화면을 돌려도 끝까지 간다(0.6.4 까지의 Thread 와 같다). */
    @Volatile private var checking: Job? = null

    /** 네트워크 바뀜 모으기의 미뤄 둔 일. */
    private val later by lazy { io.github.tunameatball.scrcpyrelay.log.DelayedRunner(lifecycleScope) }

    private lateinit var home: HomeStatus
    private val netChanges by lazy {
        io.github.tunameatball.scrcpyrelay.vpn.NetChangeDebouncer(
            post = { d, r -> later.post(d, r) },
            cancel = { later.cancel(it) },
        ) { reasons ->
            AppLog.i("Net", "recheck reason=$reasons")
            if (!isResumedNow) return@NetChangeDebouncer
            home.recheck()
        }
    }
    private val netWatch by lazy { io.github.tunameatball.scrcpyrelay.vpn.NetworkWatch(this) { reason -> runOnUiThread { netChanges.changed(reason) } } }

    // 결과 받기(0.3.0): registerForActivityResult 만 쓴다(onActivityResult·requestPermissions 직접 호출 없음).
    private val vpnConsent = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK) { AppLog.i("Tunnel", "consent result=ok"); runCheck(allowSwitch = true) }
        else vpnConsentDenied("system_dialog")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, backExit)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        // 첫 화면(0.4.0): 매일 하는 일은 [연결] 하나. 주소·내장 VPN·앱 설정은 설정 화면(SettingsActivity).
        setContentView(R.layout.activity_home)
        val root = findViewById<View>(R.id.home_root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(Adaptive.SAFE)
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // 높이가 낮은 창(폰 가로·접힌 폴더블 가로): 아래에 붙인 [연결] 이 위 항목을 가렸다(0.6.4 부터).
        // 그때는 [연결] 을 내용 끝으로 옮겨 함께 스크롤되게 한다. 넓은 창: 상태·[연결] 을 같은 폭으로 가운데에(0.6.5).
        val body = findViewById<android.view.ViewGroup>(R.id.home_body)
        val bottom = listOf<View>(findViewById(R.id.connect_box))
        if (Adaptive.isShort(resources)) {
            for (v in bottom) {
                (v.parent as android.view.ViewGroup).removeView(v)
                v.setPaddingRelative(0, v.paddingTop, 0, v.paddingBottom) // 몸통 여백을 같이 쓴다
                body.addView(v)
            }
            Adaptive.limitWidth(body)
        } else {
            Adaptive.limitWidth(body)
            for (v in bottom) Adaptive.limitWidth(v)
        }

        connect = findViewById(R.id.connect)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)

        home = HomeStatus(this, saved = ::savedEndpoints, canCheck = { isResumedNow && checking == null })
        home.onClick { openSettings("status") }
        findViewById<View>(R.id.home_settings).setOnClickListener { openSettings("app_bar") }
        // 첫 화면이 그려진 때(0.2.2): 프로세스 시작부터(cold) 또는 이 화면을 만든 때부터.
        val createdAt = android.os.SystemClock.elapsedRealtime()
        root.viewTreeObserver.addOnDrawListener(object : android.view.ViewTreeObserver.OnDrawListener {
            var done = false
            override fun onDraw() {
                if (done) return
                done = true
                val now = android.os.SystemClock.elapsedRealtime()
                val cold = !readyLogged
                readyLogged = true
                AppLog.i("App", "ready ms=${if (cold) now - android.os.Process.getStartElapsedRealtime() else now - createdAt} cold=$cold result=ok")
            }
        })
        connect.setOnClickListener { start() }
        vpnSettingsOpen = findViewById(R.id.vpn_settings_open)
        vpnSettingsOpen.setOnClickListener { openSettings("vpn_off") }
        openedFresh = savedInstanceState == null
        intent.getStringExtra(EXTRA_ERROR)?.let { showError(it) }
    }

    override fun onResume() {
        super.onResume()
        AppLog.i("Life", "main_onResume")
        isResumedNow = true
        Bg.launch("tunnel-debug-import", lifecycleScope) {
            if (io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelImport.debugImport(this@MainActivity) is io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelImport.Result.Ok)
                io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.onAppVisible(applicationContext, "config_added")
        }
        // VPN 자동 켜기가 아래에서 결정·켜기를 마칠 때까지 중계기 상태 확인을 미룬다(1.0.10 — 터널 전 "꺼져 있음" 깜빡임).
        io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.markPending(this)
        // 설정 화면에서 돌아왔을 수 있다: 저장 값으로 다시 그리고, 중계기 상태는 보일 때 바로·15초마다(onPause 에서 멈춘다).
        home.resume()
        // 네트워크 바뀜(와이파이↔LTE, VPN 올라옴·내려감, VALIDATED)과 터널이 닿은 때: 0.5초 모아 중계기 상태를 다시(0.3.2).
        netWatch.start()
        io.github.tunameatball.scrcpyrelay.vpn.VpnPath.onTunnelReady { netChanges.changed("tunnel_ready") }
        // VPN 자동 켜기(1.0.2): 켜져 있으면 앱을 열 때·돌아왔는데 꺼져 있을 때 켠다(설정에서 돌아올 때도 다시 본다).
        val why = if (!resumedOnce && openedFresh) "launch" else "resume"
        resumedOnce = true
        Bg.launch("vpn-auto") { io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.onAppVisible(applicationContext, why) }
        io.github.tunameatball.scrcpyrelay.log.VpnWatch.logState(this, "main_resume")
    }

    /** 저장된 중계기 주소(host, port). 닿는지 확인·VPN 이 쓴다(0.6.0 부터 adb 없음). */
    private fun savedEndpoints(): Endpoints = EndpointPrefs.load(getSharedPreferences("main", MODE_PRIVATE))

    override fun onPause() {
        AppLog.i("Life", "main_onPause")
        isResumedNow = false
        home.pause()
        netWatch.stop()
        netChanges.stop()
        io.github.tunameatball.scrcpyrelay.vpn.VpnPath.onTunnelReady(null)
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_ERROR)?.let { showError(it) }
    }

    private fun start() {
        if (checking != null) return
        // 주소는 설정 화면이 검사해 저장한다(0.4.0). 0.6.0 부터 늘 중계기로 붙는다.
        val ep = savedEndpoints()
        AppLog.setServerHost(ep.host)
        val host = ep.host
        val port = ep.port

        pendingHost = host
        pendingPort = port
        connectT0 = android.os.SystemClock.elapsedRealtime()
        vpnSettingsOpen.visibility = View.GONE
        setBusy(true)
        runCheck()
    }

    /** [연결] 을 누른 시각(0.2.2 Connect done/fail total_ms). */
    private var connectT0 = 0L
    private var reachMs = 0L

    private fun logConnectFail(stage: String, result: String = "fail") {
        if (connectT0 == 0L) return
        // 망 상태 한 번: 보기 화면 전이라 Net 줄이 없다.
        AppLog.i("Connect", "fail total_ms=${android.os.SystemClock.elapsedRealtime() - connectT0} stage=$stage result=$result " +
            io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.connectFailFields(applicationContext))
        connectT0 = 0L
        // 이 실패의 로그는 중계기에 닿을 때(첫 화면 상태 정상) 올린다.
        io.github.tunameatball.scrcpyrelay.log.LogSync.onConnectFail(relayReached = false)
    }

    private var pendingHost = ""
    private var pendingPort = 5555

    /** 내장 VPN(0.3.0): 동의 창 전에 왜 묻는지 한 번 알리고, 시스템 동의 창을 띄운다. 결과는 [vpnConsent]. */
    private fun askVpnConsent() {
        val intent = io.github.tunameatball.scrcpyrelay.vpn.tunnel.EmbeddedTunnel.consentIntent(this) ?: run { runCheck(); return }
        AppLog.i("Tunnel", "consent_ask")
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.vpn_consent_title)
            .setMessage(R.string.vpn_consent_message)
            .setPositiveButton(R.string.vpn_continue) { _, _ ->
                vpnConsent.launch(intent)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> vpnConsentDenied("dialog_cancel") }
            .setOnCancelListener { vpnConsentDenied("dialog_cancel") }
            .showPhrased()
    }

    private fun vpnConsentDenied(why: String) {
        AppLog.i("Tunnel", "consent result=denied why=$why")
        logConnectFail("vpn_consent_denied")
        finishCheck(getString(R.string.vpn_consent_denied))
    }

    /** 다른 VPN 이 켜져 있는데 서버에 안 닿는다: 바꿀지 묻는다(0.3.0). */
    private fun askVpnSwitch() {
        AppLog.i("Tunnel", "switch_ask")
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.vpn_switch_title)
            .setMessage(R.string.vpn_switch_message)
            .setPositiveButton(R.string.vpn_switch_ok) { _, _ -> AppLog.i("Tunnel", "switch result=ok"); runCheck(allowSwitch = true) }
            .setNegativeButton(R.string.cancel) { _, _ -> AppLog.i("Tunnel", "switch result=cancel"); logConnectFail("vpn_switch_cancelled"); finishCheck("") }
            .setOnCancelListener { logConnectFail("vpn_switch_cancelled"); finishCheck("") }
            .showPhrased()
    }

    /**
     * 1) 서버에 1.5초 안에 닿으면 바로 연다(VPN 은 건드리지 않는다).
     * 2) 안 닿고 VPN 자동 켜기가 켜져 있으면 내장 터널을 켜고(동의·다른 VPN 은 먼저 묻는다) 다시 본다. 꺼져 있으면 켜지 않는다.
     * 3) 그래도 안 닿으면 이유를 보인다.
     * 4) 닿았고 VPN 이 막 올라왔으면 길을 데운 뒤 연다(0.1.24, [io.github.tunameatball.scrcpyrelay.vpn.Warmup]).
     * 흐름은 [io.github.tunameatball.scrcpyrelay.vpn.VpnPath] 에 있다. 여기서는 단계 문구와 결과에 따른 화면 일만 한다.
     */
    private fun runCheck(allowSwitch: Boolean = false) {
        val name = pendingHost
        val port = pendingPort
        // 본문에서 예상 못 한 예외가 나도 앱을 죽이지 않고 연결 단추를 되살린다.
        checking = Bg.launch("reachability", onError = { e ->
            runOnUiThread { finishCheck(Errors.describe(this@MainActivity, e)) }
        }) {
            // 이름 → IP(1.0.7): 캐시가 있으면 기다리지 않고(뒤에서 새로 푼다), 처음 한 번만 최대 1.5초. 그 뒤는 모두 IP 로.
            val res = io.github.tunameatball.scrcpyrelay.connect.HostResolver.forConnect(name)
            AppLog.i("Connect", "resolve ${res.log()}")
            val host = res.ip ?: run {
                withContext(Dispatchers.Main) { logConnectFail("dns", res.why); finishCheck(getString(R.string.err_dns, name)) }
                return@launch
            }
            val reachT0 = android.os.SystemClock.elapsedRealtime()
            val r = io.github.tunameatball.scrcpyrelay.vpn.VpnPath.ensure(this@MainActivity, host, port, WgPath.Request("connect", WgPath.Purpose.VIEW, allowSwitch = allowSwitch,
                onStage = { stage ->
                    val text = when (stage) {
                        WgPath.Stage.TURNING_ON -> R.string.wg_turning_on
                        WgPath.Stage.WARMING -> R.string.connect_warming
                    }
                    runOnUiThread { showInfo(getString(text)) }
                }))
            reachMs = android.os.SystemClock.elapsedRealtime() - reachT0
            withContext(Dispatchers.Main) {
                when (r.outcome) {
                    WgPath.Outcome.REACHABLE -> openViewer(host, port)
                    // 자동 켜기 꺼짐(1.0.2): 켜지 않았다. VPN 이 꺼져 있다고 알리고 설정으로 가는 길을 보인다.
                    WgPath.Outcome.UNREACHABLE -> if (r.route == io.github.tunameatball.scrcpyrelay.vpn.VpnPath.AUTO_OFF) {
                        logConnectFail("vpn_auto_off")
                        finishCheck(getString(when {
                            io.github.tunameatball.scrcpyrelay.log.VpnWatch.isUp(this@MainActivity) -> R.string.vpn_other_unreachable
                            io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelStore.has(this@MainActivity) -> R.string.vpn_off_unreachable
                            else -> R.string.vpn_off_no_config
                        }))
                        vpnSettingsOpen.visibility = View.VISIBLE
                    } else { logConnectFail("reach"); finishCheck(getString(R.string.tunnel_failed)) }
                    // 내장 터널(0.3.0): VPN 연결 동의를 받고 다시 본다.
                    WgPath.Outcome.CONSENT_NEEDED -> { checking = null; askVpnConsent() }
                    WgPath.Outcome.SWITCH_NEEDED -> { checking = null; askVpnSwitch() }
                }
            }
        }
    }

    private fun openViewer(host: String, port: Int) {
        checking = null
        setBusy(false)
        status.text = ""
        // host 는 이미 풀린 IP 다(runCheck). 보기 화면은 다시 풀지 않는다.
        startActivity(Intent(this, ViewerActivity::class.java)
            .putExtra(ViewerActivity.EXTRA_HOST, host)
            .putExtra(ViewerActivity.EXTRA_PORT, port)
            .putExtra(ViewerActivity.EXTRA_RELAY_HOST, host)
            .putExtra(ViewerActivity.EXTRA_RELAY_PORT, port)
            .putExtra(ViewerActivity.EXTRA_CONNECT_T0, connectT0)
            .putExtra(ViewerActivity.EXTRA_REACH_MS, reachMs))
        connectT0 = 0L // 이제 보기 화면이 Connect done/fail 을 남긴다
    }

    private lateinit var vpnSettingsOpen: View
    /** VPN 자동 켜기 로그의 why=launch|resume: 새로 연 화면의 첫 onResume 만 launch(뒤로 끝낸 뒤 다시 열어도 launch). */
    private var openedFresh = false
    private var resumedOnce = false
    private var isResumedNow = false

    private fun finishCheck(error: String) {
        checking = null
        setBusy(false)
        showError(error)
    }

    private fun showInfo(message: String) {
        status.setTextColor(getColor(R.color.text_muted))
        status.text = message
    }

    /** 설정 화면(0.4.0). [from] 은 어디서 열었나(app_bar·status). */
    private fun openSettings(from: String) {
        AppLog.i("Settings", "open from=$from")
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun setBusy(busy: Boolean) {
        connect.isEnabled = !busy
        connect.text = if (busy) "" else getString(R.string.connect)
        connect.contentDescription = if (busy) getString(R.string.checking) else null
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        status.setTextColor(getColor(R.color.text_muted))
        status.text = if (busy) getString(R.string.checking) else ""
    }

    private fun showError(message: String) {
        status.setTextColor(getColor(R.color.error))
        status.text = message
    }

    /**
     * 첫 화면의 뒤로 = 앱 끝내기(0.2.1). Android 12+ 는 런처 작업의 맨 아래 화면에서 뒤로를 누르면 끝내지 않고 뒤로 보내기만 해서
     * onDestroy 의 끄기가 돌지 않았다(60초 뒤에야 꺼졌다). 그래서 여기서 직접 끝낸다.
     * 홈·앱 전환·화면 꺼짐은 그대로 60초 지연 끄기.
     */
    private val backExit = object : androidx.activity.OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            AppLog.i("App", "back_exit")
            finish()
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            AppLog.i("App", "stop reason=connect_screen_back")
            io.github.tunameatball.scrcpyrelay.vpn.VpnPath.exitCleanup()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ERROR = "error"
        /** 이 프로세스에서 첫 화면을 그린 적이 있는지(App ready cold=). */
        @Volatile private var readyLogged = false
    }
}
