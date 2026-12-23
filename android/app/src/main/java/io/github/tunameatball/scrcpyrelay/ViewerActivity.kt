package io.github.tunameatball.scrcpyrelay

import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.LogSync
import io.github.tunameatball.scrcpyrelay.scrcpy.ControlWriter
import io.github.tunameatball.scrcpyrelay.scrcpy.ScrcpyServer
import io.github.tunameatball.scrcpyrelay.session.SessionController
import io.github.tunameatball.scrcpyrelay.stats.FrameStats

/**
 * 전체화면 영상과 조작. 화면에 보이는 동안만 연결하고, 끊기면 다시 붙는다.
 * 연결 고리는 [SessionController], 이 화면은 화면 일(메뉴·정보·방향·끊기 대기)과 수명만 맡는다.
 */
class ViewerActivity : androidx.activity.ComponentActivity(), SurfaceHolder.Callback, SessionController.Host {

    private lateinit var frame: AspectFrame
    private lateinit var surfaceView: SurfaceView
    private lateinit var host: String
    private var port = io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.PORT
    private lateinit var ctrl: SessionController

    private lateinit var overlay: ViewerOverlay
    /** 키보드 입력칸. */
    private lateinit var keyboard: io.github.tunameatball.scrcpyrelay.input.KeyboardDock
    /** 영상 위 터치 → Redroid, 세 손가락 더블탭 → 메뉴([TouchRouter]). */
    private val touch by lazy {
        TouchRouter(
            videoSize = { frame.videoWidth to frame.videoHeight },
            surface = { surfaceView },
            touchTimes = { ctrl.rec.touchTimes },
            send = { action -> ctrl.sendControl(io.github.tunameatball.scrcpyrelay.stats.InputStats.Kind.TOUCH, action) },
            onMenu = { showMenu("세 손가락 더블탭") },
            tripleMenuOn = { TripleMenuPref.on(getSharedPreferences("main", MODE_PRIVATE)) },
        )
    }

    // 정보 표시(1초마다).
    private var lastStatAt = 0L
    private var lastStatFrames = 0L
    private var lastStatBytes = 0L

    /** 이 기기의 접두(ANDROID_ID 에서). 중계기가 같은 접두의 옛 시청자를 닫고, 로그 폴더 이름에 쓴다. */
    private val devicePrefix: Int by lazy { RedroidApp.devicePrefix(this) }

    /** 메뉴의 연결 방식(TCP/UDP). 고른 방식부터 다시 연결한다. */
    private fun setTransport(choice: String) {
        AppLog.i("Config", "transport_setting_changed to=$choice")
        ctrl.startTransport()
        ctrl.restartForSetting("연결 방식 변경($choice)", getString(R.string.transport_changing))
    }

    private fun setAudio(on: Boolean) {
        if (on == ctrl.audioOn) return
        ctrl.audioOn = on
        getSharedPreferences("main", MODE_PRIVATE).edit().putBoolean(KEY_AUDIO, on).apply()
        overlay.setAudioSelected(on)
        AppLog.i("Config", "audio_setting_changed to=${if (on) "on" else "off"}")
        // 공유 서버는 소리를 늘 잡는다. 이 기기에 소리를 보낼지만 바뀌어 다시 붙는다(HELLO 소리 비트).
        ctrl.restartForSetting("소리 설정 변경", getString(R.string.audio_changing))
    }

    private fun setFps(fps: Int) {
        if (!pick(OwnSettings.KEY_FPS, fps, { it.fps }) { it.copy(fps = fps) }) return
        ctrl.maxFps = fps
        AppLog.i("Config", "fps_setting_changed to=$fps")
        // 서버 max_fps 는 실행 인자라, 바꾸려면 다시 연결한다. 공유 서버라 다른 시청자에게도 걸린다.
        ctrl.restartForSetting("프레임 수 설정 변경(max_fps=$fps)", getString(R.string.fps_changing), shared = true)
    }

    private fun setRate(kbps: Int) {
        if (!pick(OwnSettings.KEY_KBPS, kbps, { it.kbps }) { it.copy(kbps = kbps) }) return
        AppLog.i("Config", "bitrate_setting_changed to=$kbps")
        ctrl.restartForSetting("비트레이트 설정 변경(kbps=$kbps)", getString(R.string.fps_changing), shared = true)
    }

    private fun setCodec(pref: Int) {
        if (!pick(OwnSettings.KEY_CODEC, pref, { it.codec }) { it.copy(codec = pref) }) return
        AppLog.i("Config", "codec_setting_changed to=$pref")
        ctrl.restartForSetting("영상 코덱 설정 변경(pref=$pref)", getString(R.string.fps_changing), shared = true)
    }

    /** 고른 값을 이 기기에 기억한다. 화면에 보이던 값과 같으면(다른 기기를 따르는 중일 수 있다) 다시 붙지 않는다(false). */
    private fun pick(key: String, v: Int, of: (OwnSettings.Vals) -> Int, set: (OwnSettings.Vals) -> OwnSettings.Vals): Boolean {
        val p = getSharedPreferences("main", MODE_PRIVATE)
        val same = of(ctrl.own.shown(OwnSettings.mem(p))) == v
        p.edit().putInt(key, v).apply()
        if (!same) ctrl.own = ctrl.own.changed(set)
        showPicture()
        return !same
    }

    private fun showPicture() = overlay.setPicture(ctrl.own, OwnSettings.mem(getSharedPreferences("main", MODE_PRIVATE)))

