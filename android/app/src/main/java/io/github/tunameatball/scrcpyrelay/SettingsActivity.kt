package io.github.tunameatball.scrcpyrelay

import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import io.github.tunameatball.scrcpyrelay.connect.EndpointPrefs
import io.github.tunameatball.scrcpyrelay.connect.EndpointsSection
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelSection
import io.github.tunameatball.scrcpyrelay.vpn.tunnel.showPhrased

/**
 * 설정 화면(0.4.0): 처음 한 번 정하는 것을 첫 화면에서 옮겼다. 연결 주소(EndpointsSection), VPN(TunnelSection, 1.0.2 자동 켜기 단추),
 * 앱(AdvancedSection), 정보(버전·로그 보내기·오픈소스 라이선스). 묶음마다 둥근 그릇(SettingsGroups).
 * 주소는 이 화면을 떠날 때 맞으면 저장한다(틀린 칸이 있으면 알리고 저장하지 않는다).
 */
class SettingsActivity : ComponentActivity() {
    private lateinit var endpoints: EndpointsSection
    private lateinit var vpn: TunnelSection
    private lateinit var advanced: AdvancedSection
    private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_settings)
        val root = findViewById<View>(R.id.settings_root)
        root.setOnApplyWindowInsetsListener { v, i ->
            val b = i.getInsets(Adaptive.SAFE or WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom); i
        }
        // 넓은 창: 설정 칸을 읽기 좋은 폭으로 가운데에(0.6.5).
        Adaptive.limitWidth(findViewById<android.view.ViewGroup>(R.id.settings_scroll).getChildAt(0))
        SettingsGroups.regroup(findViewById<android.view.ViewGroup>(R.id.settings_scroll).getChildAt(0) as LinearLayout)
        findViewById<View>(R.id.settings_back).setOnClickListener { onBackPressedDispatcher.onBackPressed() }

        val prefs = getSharedPreferences("main", MODE_PRIVATE)
        endpoints = EndpointsSection(this, saved = { EndpointPrefs.load(prefs) }, canCheck = { resumed }, onGo = {})
        advanced = AdvancedSection(this, prefs)
        vpn = TunnelSection(this)

        // 정보
        findViewById<TextView>(R.id.settings_version).text = RedroidApp.version(this).let { "${it.first} (${it.second})" }
        findViewById<View>(R.id.settings_send_log_row).setOnClickListener { sendLog() }
        imeSwitch.setOnCheckedChangeListener { _, on ->
            if (renderingIme) return@setOnCheckedChangeListener
            // 연결 중에만 바꿀 수 있다(중계기가 지킨다). 이 화면은 보통 연결 전이다.
            if (!io.github.tunameatball.scrcpyrelay.relay.ImeRemote.request(on, "settings")) {
                renderIme()
                imeNote.setText(R.string.ime_not_connected)
                imeNote.setTextColor(getColor(R.color.accent))
            }
        }
        // 세 손가락 메뉴: 바꾸면 다음 연결·다음 터치부터.
        findViewById<android.widget.Switch>(R.id.triple_menu_switch).apply {
            isChecked = TripleMenuPref.on(prefs)
            setOnCheckedChangeListener { _, on -> TripleMenuLog.change(prefs, on, "settings") }
        }
        findViewById<View>(R.id.settings_licenses_row).setOnClickListener { licenses() }
        AppLog.i("Settings", "shown")
    }

    @Suppress("UseSwitchCompatOrMaterialCode")
    private val imeSwitch by lazy { findViewById<android.widget.Switch>(R.id.ime_switch) }
    private val imeNote by lazy { findViewById<TextView>(R.id.ime_note) }
    private var renderingIme = false

    /** 화면 키보드 줄: 연결 중이면 중계기가 알려 준 상태, 아니면 마지막으로 본 상태(모르면 꺼짐). */
    private fun renderIme() {
        val st = io.github.tunameatball.scrcpyrelay.relay.ImeRemote.state
        renderingIme = true
        imeSwitch.isChecked = st?.wantOn ?: (io.github.tunameatball.scrcpyrelay.relay.ImeRemote.lastKnown() ?: false)
        renderingIme = false
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        renderIme()
        io.github.tunameatball.scrcpyrelay.relay.ImeRemote.onChange = { runOnUiThread { renderIme() } }
        endpoints.resume()
        vpn.start()
    }

    override fun onPause() {
        resumed = false
        io.github.tunameatball.scrcpyrelay.relay.ImeRemote.onChange = null
        endpoints.pause()
        vpn.stop()
        // 떠날 때 주소를 저장한다. 틀린 칸이 있으면 알린다(저장된 값은 그대로).
        if (!endpoints.saveIfValid()) Toast.makeText(this, R.string.settings_endpoints_not_saved, Toast.LENGTH_LONG).show()
        super.onPause()
    }

    override fun onDestroy() {
        endpoints.destroy()
        super.onDestroy()
    }

    /** 진단 로그 보내기가 켜져 있을 때만 보이는 줄(AdvancedSection). 꺼져 있으면 LogSync 가 아무것도 보내지 않는다. */
    private fun sendLog() {
        AppLog.i("Settings", "send_log")
        val line = "${AppLog.now()} app=${RedroidApp.version(this).first} user_report where=settings"
        io.github.tunameatball.scrcpyrelay.log.LogSync.mark(line) { ok ->
            val msg = when {
                ok -> R.string.settings_log_sent
                io.github.tunameatball.scrcpyrelay.log.LogSync.relayUploadOff -> R.string.settings_log_relay_off
                else -> R.string.settings_log_no_target
            }
            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        }
    }

    private fun licenses() {
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.settings_licenses)
            .setMessage(R.string.settings_licenses_text)
            .setPositiveButton(android.R.string.ok, null)
            .showPhrased()
    }
}
