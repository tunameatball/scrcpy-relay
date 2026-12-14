package io.github.tunameatball.scrcpyrelay.input

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import io.github.tunameatball.scrcpyrelay.R
import io.github.tunameatball.scrcpyrelay.log.AppLog

/**
 * 보기 화면 아래 키보드 입력칸(1.0.0). 빠른 막대 [키보드] 로 열면 폰 키보드(삼성 키보드 등)가 뜨고, 친 글을 바로 Redroid 로 보낸다.
 *
 * 입력칸은 잠깐 머무는 자리다: 키보드가 확정한 글(commitText)은 보내고 칸에서 지운다. 조합 중인 글(한글 음절 등)은 칸에 보이고
 * 확정되면 보낸다. 칸이 비었을 때 지우기·Enter·방향키·Tab 등은 키코드로 보낸다(지우기는 Redroid 입력칸의 글을 지운다).
 * 글의 길은 [TextPlan], 차례는 [SendQueue](웹과 같은 규약). 친 글은 로그에 남기지 않는다(글자 수·횟수만).
 */
@android.annotation.SuppressLint("ViewConstructor") // 코드로만 만든다(배치 파일에 쓰지 않음)
class KeyboardDock(context: Context, send: (SendQueue.Out) -> Unit, private val onClosed: (why: String) -> Unit,
    /** ③ 조합 중 글을 앱 입력칸에 보낼지(설정 켬 + 입력기 길 up + 입력기가 조합을 받음). */
    private val remoteCompose: () -> Boolean = { false },
    /** 조작 줄에 넣은 보내기가 끝난 뒤 돌린다(닫기 줄의 via_ime_n 이 마저 보낸 것까지 세게). 기본은 바로. */
    private val afterSent: (Runnable) -> Unit = { it.run() }) : LinearLayout(context) {

    private val main = Handler(Looper.getMainLooper())
    private val clock = object : SendQueue.Clock {
        override fun now() = SystemClock.uptimeMillis()
        override fun later(ms: Long, fn: () -> Unit): Any = Runnable(fn).also { main.postDelayed(it, ms) }
        override fun cancel(handle: Any) = main.removeCallbacks(handle as Runnable)
    }
    private var sentChars = 0
    private var keys = 0
    private var injects0 = 0
    private var pastes0 = 0
    private var commits0 = 0
    /** 열 때의 입력기 길 셈(닫을 때 차를 남긴다). */
    private var imeStats0 = ImeEditStats.snap()
    val queue = SendQueue(send, clock, onText = { _, n -> sentChars += n }, remote = { io.github.tunameatball.scrcpyrelay.relay.ImeRemote.linkUp })

    val input: DockEditText
    var isOpen = false
        private set
    /** 연 뒤 키보드가 한 번 떴나(그 뒤 내려가면 칸도 닫는다). */
    private var imeSeen = false
    /** 지금 폰 키보드가 보이나(창 inset). */
    private var imeVisible = false
    private var openAt = 0L
    /** 열기 다시 시도: 키보드가 실제로 보일 때까지 짧게 몇 번. 끝내 안 뜨면 open_fail 과 칸 안내 "눌러서 키보드 열기". */
    private var showTry = 0
    private val showCheck = object : Runnable {
        override fun run() {
            if (!isOpen || imeVisible) return
            if (showTry < SHOW_RETRY_MS.size) {
                AppLog.i("Keyboard", "open_retry n=${showTry + 1} focus=${input.hasFocus()} win=${input.hasWindowFocus()}")
                forceShow()
                main.postDelayed(this, SHOW_RETRY_MS[showTry++])
            } else {
                AppLog.w("Keyboard", "open_fail ms=${SystemClock.uptimeMillis() - openAt} win=${input.hasWindowFocus()}")
                input.setHint(R.string.keyboard_tap_to_open)
            }
        }
    }
    private var flushPosted = false
    private var editing = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
        setPadding(dp(16), dp(4), dp(4), dp(4))
        background = GradientDrawable().apply { setColor(0xFF111316.toInt()); cornerRadius = dp(28).toFloat() }
        elevation = dp(8).toFloat()
        isClickable = true // 칸 안 빈 곳 누름이 Redroid 로 새지 않게

        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_keyboard)
            imageTintList = ColorStateList.valueOf(0x99F1F3F6.toInt())
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })

        input = DockEditText(context).apply {
            setTextColor(context.getColor(R.color.tile_text))
            setHintTextColor(0x99F1F3F6.toInt())
            setHint(R.string.keyboard_hint)
            textSize = 16f
            background = null
            setPadding(0, dp(12), 0, dp(12))
            isSingleLine = true
            // 제안 끔: 라틴 글자를 단어로 묶어 두지 않고 바로 확정하게(한글 조합은 그대로). 가로에서 전체 화면 키보드로 바뀌지 않게.
            inputType = AutoKeyboard.inputType("text") // TEXT | NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            onEmptyDelete = { n -> repeat(n.coerceIn(1, 64)) { sendKey(KeyEvent.KEYCODE_DEL, 0) } }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { if (!editing) postTake() }
            })
            setOnKeyListener { _, code, e -> onKey(code, e) }
            setOnEditorActionListener { _, action, e ->
                if (e != null && e.action != KeyEvent.ACTION_DOWN) return@setOnEditorActionListener true
                if (action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_DONE || action == EditorInfo.IME_ACTION_GO ||
                    action == EditorInfo.IME_NULL) {
                    // Enter 는 조합 중인 글까지 확정한 뒤 보낸다(③: 앱 입력칸에 보인 조합 글이 남아 두 번 들어가지 않게).
                    finishAndTake(); sendKey(KeyEvent.KEYCODE_ENTER, 0); true
                } else false
            }
        }
        addView(input, LayoutParams(0, WRAP_CONTENT, 1f))

        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_keyboard_hide)
            imageTintList = ColorStateList.valueOf(context.getColor(R.color.tile_text))
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = context.getString(R.string.keyboard_close)
            isClickable = true; isFocusable = true
            background = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null,
                GradientDrawable().apply { setColor(0xFFFFFFFF.toInt()); cornerRadius = dp(24).toFloat() })
            setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); close("button") }
        }, LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
    }

    /**
     * 칸을 열고 폰 키보드를 띄운다. [kind] 는 앱 입력칸 종류(원격 입력기가 알려 줌): 폰 키보드 모양(숫자·비밀번호)을 맞춘다.
     * [why] = user([키보드] 단추)|auto(앱 입력칸이 키보드를 원함).
     */
    fun open(kind: String = "text", why: String = "user") {
        val type = AutoKeyboard.inputType(kind)
        if (input.inputType != type) { input.inputType = type; imm().restartInput(input) }
        if (isOpen) { showIme(); return }
        isOpen = true; imeSeen = false; openAt = SystemClock.uptimeMillis(); sentChars = 0; keys = 0; injects0 = queue.injects; pastes0 = queue.pastes; commits0 = queue.commits
        imeStats0 = ImeEditStats.snap()
        visibility = VISIBLE
        AppLog.i("Keyboard", "open why=$why kind=$kind")
        input.requestFocus()
        showIme()
    }

    private fun showIme() {
        main.post { forceShow() }
        showTry = 0
        main.removeCallbacks(showCheck)
        main.postDelayed(showCheck, FIRST_CHECK_MS)
    }

    /** 칸에 초점을 주고 폰 키보드를 띄운다: 창 inset 길(Android 11~, 창이 막 초점을 얻는 때에도 기다렸다 띄운다)과 예전 길 둘 다. */
    private fun forceShow() {
        input.requestFocus()
        input.windowInsetsController?.show(android.view.WindowInsets.Type.ime())
        imm().showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }

    /** 창이 초점을 되찾았다(돌리기·알림 막 등 뒤): 칸이 열려 있는데 키보드가 없으면 다시 띄운다. */
    fun onWindowFocus(has: Boolean) {
        if (has && isOpen && !imeVisible) { AppLog.i("Keyboard", "reshow why=window_focus"); showIme() }
    }

    /** 닫기: 조합 중이던 글도 확정해 보내고, 기다리던 글을 마저 보낸다. */
    fun close(why: String) {
        if (!isOpen) return
        isOpen = false
        main.removeCallbacks(showCheck)
        input.setHint(R.string.keyboard_hint)
        input.text?.let { BaseInputConnection.removeComposingSpans(it) }
        takeCommitted()
        queue.flush()
        imm().hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
        visibility = GONE
        // via_ime_n 등은 조작 스레드가 실제로 보낼 때 센다: 마저 보낸 것까지 들어가게 그 뒤에 남긴다.
        val line = "close why=$why chars=$sentChars text_n=${queue.injects - injects0} paste_n=${queue.pastes - pastes0} " +
            "ime_n=${queue.commits - commits0} keys=$keys"
        val stats0 = imeStats0
        afterSent(Runnable { AppLog.i("Keyboard", "$line ${ImeEditStats.fieldsSince(stats0)}") })
        onClosed(why)
    }

    /** 창의 키보드 상태(ViewerActivity 의 inset 듣기). 연 뒤 키보드가 떴다가 내려가면(키보드의 내리기·뒤로) 칸도 닫는다. */
    fun onImeVisible(visible: Boolean) {
        if (!isOpen) return
        if (visible == imeVisible) return
        imeVisible = visible
        if (visible) {
            if (!imeSeen) AppLog.i("Keyboard", "ime_shown ms=${SystemClock.uptimeMillis() - openAt}")
            imeSeen = true
            main.removeCallbacks(showCheck)
            input.setHint(R.string.keyboard_hint)
        } else if (imeSeen) {
            // 창이 초점을 잃어 내려간 것(돌리기·알림 막·다른 창)은 사용자가 내린 것이 아니다: 칸은 두고 초점이 돌아오면 다시 띄운다.
            if (!input.hasWindowFocus()) { AppLog.i("Keyboard", "ime_hidden_keep why=no_window_focus"); return }
            close("ime_hidden")
        }
    }

    private fun postTake() {
        if (flushPosted) return
        flushPosted = true
        // 키보드의 한 동작(commitText 뒤 setComposingText 등)이 끝난 뒤에 본다.
        main.post { flushPosted = false; takeCommitted() }
    }

    /** 칸에서 확정된 글(조합 중인 곳 앞까지)을 떼어 보낸다. */
    fun takeCommitted() {
        val s = input.text ?: return
        val cs = BaseInputConnection.getComposingSpanStart(s)
        val ce = BaseInputConnection.getComposingSpanEnd(s)
        val end = if (cs >= 0 && ce >= 0) minOf(cs, ce) else s.length
        if (end > 0) {
            val committed = s.subSequence(0, end).toString()
            editing = true
            try { s.delete(0, end) } finally { editing = false }
            queue.text(committed)
            // 앱 입력칸에서는 확정 글(COMMIT)이 그 칸의 조합을 대신한다: 보낸 조합은 끝났다.
            composeSent = null
        }
        syncCompose()
    }

    /** 조합을 끝내고(칸의 조합 표시를 지우고) 칸의 글을 모두 보낸다. */
    private fun finishAndTake() {
        input.text?.let { BaseInputConnection.removeComposingSpans(it) }
        takeCommitted()
    }

    /** 앱 입력칸에 마지막으로 보낸 조합 글(③). null = 보낸 적 없음. */
    private var composeSent: String? = null

    /** ③ 칸에 남은 조합 글이 바뀌었으면 앱 입력칸에도 보낸다(확정 글 뒤 차례로). 꺼져 있으면 아무것도 하지 않는다. */
    private fun syncCompose() {
        if (!remoteCompose()) { composeSent = null; return }
        val now = input.text?.toString().orEmpty()
        if (now == (composeSent ?: "")) return
        composeSent = now
        queue.compose(now)
    }

    private fun onKey(code: Int, e: KeyEvent): Boolean {
        val send = FORWARD[code] ?: return false
        // 칸에 조합 중인 글이 있으면 그 안의 편집(지우기 등)은 키보드·칸에 맡긴다. Enter 는 확정 뒤 보낸다.
        if (code != KeyEvent.KEYCODE_ENTER && code != KeyEvent.KEYCODE_NUMPAD_ENTER && !input.text.isNullOrEmpty()) return false
        if (e.action == KeyEvent.ACTION_DOWN) {
            if (send == KeyEvent.KEYCODE_ENTER) finishAndTake() else takeCommitted()
            sendKey(send, if (e.isShiftPressed) META_SHIFT else 0)
        }
        return true
    }

    private fun sendKey(code: Int, meta: Int) {
        keys++
        queue.keyPress(code, meta)
    }

    /**
     * 시험용(디버그 빌드, adb root 로만): 키보드가 하는 일을 입력 연결로 흉내 낸다. 한 줄에 하나, 탭으로 나눔:
     * `c\t글`(확정) `p\t글`(조합) `f`(조합 끝) `d`(앞 글자 지우기) `e`(Enter 동작) `k\t키코드` `x`(닫기). [gapMs] 마다 하나.
     * 글 안의 줄바꿈은 역슬래시+n, 역슬래시는 역슬래시 두 개로 쓴다.
     */
    fun debugFeed(script: String, gapMs: Long = 40) {
        if (!isOpen) open()
        val ops = script.split('\n').filter { it.isNotEmpty() }
        val ic = input.onCreateInputConnection(EditorInfo()) ?: return
        AppLog.i("Keyboard", "debug_feed ops=${ops.size}")
        ops.forEachIndexed { i, op ->
            main.postDelayed({
                val arg = unescape(op.substringAfter('\t', ""))
                when (op[0]) {
                    'c' -> ic.commitText(arg, 1)
                    'p' -> ic.setComposingText(arg, 1)
                    'f' -> ic.finishComposingText()
                    'd' -> ic.deleteSurroundingText(1, 0)
                    'e' -> ic.performEditorAction(EditorInfo.IME_ACTION_SEND)
                    'k' -> arg.toIntOrNull()?.let { k ->
                        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, k)); ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, k)) }
                    'x' -> close("debug")
                }
            }, 200 + i * gapMs)
        }
    }

    private fun unescape(t: String): String {
        val b = StringBuilder()
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (c == '\\' && i + 1 < t.length) { b.append(if (t[i + 1] == 'n') '\n' else t[i + 1]); i += 2 } else { b.append(c); i++ }
        }
        return b.toString()
    }

    private fun imm() = context.getSystemService(InputMethodManager::class.java)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** 칸이 비었을 때 키보드의 지우기(deleteSurroundingText)를 Redroid 지우기로 넘긴다. */
    class DockEditText(context: Context) : EditText(context) {
        var onEmptyDelete: ((Int) -> Unit)? = null

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val base = super.onCreateInputConnection(outAttrs) ?: return null
            return object : InputConnectionWrapper(base, true) {
                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                    if (text.isNullOrEmpty() && beforeLength > 0) { onEmptyDelete?.invoke(beforeLength); return true }
                    return super.deleteSurroundingText(beforeLength, afterLength)
                }

                override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                    if (text.isNullOrEmpty() && beforeLength > 0) { onEmptyDelete?.invoke(beforeLength); return true }
                    return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
                }
            }
        }
    }

    companion object {
        const val META_SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        /** 열고 나서 키보드가 보이는지 처음 볼 때(보통 0.5~0.7초에 뜬다), 그 뒤 다시 시도 간격(합쳐 약 1.8초). */
        const val FIRST_CHECK_MS = 800L
        val SHOW_RETRY_MS = longArrayOf(400, 600)

        /** 칸이 비었을 때 키코드로 보낼 키(폰 키보드·블루투스 키보드). */
        val FORWARD = mapOf(
            KeyEvent.KEYCODE_DEL to KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_FORWARD_DEL to KeyEvent.KEYCODE_FORWARD_DEL,
            KeyEvent.KEYCODE_ENTER to KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER to KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_DPAD_UP to KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN to KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT to KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT to KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_TAB to KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_MOVE_HOME to KeyEvent.KEYCODE_MOVE_HOME,
            KeyEvent.KEYCODE_MOVE_END to KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_PAGE_UP to KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN to KeyEvent.KEYCODE_PAGE_DOWN,
        )
    }
}
