package io.github.tunameatball.scrcpyrelay.ime

import android.graphics.Color
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import java.util.concurrent.Executors

/**
 * Redroid 전용 입력기. 글은 폰·PC 키보드에서 오고(중계기 → [ImeLink]),
 * 이 입력기는 그것을 지금 입력칸에 넣기만 한다.
 *
 * 화면: 아래에 얇은 띠 하나(24dp, R.string.ime_strip). 창이 없는(높이 0) 입력기는 시스템이 "보이지 않음" 으로 보아
 * Unity 앱의 입력 다이얼로그가 1.6초 뒤 닫혔다(logcat: SHOW_STATE_ALWAYS_VISIBLE → onCancelled PHASE_SERVER_WAIT_IME).
 * 띠는 보이는 키보드로 인정받을 만큼만 있고, 띠 밖 터치는 앱으로 간다(touchable = 띠).
 *
 * 로그(RV.Ime): op 종류·글자 수·kind 만. 글은 남기지 않는다(password 면 글자 수도 남기지 않는다).
 */
class RemoteIme : InputMethodService() {
    private val main = Handler(Looper.getMainLooper())
    private val sendQ = Executors.newSingleThreadExecutor { r -> Thread(r, "rv-ime-send").apply { isDaemon = true } }
    private lateinit var link: ImeLink
    @Volatile private var editor: EditorInfo? = null
    private var sid = 0
    private var shown = false
    /** 사건 누계(STATE 줄 끝 칸). onCreate 에서 만든다. */
    private lateinit var counters: ImeCounters
    /** `why=edit_drop` STATE 를 보내려고 걸어 둔 일이 있나(5초에 한 번). */
    private var dropStatePosted = false
    private val dropState = Runnable {
        dropStatePosted = false
        counters.dropStateSent(android.os.SystemClock.elapsedRealtime())
        sendState(ImeCounters.WHY_EDIT_DROP)
    }

    override fun onCreate() {
        super.onCreate()
        val info = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        val version = info?.versionName ?: "?"
        counters = ImeCounters(info?.longVersionCode ?: 0, System.currentTimeMillis())
        link = ImeLink(version, info?.longVersionCode ?: 0, onEdit = { p -> main.post { apply(p) } }, onConnected = { main.post { sendState("connect") } })
        link.start()
        // 띠가 뜨고 질 때 미끄러지는 애니메이션을 끈다(앱 그리기·합성 비용을 늘리지 않게).
        window.window?.setWindowAnimations(0)
        Log.i(TAG, "create version=$version")
    }

    override fun onDestroy() {
        main.removeCallbacks(dropState)
        link.stop()
        sendQ.shutdown()
        Log.i(TAG, "destroy")
        super.onDestroy()
    }

    // ── 화면: 얇은 띠 ──

    override fun onEvaluateFullscreenMode(): Boolean = false
    /** 하드웨어 키보드가 있다고 보는 기기(에뮬레이터)에서도 띠를 보인다: 보이는 키보드여야 Unity 입력창이 남는다. */
    override fun onEvaluateInputViewShown(): Boolean { super.onEvaluateInputViewShown(); return true }
    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean = true