    /** 메뉴 "로그 전송": 표시를 남기고(로그·서버 marks.log) 곧바로 올리기를 한 번 한다. */
    private fun markNow() {
        // 진단 로그 보내기가 꺼져 있으면 메뉴에 없다(설정에서 켠다). 중계기에 아무것도 보내지 않는다.
        if (!LogSync.isEnabled(this)) return
        // 10초 안에 다시 누르면 무시한다(두 번 눌림 막기).
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (lastMarkAt > 0 && nowMs - lastMarkAt < MARK_REPEAT_MS) {
            AppLog.i("Mark", "ignored_repeat since_ms=${nowMs - lastMarkAt}")
            overlay.showHint(getString(R.string.mark_repeat))
            return
        }
        lastMarkAt = nowMs
        val (vName, _) = RedroidApp.version(this)
        val prefix = ScrcpyServer.prefixHex(devicePrefix)
        AppLog.i("Mark", "user_report fps_setting=${ctrl.maxFps}")
        val line = "${AppLog.now()} prefix=$prefix app=$vName user_report"
        LogSync.mark(line) { ok ->
            runOnUiThread { Toast.makeText(this, if (ok) R.string.log_mark_sent else R.string.log_mark_failed, Toast.LENGTH_SHORT).show() }
        }
    }

    private var lastMarkAt = 0L

    /**
     * 사용자가 끊으려 할 때(뒤로·연결 끊기). 진단 로그 보내기가 꺼져 있으면(기본) 바로 닫는다.
     * 켜져 있으면 바로 끊지 않고 "로그 전송 중… N/M KB" 와 [그냥 끊기] 를 보이고, 올리기가 끝나면 저절로 끊는다.
     *
     * 끊는 순서: 영상·조작을 멈춘다 → 연결 고리가 Session end·Session summary 를 남긴다 → 그 줄까지 담아 올린다 →
     * 세션을 닫는다(onStop). 끝 줄이 다음 연결이 아니라 이번에 중계기에 닿게.
     */
    private fun requestDisconnect() {
        if (ctrl.disconnectRequested) return
        if (!ctrl.everConnected) { ctrl.markDisconnect(); finish(); return }
        disconnectAt = android.os.SystemClock.elapsedRealtime()
        if (!LogSync.isEnabled(this)) {
            AppLog.i("Viewer", "disconnect_requested upload=off")
            ctrl.requestDisconnect()
            finish()
            return
        }
        AppLog.i("Viewer", "disconnect_requested")
        overlay.showUploadWait(uploadWaitText()) {
            LogSync.cancel("user")
            finish()
        }
        ctrl.requestDisconnect()
        // 로그 올리기를 기다리며 250ms 마다 진행을 보이고, 끝 줄과 올리기가 끝나면 닫는다.
        lifecycleScope.launch {
            while (!isFinishing) {
                if (ctrl.endLogged && !LogSync.busy) {
                    AppLog.i("Viewer", "disconnect_after_upload")
                    finish()
                    break
                }
                overlay.updateUploadWait(uploadWaitText())
                delay(250)
            }
        }
        // 끝 줄을 기다리다 막히지 않게(연결 고리가 어딘가 막혔을 때) 8초 뒤엔 그냥 끝낸다.
        lifecycleScope.launch { delay(8_000); if (!ctrl.endLogged && !isFinishing) { AppLog.w("Viewer", "disconnect_end_timeout"); finish() } }
    }

    private var disconnectAt = 0L
    /** 첫 화면의 [연결] 시각(onStop 의 Connect fail 줄). 첫 화면이 나오면 컨트롤러가 Connect done 을 남기고 이것도 0 이 된다. */
    private var connectT0 = 0L

