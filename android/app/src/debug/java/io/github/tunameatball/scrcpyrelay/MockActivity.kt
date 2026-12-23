package io.github.tunameatball.scrcpyrelay

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView

/**
 * 디버그 전용 화면 시안: `am start -n io.github.tunameatball.scrcpyrelay/.MockActivity --es screen <이름>`.
 * bar | bar_confirm | sheet(--es rate ok|follow|ignored|old, --es codec h265|fell|no_encoder|no_decoder, --ez port true 면 세로) | notice(--es notice lag_net|lag|reconnected|settings|codec) | keyboard(--es compose 조합 글) | home_normal | home_relay | settings. 배선 없이 보기 상태만 채운다.
 * 보기 화면 시안의 배경은 앱 전용 바깥 폴더의 mock_bg.png(있으면, 저장소에 넣지 않는다).
 */
class MockActivity : Activity() {
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    /** 다듬은 판(look=polished): 묶음 그릇·채움 단추·둥근 [연결]. */
    private var polished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        polished = intent.getStringExtra("look") == "polished"
        when (val screen = intent.getStringExtra("screen") ?: "home_normal") {
            "bar", "bar_confirm", "sheet", "keyboard", "notice" -> viewer(screen)
            "settings" -> settings()
            else -> home(screen)
        }
    }

    private fun insets(v: View) = v.setOnApplyWindowInsetsListener { view, i ->
        val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        view.setPadding(b.left, b.top, b.right, b.bottom); i
    }

    private fun viewer(screen: String) {
        val port = intent.getBooleanExtra("port", false)
        requestedOrientation = if (port) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        java.io.File(getExternalFilesDir(null), "mock_bg.png").takeIf { it.exists() }?.let { f ->
            root.addView(ImageView(this).apply { setImageBitmap(BitmapFactory.decodeFile(f.path)); scaleType = ImageView.ScaleType.FIT_CENTER },
                FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        val scrim = FrameLayout(this).apply { setBackgroundColor(if (screen == "sheet") 0x66000000 else 0x33000000) }
        insets(scrim)
        root.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val noop = object : ViewerQuickBar.Listener {
            override fun back() {}; override fun home() {}; override fun recents() {}; override fun keyboard() {}
            override fun openSettings() {}; override fun disconnect() {}; override fun touched() {}
        }
        if (screen == "notice") {
            scrim.setBackgroundColor(0)
            val n = io.github.tunameatball.scrcpyrelay.notice.Notice.entries.first { it.key == (intent.getStringExtra("notice") ?: "lag_net") }
            val v = StatusNotice(this)
            scrim.addView(v, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(dp(16), dp(12), dp(16), 0) })
            val seen = io.github.tunameatball.scrcpyrelay.notice.AfterReconnect.Seen(60, 0, h265 = false) // 실제 알림과 같은 이름 함수
            v.show(getString(n.text, seen.codec), n.warn, 60_000)
        } else if (screen == "sheet") {
            val sheet = ViewerSettingsSheet(this, grouped = polished, listener = object : ViewerSettingsSheet.Listener {
                override fun back() {}; override fun setFps(fps: Int) {}; override fun setRate(kbps: Int) {}; override fun setCodec(pref: Int) {}; override fun setTransport(choice: String) {}
                override fun setAudio(on: Boolean) {}; override fun setInfoVisible(on: Boolean) {}; override fun sendLog() {}
            })
            val v = sheet.build()
            val avail = resources.displayMetrics.widthPixels - dp(24)
            val w = minOf(dp(400), maxOf((avail * 0.42f).toInt(), minOf(dp(320), avail)))
            scrim.addView(v, FrameLayout.LayoutParams(w, MATCH_PARENT, Gravity.END).apply { setMargins(dp(12), dp(12), dp(12), dp(12)) })
            val mem = OwnSettings.Vals(60, if (intent.getStringExtra("rate") == "follow") 15000 else 0)
            val codec = intent.getStringExtra("codec") ?: "h265"
            fun ok(kbps: Int, cap: Boolean, pick: Int) = io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.Applied(kbps, cap, "", pick = pick, codecAvail = if (cap && codec != "no_encoder") 3 else 1,
                codecWhy = if (codec == "fell") 2 else 0)
            val video = if (codec == "h265") io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec.H265 else io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec.H264
            val own = when (intent.getStringExtra("rate")) {
                "follow" -> OwnSettings.onOk(mem, mem, 30, ok(4000, true, 1), video)
                "ignored" -> OwnSettings.onOk(mem, mem, 60, ok(8000, false, 0))
                "old" -> OwnSettings.onOk(mem, mem, 60, null)
                else -> OwnSettings.onOk(mem, mem, 60, ok(8000, true, 0), video)
            }
            sheet.canH265 = codec != "no_decoder"
            sheet.show(own, mem, transport = "udp", audio = true, info = false)
        } else if (screen == "keyboard") {
            // 키보드 입력칸: 보낸 글은 버린다(배선 없음). 폰 키보드 위에 칸, 영상은 그 위 남은 자리.
            scrim.setBackgroundColor(0)
            val dock = io.github.tunameatball.scrcpyrelay.input.KeyboardDock(this, {}, onClosed = {})
            root.addView(dock, FrameLayout.LayoutParams(minOf(dp(560), resources.displayMetrics.widthPixels - dp(32)), WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            root.setOnApplyWindowInsetsListener { _, i ->
                val ime = i.getInsets(WindowInsets.Type.ime()).bottom
                (dock.layoutParams as FrameLayout.LayoutParams).bottomMargin = ime + dp(8); dock.requestLayout()
                (root.getChildAt(0) as? ImageView)?.let { bg -> (bg.layoutParams as FrameLayout.LayoutParams).bottomMargin =
                    if (ime > 0) ime + dp(8) + dp(56) + dp(8) else 0; bg.requestLayout() }
                i
            }
            dock.open()
            intent.getStringExtra("compose")?.let { t -> dock.debugFeed("p\t$t") }
        } else {
            val bar = ViewerQuickBar(this, noop, tonal = polished)
            scrim.addView(bar.build(), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = dp(16) })
            if (screen == "bar_confirm") bar.setConfirming(true)
        }
        setContentView(root)
        window.insetsController?.hide(WindowInsets.Type.systemBars())
    }

    private fun home(screen: String) {
        setContentView(R.layout.activity_home)
        insets(findViewById(R.id.home_root))
        findViewById<TextView>(R.id.home_status_server).text = "192.0.2.10"
        findViewById<TextView>(R.id.home_status_vpn).text = getString(R.string.home_vpn_embedded_off)
        val relay = findViewById<TextView>(R.id.home_status_relay)
        val dot = findViewById<TextView>(R.id.home_status_relay_dot)
        if (screen == "home_relay") {
            relay.text = getString(R.string.relay_no_response); relay.setTextColor(getColor(R.color.error)); dot.setTextColor(getColor(R.color.error))
            findViewById<TextView>(R.id.home_status_action).apply {
                visibility = View.VISIBLE; text = getString(R.string.home_action_relay_down)
            }
        } else relay.text = getString(R.string.relay_ok, 23)
        if (polished) findViewById<View>(R.id.connect).background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33FFFFFF),
            android.graphics.drawable.GradientDrawable().apply { setColor(getColor(R.color.accent)); cornerRadius = dp(28).toFloat() }, null)
    }

    private fun settings() {
        setContentView(R.layout.activity_settings)
        insets(findViewById(R.id.settings_root))
        findViewById<TextView>(R.id.relay_host).text = "relay.example.com:27200"
        findViewById<TextView>(R.id.relay_status_text).text = getString(R.string.relay_ok, 23)
        findViewById<TextView>(R.id.relay_dot).apply { text = "●"; setTextColor(getColor(R.color.ok)) }
        findViewById<TextView>(R.id.vpn_status).text = getString(R.string.vpn_status_on_hs, 12)
        findViewById<TextView>(R.id.vpn_info).apply { visibility = View.VISIBLE; text = getString(R.string.vpn_info, "10.0.0.6/32", "vpn.example.com:51820", "AbCdEf12") }
        for (id in intArrayOf(R.id.vpn_import_box, R.id.vpn_help))
            findViewById<View>(id).visibility = View.GONE
        findViewById<View>(R.id.vpn_set_box).visibility = View.VISIBLE
        if (polished) SettingsGroups.regroup(findViewById<android.view.ViewGroup>(R.id.settings_scroll).getChildAt(0) as android.widget.LinearLayout)
    }
}