    override fun onCreateInputView(): View = TextView(this).apply {
        setText(R.string.ime_strip)
        setTextColor(0xCCFFFFFF.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        gravity = Gravity.CENTER
        // 불투명 단색·그림자 없음(반투명은 아래 앱 화면과 섞어 그려야 한다). 글은 한 번 그리고 다시 그리지 않는다.
        setBackgroundColor(Color.rgb(0x20, 0x22, 0x28))
        val h = (STRIP_DP * resources.displayMetrics.density).toInt()
        minimumHeight = h
        height = h
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * 띠 윗변(화면 px)과 화면 높이: Unity 입력창은 ADJUST_PAN 으로 이 선 바로 위에 붙는다. 클라이언트가 가로 화면에서 영상을
     * 이 선이 자기 칸 바로 위에 오게 밀어 올린다. 바뀔 때만 STATE 를 보낸다.
     */
    private var imeTop = -1
    private var dispH = -1

    override fun onComputeInsets(outInsets: InputMethodService.Insets) {
        super.onComputeInsets(outInsets)
        val v = window.window?.decorView ?: return
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val top = loc[1] + outInsets.visibleTopInsets
        val h = (getSystemService(WINDOW_SERVICE) as android.view.WindowManager).currentWindowMetrics.bounds.height()
        if (shown && (top != imeTop || h != dispH) && top in 1 until h) {
            imeTop = top; dispH = h
            sendState("insets")
        }
    }

    // ── 포커스(② 에서 클라이언트로 알린다) ──

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        editor = attribute
        if (attribute != null && attribute.inputType != EditorInfo.TYPE_NULL && !restarting) sid++
        sendState("start_input")
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        shown = true
        sendState("show")
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        shown = false
        sendState("hide")
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        editor = null
        sendState("finish_input")
        super.onFinishInput()
    }

    /** STATE 한 줄: 글·힌트·패키지 글은 넣지 않는다(종류·동작·번호만). */
    private fun sendState(why: String) {
        val e = editor
        val focus = e != null && e.inputType != EditorInfo.TYPE_NULL
        // comp=1: 조합(③ COMPOSE·FINISH)을 받는다. password 칸은 조합을 보이지 않는다.
        val comp = if (focus && Wire.kind(e?.inputType ?: 0) != "password") 1 else 0
        val line = "why=$why sid=$sid focus=${if (focus) 1 else 0} show=${if (shown) 1 else 0} kind=${Wire.kind(e?.inputType ?: 0)} comp=$comp " +
            "action=${(e?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION} input_type=0x${Integer.toHexString(e?.inputType ?: 0)}" +
            (if (shown && imeTop > 0) " ime_top=$imeTop disp_h=$dispH" else "") + counters.stateFields(why)
        Log.i(TAG, "state $line")
        sendQ.execute { link.send(Wire.T_STATE, line.toByteArray()) }
    }

    // ── 편집 ──

    /** 버림·실패가 났다: 5초에 한 번까지 `why=edit_drop` STATE 로 누계를 중계기에 알린다. */
    private fun noteDrop() {
        if (dropStatePosted) return
        dropStatePosted = true
        main.postDelayed(dropState, counters.dropStateDelayMs(android.os.SystemClock.elapsedRealtime()))
    }

    private fun apply(p: ByteArray) {
        counters.edit()
        val edit = try { Wire.decodeEdit(p) } catch (e: IllegalArgumentException) {
            counters.bad(); noteDrop()
            Log.w(TAG, "edit_bad len=${p.size} bad_n=${counters.bad}")
            return
        }
        val ic = currentInputConnection
        val password = Wire.kind(editor?.inputType ?: 0) == "password"
        val hidden = password && (edit is Wire.Edit.Commit || edit is Wire.Edit.Compose)
        Log.i(TAG, "edit ${if (hidden) "text_hidden" else edit.describe()} sid=${edit.sid} ic=${ic != null}")
        if (edit is Wire.Edit.Hide) {
            // 클라이언트가 키보드를 닫았다: 보이고 있으면 숨긴다(입력칸이 없어도). 앱 입력창은 실제 폰처럼 알아서 닫힌다.
            if (shown) requestHideSelf(0)
            return
        }
        if (ic == null) {
            // 입력칸이 없다: 키는 키 이벤트로라도(입력칸 없는 앱의 키), 글은 버린다.
            if (edit is Wire.Edit.Key) sendDownUpKeyEvents(edit.keyCode)
            else if (edit !is Wire.Edit.Unknown) {
                counters.dropNoIc(); noteDrop()
                Log.w(TAG, "edit_drop why=no_ic op=${edit.javaClass.simpleName.lowercase()} drop_no_ic_n=${counters.dropNoIc}")
            }
            return
        }
        when (edit) {
            is Wire.Edit.Commit -> if (!ic.commitText(edit.text, 1)) {
                // 입력칸 연결이 이미 죽었다(칸이 바뀌는 사이): 글이 들어가지 않았다.
                counters.commitFail(); noteDrop()
                Log.w(TAG, "edit_drop why=commit_fail commit_fail_n=${counters.commitFail}")
            }
            // 지우기는 키로: 선택 영역이 있으면 그것을 지우는 등 입력칸이 알아서 한다(deleteSurroundingText 는 선택을 모른다).
            is Wire.Edit.Delete -> { repeat(edit.before) { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL) }; repeat(edit.after) { sendDownUpKeyEvents(KeyEvent.KEYCODE_FORWARD_DEL) } }
            is Wire.Edit.Key -> {
                val now = android.os.SystemClock.uptimeMillis()
                ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, edit.keyCode, 0, edit.meta))
                ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, edit.keyCode, 0, edit.meta))
            }
            is Wire.Edit.Action -> {
                val e = editor
                val action = if (e == null) null else Wire.editorAction(e.inputType, e.imeOptions)
                if (action != null) ic.performEditorAction(action) else sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            }
            is Wire.Edit.SelectAll -> ic.performContextMenuAction(android.R.id.selectAll)
            // ③ 조합: 다른 칸(낡은 sid)에서 온 조합은 버리고 조합을 끝낸다(찌꺼기가 다른 칸에 남지 않게). password 칸은 조합을 보이지 않는다.
            is Wire.Edit.Compose -> when {
                edit.sid != sid -> { counters.stale(); noteDrop(); ic.finishComposingText(); Log.i(TAG, "compose_stale sid=${edit.sid} now=$sid stale_n=${counters.stale}") }
                password -> {}
                else -> ic.setComposingText(edit.text, 1)
            }
            is Wire.Edit.Finish -> ic.finishComposingText()
            is Wire.Edit.Hide -> {} // 위에서
            is Wire.Edit.Unknown -> {}
        }
    }

    companion object {
        private const val TAG = "RV.Ime"
        const val STRIP_DP = 24
    }
}