    private fun uploadWaitText() =
        if (LogSync.totalBytes == 0L) getString(R.string.upload_preparing)
        else getString(R.string.upload_progress, ((LogSync.sentBytes + 1023) / 1024).toInt(), ((LogSync.totalBytes + 1023) / 1024).toInt())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, back)
        // 늘 중계기로 붙는다. host·port 는 중계기 주소다(닿는지 확인·VPN·로그 올리기도 중계기로).
        val relay = io.github.tunameatball.scrcpyrelay.connect.TransportSelector.relayAddr(null, intent.getStringExtra(EXTRA_RELAY_HOST),
            intent.getIntExtra(EXTRA_RELAY_PORT, 0), intent.getStringExtra(EXTRA_HOST) ?: io.github.tunameatball.scrcpyrelay.connect.Endpoints.DEFAULT_HOST, io.github.tunameatball.scrcpyrelay.relay.RelayProtocol.PORT)
        host = relay.first
        port = relay.second
        AppLog.setServerHost(host)
        connectT0 = intent.getLongExtra(EXTRA_CONNECT_T0, 0L)
        ctrl = SessionController(this, this, host, port, devicePrefix, connectT0, intent.getLongExtra(EXTRA_REACH_MS, 0L),
            intent.getStringExtra(EXTRA_RELAY_HOST) to intent.getIntExtra(EXTRA_RELAY_PORT, 0))
        intent.getStringExtra(EXTRA_DEBUG_LATENCY)?.let { // 시험용: 처음부터 이 옵션으로
            ctrl.latency = LatencyOpts.parseDebug(ctrl.latency, it)
            AppLog.i("Config", "debug_latency spec=${AppLog.q(it)} now=${AppLog.q(ctrl.latency.toString())} at=start")
        }
        ctrl.startTransport()

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // 숨긴 시스템 바 자리까지 영상에 쓴다(안 하면 내비게이션 바 폭만큼 회색 띠가 남는다).
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        frame = AspectFrame(this).apply { setBackgroundColor(Color.BLACK) }
        surfaceView = SurfaceView(this).apply {
            tag = AspectFrame.VIDEO_TAG
            holder.addCallback(this@ViewerActivity)
            setOnTouchListener { _, e -> touch.onVideoTouch(e); true }
        }
        frame.addView(surfaceView)

        ctrl.maxFps = OwnSettings.mem(getSharedPreferences("main", MODE_PRIVATE)).fps
        ctrl.audioOn = getSharedPreferences("main", MODE_PRIVATE).getBoolean(KEY_AUDIO, true)
        ctrl.audioCodec = audioCodecPref(getSharedPreferences("main", MODE_PRIVATE))
        overlay = ViewerOverlay(this, object : ViewerOverlay.Actions {
            // 메뉴 단추가 Redroid 에 닿은 일: 홈·최근 앱은 앞의 앱을 내린다. sent=0 이면 세션이 없어 보내지 않았다.
            override fun back() { logMenuKey("back"); ctrl.sendControl { it.back() } }
            override fun home() { logMenuKey("home"); ctrl.sendControl { it.keyPress(ControlWriter.KEYCODE_HOME) } }
            override fun recents() { logMenuKey("recents"); ctrl.sendControl { it.keyPress(ControlWriter.KEYCODE_APP_SWITCH) } }
            override fun keyboard() = openKeyboard()
            override fun toggleInfo() = this@ViewerActivity.toggleInfo()
            override fun disconnect() = requestDisconnect()
            override fun setFps(fps: Int) = this@ViewerActivity.setFps(fps)
            override fun setRate(kbps: Int) = this@ViewerActivity.setRate(kbps)
            override fun setCodec(pref: Int) = this@ViewerActivity.setCodec(pref)
            override fun markNow() = this@ViewerActivity.markNow()
            override fun setAudio(on: Boolean) = this@ViewerActivity.setAudio(on)
            override fun setTransport(choice: String) = this@ViewerActivity.setTransport(choice)
        })
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(frame, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        keyboard = io.github.tunameatball.scrcpyrelay.input.KeyboardDock(this, ::sendKeyboard, afterSent = { r -> ctrl.afterControl(r) }, onClosed = { why -> autoKeyboard.closed(); fitVideoToKeyboard(); hideRemoteIme(why) },
            // ③ 조합 보이기: 설정을 켰고, 입력기 길이 up 이고, 지금 칸이 조합을 받을 때만(password 칸은 아님).
            remoteCompose = {
                io.github.tunameatball.scrcpyrelay.input.ComposePref.on(getSharedPreferences("main", MODE_PRIVATE)) &&
                    io.github.tunameatball.scrcpyrelay.relay.ImeRemote.linkUp && io.github.tunameatball.scrcpyrelay.relay.ImeRemote.focus?.comp == true
            })
        root.addView(keyboard, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL))
        // 키보드가 뜨면 입력칸을 그 위에 두고, 영상은 남은 자리에 맞춰 줄인다(앱 입력칸이 키보드에 가리지 않게).
        root.setOnApplyWindowInsetsListener { _, insets ->
            imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
            keyboard.onImeVisible(insets.isVisible(WindowInsets.Type.ime()))
            fitVideoToKeyboard()
            insets
        }
        showPicture()
        overlay.setAudioSelected(ctrl.audioOn)
        setContentView(root)

        // 메뉴는 세 손가락 더블탭으로 연다. 세 손가락 터치는 Redroid 로 보내지 않는다.
        // 휴대폰 뒤로 제스처는 기본 동작(이 화면을 닫음 = 연결 끊기) 그대로 둔다. Redroid 의 뒤로는 메뉴에서 보낸다.
    }

    /**
     * 시험용(adb root 로만 — 이 화면은 내보내지 않는다): `am start -f 0x20000000 -n …/.ViewerActivity --es debug_audio on|off` 은
     * 메뉴의 소리 단추와 같은 길로 바꾼다. 실서버 시험에서 세 손가락 메뉴(Redroid 에 닿는 DOWN)를 쓰지 않으려고.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_DEBUG_AUDIO)?.let {
            AppLog.i("Config", "debug_audio to=$it")
            setAudio(it == "on")
        }
        if (intent.getBooleanExtra(EXTRA_DEBUG_MENU, false)) showMenu("debug")
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) intent.getStringExtra(EXTRA_DEBUG_KEYBOARD)?.let { b64 ->
            val script = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
            keyboard.debugFeed(script, intent.getLongExtra(EXTRA_DEBUG_KEYBOARD_GAP, 40))
        }
        intent.getStringExtra(EXTRA_DEBUG_LATENCY)?.let { spec ->
            ctrl.latency = LatencyOpts.parseDebug(ctrl.latency, spec)
            ctrl.encOptsFailed = false
            ctrl.startTransport()
            AppLog.i("Config", "debug_latency spec=${AppLog.q(spec)} now=${AppLog.q(ctrl.latency.toString())}")
            ctrl.restartForSetting("지연 옵션 변경(시험)", getString(R.string.fps_changing))
        }
    }

    private fun logMenuKey(key: String) = AppLog.i("Menu", "key key=$key sent=${if (ctrl.session != null) 1 else 0}")

    private fun showMenu(reason: String) {
        if (!overlay.menuVisible) Log.i(TAG, "메뉴 열기: $reason")
        overlay.showMenu() // 막대는 손대지 않으면 저절로 숨는다(ViewerOverlay)
    }

    private fun hideMenu() {
        overlay.hideMenu()
    }

    // ── 키보드 입력 ──

    private var imeBottom = 0

    /** 원격 입력기 포커스 알림: 앱 입력칸이 키보드를 원하면 칸을 저절로 열고 떠나면 닫는다. */
    private val autoKeyboard = io.github.tunameatball.scrcpyrelay.input.AutoKeyboard()
    private val autoClose = Runnable {
        if (autoKeyboard.closeDue(keyboard.isOpen)) keyboard.close("auto")
    }

    private fun onImeFocus(f: io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.Focus?) {
        when (autoKeyboard.onInfo(f, keyboard.isOpen)) {
            io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.Act.OPEN -> {
                window.decorView.removeCallbacks(autoClose)
                // 메뉴가 열려 있으면 닫는다(칸·폰 키보드가 메뉴를 가리지 않게).
                overlay.hideMenu()
                keyboard.open(f?.kind ?: "text", why = "auto")
                // 처음 저절로 열렸을 때 한 번: 영상을 누르면 앱 입력창이 닫힐 수 있다(바깥 터치).
                val p = getSharedPreferences("main", MODE_PRIVATE)
                if (!p.getBoolean(KEY_KEYBOARD_AUTO_HINT, false)) {
                    p.edit().putBoolean(KEY_KEYBOARD_AUTO_HINT, true).apply()
                    overlay.showHint(getString(R.string.keyboard_auto_hint), top = true)
                }
            }
            io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.Act.CLOSE_LATER -> {
                window.decorView.removeCallbacks(autoClose)
                window.decorView.postDelayed(autoClose, io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.CLOSE_DELAY_MS)
            }
            io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.Act.NONE -> {}
        }
        // 입력기 띠 자리(ime_top)가 늦게 와도 가로 밀어 올리기를 다시 맞춘다.
        if (keyboard.isOpen) fitVideoToKeyboard()
    }

    /**
     * 사용자가 칸을 닫았으면(닫기 단추·폰 키보드 내리기) Redroid 입력기도 숨긴다: 앱 입력창이 열린 채 남으면 채팅칸을 다시 눌러도
     * 새 show 가 없어 칸이 열리지 않는다. 실제 폰에서 키보드를 내린 것과 같다. 저절로 닫힘(앱이 먼저 닫음)·화면 떠남은 보내지 않는다.
     */
    private fun hideRemoteIme(why: String) {
        if (why != "button" && why != "ime_hidden") return
        val f = io.github.tunameatball.scrcpyrelay.relay.ImeRemote.focus ?: return
        if (!io.github.tunameatball.scrcpyrelay.relay.ImeRemote.linkUp || !f.show) return
        AppLog.i("Keyboard", "remote_hide why=$why sid=${f.sid}")
        // 조작 스레드 차례로: 닫을 때 마저 보낸 글 뒤에 간다.
        ctrl.sendControl { _ -> io.github.tunameatball.scrcpyrelay.relay.ImeRemote.sendEdit(io.github.tunameatball.scrcpyrelay.relay.ImeEdit.hide(f.sid)) }
    }

    private fun openKeyboard() {
        autoKeyboard.userOpened()
        keyboard.open(io.github.tunameatball.scrcpyrelay.relay.ImeRemote.focus?.kind ?: "text")
        val p = getSharedPreferences("main", MODE_PRIVATE)
        if (!p.getBoolean(KEY_KEYBOARD_HINT, false)) {
            p.edit().putBoolean(KEY_KEYBOARD_HINT, true).apply()
            overlay.showHint(getString(R.string.keyboard_first_hint), top = true)
        }
    }

    /** 키보드 칸의 마지막 키 누름이 원격 입력기로 갔나(조작 스레드만). */
    private var keyDownViaIme = false

    /**
     * 키보드 칸이 내보낸 것. 원격 입력기가 붙어 있으면 글은 COMMIT, 키는 DELETE·ACTION·KEY 로(IME_EDIT, 조작 연결 차례 그대로).
     * 아니면(또는 보내다 끊기면) INJECT_TEXT·SET_CLIPBOARD·키코드.
     */
    private fun sendKeyboard(o: io.github.tunameatball.scrcpyrelay.input.SendQueue.Out) = ctrl.sendControl { w ->
        // 조작 스레드에서(CTRL 과 같은 차례, 화면 스레드에서 소켓을 쓰지 않는다).
        val ime = io.github.tunameatball.scrcpyrelay.relay.ImeRemote
        when (o) {
            is io.github.tunameatball.scrcpyrelay.input.SendQueue.Commit ->
                if (io.github.tunameatball.scrcpyrelay.relay.ImeEdit.chunks(o.text).all { ime.sendEdit(io.github.tunameatball.scrcpyrelay.relay.ImeEdit.commit(it)) }) {
                    io.github.tunameatball.scrcpyrelay.input.ImeEditStats.viaIme.incrementAndGet()
                } else {
                    // 끊겼다: 예전 길로(앞 조각이 이미 갔을 수 있다 — 드물어 받아들인다).
                    io.github.tunameatball.scrcpyrelay.input.ImeEditStats.fallback.incrementAndGet()
                    when (val p = io.github.tunameatball.scrcpyrelay.input.TextPlan.plan(o.text)) {
                        is io.github.tunameatball.scrcpyrelay.input.TextPlan.Clipboard -> w.clipboard(p.text, paste = true)
                        is io.github.tunameatball.scrcpyrelay.input.TextPlan.Inject -> p.parts.forEach { part -> w.injectText(part) }
                        null -> {}
                    }
                }
            is io.github.tunameatball.scrcpyrelay.input.SendQueue.Key -> when {
                // 원격 입력기 길은 누름 하나로 충분하다: 그 누름이 IME 로 갔으면 뗌은 버린다(예전 길로 갔으면 뗌도 예전 길로).
                o.action != 0 -> if (keyDownViaIme) keyDownViaIme = false else w.key(o.action, o.keycode, o.meta)
                else -> {
                    val edit = if (ime.linkUp) io.github.tunameatball.scrcpyrelay.relay.ImeEdit.fromKey(o.action, o.keycode, o.meta) else null
                    if (edit != null && ime.sendEdit(edit)) {
                        keyDownViaIme = true
                        io.github.tunameatball.scrcpyrelay.input.ImeEditStats.viaIme.incrementAndGet()
                    } else {
                        // 입력기 길로 갈 키였는데 못 보냈다(끊김): 예전 길(fallback).
                        if (edit != null) io.github.tunameatball.scrcpyrelay.input.ImeEditStats.fallback.incrementAndGet()
                        keyDownViaIme = false; w.key(o.action, o.keycode, o.meta)
                    }
                }
            }
            is io.github.tunameatball.scrcpyrelay.input.SendQueue.Text -> w.injectText(o.text)
            is io.github.tunameatball.scrcpyrelay.input.SendQueue.Paste -> w.clipboard(o.text, paste = true)
            // ③ 조합: 입력기 길로만(지금 칸의 sid 를 실어 입력기가 낡은 칸의 조합을 버리게). 끊겼으면 버린다(확정 글은 예전 길로 간다).
            is io.github.tunameatball.scrcpyrelay.input.SendQueue.Compose -> {
                val sent = ime.focus?.let { f -> ime.sendEdit(io.github.tunameatball.scrcpyrelay.relay.ImeEdit.compose(o.text, f.sid)) } == true
                (if (sent) io.github.tunameatball.scrcpyrelay.input.ImeEditStats.viaIme else io.github.tunameatball.scrcpyrelay.input.ImeEditStats.composeDrop).incrementAndGet()
            }
        }
    }

    /**
     * 키보드가 떠 있으면 입력칸을 그 위에 둔다. 세로는 영상을 입력칸 위 남은 자리로 줄이고, 가로는 영상을 원래 크기로 두고 칸 위로
     * 밀어 올린다(가로 키보드는 화면 절반 넘게 차지해 줄이면 화면을 볼 수 없다). 닫히면 처음대로.
     */
    private fun fitVideoToKeyboard() {
        val open = keyboard.isOpen
        val gap = (8 * resources.displayMetrics.density).toInt()
        val side = (16 * resources.displayMetrics.density).toInt()
        (keyboard.layoutParams as FrameLayout.LayoutParams).let { lp ->
            val w = resources.displayMetrics.widthPixels
            val maxW = (560 * resources.displayMetrics.density).toInt()
            lp.width = minOf(maxW, w - 2 * side)
            lp.bottomMargin = imeBottom + gap
            keyboard.layoutParams = lp
        }
        val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val videoBottom = if (open && imeBottom > 0 && !landscape) imeBottom + gap + keyboard.height.coerceAtLeast((56 * resources.displayMetrics.density).toInt()) + gap else 0
        (frame.layoutParams as FrameLayout.LayoutParams).let { lp ->
            if (lp.bottomMargin != videoBottom) { lp.bottomMargin = videoBottom; frame.layoutParams = lp }
        }
        // 가로: 영상은 원래 크기 그대로 두되 칸 위로 밀어 올린다 — 앱 입력창(Unity 는 화면 아래쪽)이 칸 바로 위에
        // 보이게(안드로이드 ADJUST_PAN 처럼, 화면 위쪽이 잠깐 화면 밖으로). 폰 키보드가 가로 화면의 2/3 를 덮어 덮기만 하면 입력창이 가렸다.
        if (open && imeBottom > 0 && landscape) frame.post {
            // 입력기 띠 윗변(앱 입력창 바로 아래, 입력기가 알림)을 칸 바로 위로. 모르면 영상 아랫변을.
            // 띠 윗변을 칸보다 16dp 더 위에: 입력창 아래 여백·밑줄이 칸에 걸리지 않게(에뮬레이터 흉내 입력창).
            val room = gap + (16 * resources.displayMetrics.density).toInt()
            val shift = io.github.tunameatball.scrcpyrelay.input.AutoKeyboard.panPx(frame.top + surfaceView.top, surfaceView.height, keyboard.top, room,
                io.github.tunameatball.scrcpyrelay.relay.ImeRemote.focus?.imeTopRatio)
            if (frame.translationY != -shift.toFloat()) {
                frame.translationY = -shift.toFloat()
                AppLog.i("Keyboard", "pan px=$shift ratio=${io.github.tunameatball.scrcpyrelay.relay.ImeRemote.focus?.imeTopRatio ?: "-"}")
            }
        } else if (frame.translationY != 0f) frame.translationY = 0f
    }

    /** 정보 칸을 1초마다 새로 그린다(보일 때만). */
    private var infoTick: Job? = null

    private fun toggleInfo() {
        infoTick?.cancel()
        AppLog.i("Config", "info_changed to=${if (overlay.infoVisible) "off" else "on"} where=viewer")
        if (overlay.infoVisible) {
            overlay.setInfoVisible(false)
        } else {
            overlay.setInfoVisible(true)
            lastStatAt = 0L
            infoTick = lifecycleScope.launch { while (true) { updateInfo(); delay(1_000) } }
        }
    }

    /** 디코더 이름을 줄인다: c2.exynos.h264.decoder → exynos.h264, OMX.qcom.video.decoder.avc → qcom.video.avc 꼴. */
    private fun shortDecoderName(name: String?): String {
        if (name == null) return "-"
        val short = name.removePrefix("c2.").removePrefix("OMX.").removeSuffix(".decoder").replace(".decoder.", ".")
        return if (short.length <= 22) short else short.take(21) + "…"
    }

    /** 해상도, 받은 fps(1초 평균), 수신 kbps, 디코더 이름. */
    private fun updateInfo() {
        val now = System.nanoTime()
        val d = ctrl.currentDecoder
        val frames = d?.framesRendered ?: 0L
        val bytes = ctrl.statBytes
        val text = if (lastStatAt == 0L || d == null) {
            getString(R.string.info_measuring)
        } else {
            val secs = (now - lastStatAt) / 1e9
            val fps = (frames - lastStatFrames).coerceAtLeast(0) / secs
            val kbps = (bytes - lastStatBytes).coerceAtLeast(0) * 8 / 1000.0 / secs
            getString(R.string.info_line, frame.videoWidth, frame.videoHeight, ctrl.maxFps, fps, kbps, shortDecoderName(d.name) + (d.lowLatency?.let { " ($it)" } ?: ""))
        }
        lastStatAt = now
        lastStatFrames = frames
        lastStatBytes = bytes
        val diag = if (d == null) "" else "\n" + FrameStats.format(getString(R.string.info_stats), ctrl.frameStats.summary(android.os.SystemClock.elapsedRealtimeNanos()))
        overlay.setInfo(text + diag)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        AppLog.i("Life", "focus has=$hasFocus")
        if (hasFocus) hideSystemBars()
        if (::keyboard.isInitialized) keyboard.onWindowFocus(hasFocus)
    }

    override fun onResume() {
        super.onResume()
        AppLog.i("Life", "onResume ${screenState()}")
        hideSystemBars()
        // 앱 입력칸 포커스: 보이는 동안만 듣는다.
        io.github.tunameatball.scrcpyrelay.relay.ImeRemote.onInfo = { f -> runOnUiThread { if (!isFinishing) onImeFocus(f) } }
    }

    /** 영상 화면은 연결 중·다시 연결 중에도 몰입 모드(상태 바·내비게이션 숨김)를 유지한다. */
    private fun hideSystemBars() {
        window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }

    private var pathProbe: io.github.tunameatball.scrcpyrelay.log.PathProbe? = null
    private val monitor by lazy { io.github.tunameatball.scrcpyrelay.log.DeviceMonitor(applicationContext) }

    override fun onStart() {
        super.onStart()
        AppLog.i("Viewer", "start host=$host port=$port fps_setting=${ctrl.maxFps} audio_setting=${if (ctrl.audioOn) "on" else "off"}")
        io.github.tunameatball.scrcpyrelay.vpn.VpnPath.lifecycle(io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelLifecycle.Event.VIEW_START)
        ctrl.rec.markTunnelBase()
        LogSync.setTarget(LogSync.Target(host, port, ScrcpyServer.prefixHex(devicePrefix), RedroidApp.version(this).let { "${it.first} (${it.second})" }))
        logConfigSnapshot()
        monitor.start()
        pathProbe = io.github.tunameatball.scrcpyrelay.log.PathProbe(applicationContext, host).also { it.start() }
        ctrl.start()
    }

    /**
     * 메뉴가 열려 있으면 뒤로 = 메뉴 닫기. 닫혀 있으면 기본 동작(화면 닫기 = 연결 끊기). OnBackPressedDispatcher.
     * 세 손가락 메뉴를 껐으면 닫혀 있을 때의 뒤로는 메뉴를 연다 — 메뉴에 들어갈 다른 길이 없어서. 끊기는 막대의 [끊기](두 번 누름).
     */
    private val back = object : androidx.activity.OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            when {
                overlay.menuVisible -> overlay.backPressed()
                keyboard.isOpen -> keyboard.close("back")
                overlay.uploadWaitVisible -> {} // 기다리는 중엔 뒤로를 한 번 더 눌러도 [그냥 끊기] 로만 끊는다
                !TripleMenuPref.on(getSharedPreferences("main", MODE_PRIVATE)) -> showMenu("뒤로")
                else -> requestDisconnect()
            }
        }
    }

    override fun onPause() {
        AppLog.i("Life", "onPause")
        io.github.tunameatball.scrcpyrelay.relay.ImeRemote.onInfo = null
        window.decorView.removeCallbacks(autoClose)
        hideMenu()
        keyboard.close("pause")
        super.onPause()
    }

    override fun onStop() {
        AppLog.i("Viewer", "stop finishing=$isFinishing for_error=$finishingForError")
        // 보는 중이 끝났다: 이 뒤 앱이 뒤로 가면 내장 터널은 60초 뒤 꺼진다. 앱 전체 뒤로 알림보다 먼저.
        io.github.tunameatball.scrcpyrelay.vpn.VpnPath.lifecycle(io.github.tunameatball.scrcpyrelay.vpn.tunnel.TunnelLifecycle.Event.VIEW_END)
        if (isFinishing && disconnectAt > 0) {
            // 끊기를 누른 때부터 화면이 닫힐 때까지(업로드 기다림 포함).
            val now = android.os.SystemClock.elapsedRealtime()
            val endAt = ctrl.endLoggedAt
            AppLog.i("Viewer", "disconnect_done ms=${now - disconnectAt} upload_wait_ms=${if (endAt > 0) now - endAt else 0} result=ok")
            disconnectAt = 0
        }
        if (isFinishing && connectT0 > 0 && !ctrl.everConnected) {
            AppLog.i("Connect", "fail total_ms=${android.os.SystemClock.elapsedRealtime() - connectT0} stage=${if (finishingForError) "session" else "cancelled"} " +
                "result=${if (finishingForError) "fail" else "cancelled"} ${io.github.tunameatball.scrcpyrelay.log.DeviceMonitor.connectFailFields(applicationContext)}")
            connectT0 = 0L
            // 첫 화면 없이 닫힌 보기: 이번 줄들을 바로 올린다. 중계기에 닿은 적이 없으면 첫 화면에서 닿을 때 올린다.
            LogSync.onConnectFail(relayReached = ctrl.relayReached, delayMs = CONNECT_FAIL_SYNC_DELAY_MS)
        }
        monitor.stop()
        pathProbe?.stop()
        pathProbe = null
        // 홈·최근 앱으로 백그라운드로 갈 때(끊기 버튼·뒤로가 아닐 때): 대기 화면 없이 스냅숏을 올려 본다(실패하면 로그만).
        if (!isFinishing && ctrl.everConnected) LogSync.requestSync("background")
        LogSync.onDisconnected()
        // 백그라운드로 가면 끊는다. 소켓이 닫히면 중계기가 이 시청자를 뗀다(공유 서버는 중계기가 관리).
        ctrl.stop("화면을 벗어남(onStop)")
        super.onStop()
    }

    /** 보기 화면을 열 때 설정 한 줄. */
    private fun logConfigSnapshot() {
        val p = getSharedPreferences("main", MODE_PRIVATE)
        AppLog.i("Config", io.github.tunameatball.scrcpyrelay.log.ConfigSnapshot.line(io.github.tunameatball.scrcpyrelay.log.ConfigSnapshot.Values(
            fps = ctrl.maxFps, transport = io.github.tunameatball.scrcpyrelay.connect.TransportPref.get(this), audioOn = ctrl.audioOn, codec = ctrl.audioCodec,
            gainPct = io.github.tunameatball.scrcpyrelay.audio.AppGain.current, compose = io.github.tunameatball.scrcpyrelay.input.ComposePref.on(p),
            imeOn = io.github.tunameatball.scrcpyrelay.relay.ImeRemote.lastKnown(), vpnAuto = io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.isOn(this),
            info = overlay.infoVisible, logUpload = LogSync.isEnabled(this), tripleMenu = TripleMenuPref.on(p), bitrateKbps = OwnSettings.mem(p).kbps, codecPref = OwnSettings.mem(p).codec)))
    }

    // ── SessionController.Host ──

    override fun surface(): android.view.Surface = surfaceView.holder.surface

    override fun showStatus(text: String?, detail: String?) = runOnUiThread { overlay.showStatus(text, detail) }

    override fun onVideoSize(width: Int, height: Int) = runOnUiThread {
        frame.setVideoSize(width, height)
        requestedOrientation = if (width >= height) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
    }

    override fun onFirstFrame() {
        if (!hintChecked) { hintChecked = true; maybeShowHint() }
    }

    override fun onSharedApplied() {}

    override fun onNotice(n: io.github.tunameatball.scrcpyrelay.notice.Notice, arg: String, extra: String) = runOnUiThread {
        val shown = io.github.tunameatball.scrcpyrelay.notice.NoticePref.on(getSharedPreferences("main", MODE_PRIVATE)) && !ctrl.disconnectRequested && overlay.showNotice(n, arg)
        AppLog.i("Notice", "key=${n.key} shown=${if (shown) 1 else 0}$extra")
    }

    override fun onSharedSettings(rememberFps: Int?) {
        // 소리 코덱은 이 기기의 고른 값을 그대로 둔다(중계기가 아직 못 주면 raw 로 받을 뿐).
        rememberFps?.let { getSharedPreferences("main", MODE_PRIVATE).edit().putInt(OwnSettings.KEY_FPS, it).apply() }
        runOnUiThread { showPicture() }
    }

    override fun onTransportFallback(label: String) =
        runOnUiThread { Toast.makeText(this, getString(R.string.transport_fallback, label), Toast.LENGTH_SHORT).show() }

    override fun onGiveUp(message: String) {
        finishingForError = true
        runOnUiThread {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_ERROR, message))
            finish()
        }
    }

    // ── Surface ──

    override fun surfaceCreated(holder: SurfaceHolder) {
        ctrl.surfaceReady.value = true
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        ctrl.lastSurfaceChangeNs = System.nanoTime()
        AppLog.i("Life", "surface size=${width}x$height format=$format")
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        AppLog.i("Life", "config ${screenState()}")
        if (keyboard.isOpen) fitVideoToKeyboard() // 돌면 가로·세로 배치가 바뀐다
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        AppLog.i("Life", "multi_window=$isInMultiWindowMode")
    }

    /** 방향·창 크기(dp)·다중 창·폰 화면 주사율. */
    private fun screenState(): String {
        val c = resources.configuration
        val orient = if (c.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) "land" else "port"
        val hz = runCatching { display?.refreshRate }.getOrNull()
        return "orientation=$orient window_dp=${c.screenWidthDp}x${c.screenHeightDp} multi_window=$isInMultiWindowMode refresh_hz=${hz?.let { "%.1f".format(it) } ?: "-"}"
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        // Surface 가 사라지기 전에 디코더를 먼저 멈추고 놓는다(동기). 안 그러면 퀄컴 디코더(c2.qti) 기기에서 codec_error_out error_neg_19,
        // "rendering to non-initialized(obsolete) surface", BufferQueueProducer E 줄들이 난다.
        val ms = ctrl.onSurfaceDestroyed()
        AppLog.i("Life", "surface_destroyed decoder_shutdown_ms=$ms")
    }

    @Volatile private var finishingForError = false
    private var hintChecked = false

    /** 연결 뒤 처음 몇 번만 메뉴 여는 법을 잠깐 알린다. */
    private fun maybeShowHint() {
        val prefs = getSharedPreferences("main", MODE_PRIVATE)
        val shown = prefs.getInt(KEY_HINT_COUNT, 0)
        if (shown >= HINT_TIMES) return
        prefs.edit().putInt(KEY_HINT_COUNT, shown + 1).apply()
        val tripleOn = TripleMenuPref.on(prefs)
        runOnUiThread { overlay.showHint(getString(if (tripleOn) R.string.hint_menu else R.string.hint_menu_back)) }
    }

    companion object {
        // 세 손가락 더블탭 문턱(손으로 써 보며 맞춘 값: 짧으면 놓치고, 길면 다른 손짓과 섞인다)
        const val TRIPLE_TAP_MAX_MS = 500L          // 한 번의 탭: 첫 손가락이 닿고 마지막 손가락을 뗄 때까지. 세 손가락은 따로 쓰는 데가 없어 넉넉히
        const val TRIPLE_DOUBLE_TAP_GAP_MS = 700L   // 첫 탭을 뗀 때부터 둘째 탭을 뗄 때까지(둘째 탭 길이 포함)
        const val TRIPLE_TAP_SLOP_DP = 24           // 이보다 움직이면 탭이 아니다
        private const val KEY_HINT_COUNT = "hint_count"
        private const val HINT_TIMES = 3
        const val EXTRA_HOST = "host"
        /** 중계기 주소·포트. 비었거나 포트가 틀리면 [EXTRA_HOST](없으면 기본 주소)의 27200. */
        const val EXTRA_RELAY_HOST = "relay_host"
        const val EXTRA_RELAY_PORT = "relay_port"
        /** 첫 화면에서 [연결] 을 누른 elapsedRealtime·닿는지 확인에 든 ms(Connect done total_ms). */
        const val EXTRA_CONNECT_T0 = "connect_t0"
        const val EXTRA_REACH_MS = "reach_ms"
        const val EXTRA_DEBUG_AUDIO = "debug_audio"
        const val EXTRA_DEBUG_MENU = "debug_menu"
        /** 시험용(디버그 빌드): 키보드 입력 흉내(KeyboardDock.debugFeed 꼴, Base64 UTF-8)·한 동작 사이 ms. */
        const val EXTRA_DEBUG_KEYBOARD = "debug_keyboard"
        const val EXTRA_DEBUG_KEYBOARD_GAP = "debug_keyboard_gap"
        /** 시험용 지연 옵션(LatencyOpts.parseDebug 꼴). 다시 연결한다. */
        const val EXTRA_DEBUG_LATENCY = "debug_latency"
        private const val TAG = "RV.Viewer"
        /** `adb logcat -s RV.RedroidStats` 로 5초마다 진단을 뽑는다. */
        const val STATS_TAG = SessionController.STATS_TAG
        const val MARK_REPEAT_MS = 10_000L
        /** 첫 화면 없이 닫힌 보기의 로그 올리기를 이만큼 미룬다: 연결 고리가 Session end·summary 를 마저 쓰게. */
        private const val CONNECT_FAIL_SYNC_DELAY_MS = 2_000L
        /** 키보드 첫 안내를 보였나(한 번만). */
        private const val KEY_KEYBOARD_HINT = "keyboard_hint_shown"
        private const val KEY_KEYBOARD_AUTO_HINT = "keyboard_auto_hint_shown"
        /** 소리 켜기(기본 켬). 설정 화면과 보기 화면 시트가 같이 쓴다. */
        const val KEY_AUDIO = "audio_on"
        /** 소리 압축: raw·flac·opus(기본 opus). 설정 화면이 바꾸고 다음 연결부터 쓴다. */
        const val KEY_AUDIO_CODEC = "audio_codec"

        /** 이 기기가 받을 소리 코덱(raw·flac·opus). 없거나 모르는 값은 기본 Opus([io.github.tunameatball.scrcpyrelay.audio.AudioCodecDefault]). */
        fun audioCodecPref(p: android.content.SharedPreferences): String =
            io.github.tunameatball.scrcpyrelay.audio.AudioCodecDefault.normalize(p.getString(KEY_AUDIO_CODEC, null))
    }
}
