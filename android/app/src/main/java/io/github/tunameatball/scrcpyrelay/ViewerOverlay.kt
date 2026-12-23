package io.github.tunameatball.scrcpyrelay

import io.github.tunameatball.scrcpyrelay.notice.Notice
import io.github.tunameatball.scrcpyrelay.notice.NoticeGate
import io.github.tunameatball.scrcpyrelay.connect.TransportChoiceView
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * 영상 위에 뜨는 것들: 연결 상태 알약, 아래 빠른 막대·오른쪽 설정 시트, 정보 칩. 원격 화면 위에 잠깐 뜨는 도구라 조용하게 —
 * 어두운 반투명, 강조색은 쓰지 않고, 연결 끊기만 붉게 구분한다.
 */
class ViewerOverlay(private val context: Context, private val actions: Actions) : FrameLayout(context) {
    init { clipChildren = false; clipToPadding = false }

    interface Actions {
        fun back()
        fun home()
        fun recents()
        /** 키보드 입력칸 열기. */
        fun keyboard()
        fun toggleInfo()
        fun disconnect()
        /** 영상 fps 설정(60 = 부드럽게, 30 = 안정적으로). */
        fun setFps(fps: Int)
        /** 비트레이트 설정(kbps, 0 = 자동). */
        fun setRate(kbps: Int)
        fun setCodec(pref: Int)
        /** 연결 방식(TCP/UDP). 값은 TransportChoiceView 가 prefs 에 이미 썼다. */
        fun setTransport(choice: String)
        /** "로그 보내기"(진단 로그 보내기가 켜져 있을 때만): 표시를 남기고 로그를 바로 올린다. */
        fun markNow()
        /** 소리 켜기·끄기. 바꾸면 다시 연결한다. */
        fun setAudio(on: Boolean)
    }

    private val statusPill: LinearLayout
    private val statusText: TextView
    private val statusDetail: TextView
    private val statusSpinner: ProgressBar
    private val scrim: FrameLayout
    private val bar: ViewerQuickBar
    private val barView: View
    private val sheet: ViewerSettingsSheet
    private val sheetView: View
    /** 시트에 보일 지금 값(바깥에서 바뀌면 [setPicture] 등이 맞춘다). */
    private var ownNow = OwnSettings.State()
    private var memNow = OwnSettings.Vals(60, 0)
    private var audioNow = true
    private val infoChip: TextView
    private val hint: TextView
    private val notice = StatusNotice(context)
    private val uploadWait: LinearLayout
    private val uploadWaitText: TextView
    private var onUploadSkip: (() -> Unit)? = null
    val uploadWaitVisible get() = uploadWait.visibility == VISIBLE

    val menuVisible get() = scrim.visibility == View.VISIBLE
    val infoVisible get() = infoChip.visibility == View.VISIBLE

    init {
        // 상태 알약: 가운데 작게. 영상을 크게 덮지 않는다.
        statusSpinner = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
            indeterminateTintList = ColorStateList.valueOf(color(R.color.tile_text))
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        statusText = TextView(context).apply {
            setTextColor(color(R.color.tile_text))
            textSize = 14f
            phraseBreak()
        }
        statusDetail = TextView(context).apply {
            setTextColor(0xB3F1F3F6.toInt())
            textSize = 12f
            visibility = GONE
            phraseBreak()
        }
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusText)
            addView(statusDetail)
        }
        statusPill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(18), dp(10))
            background = rounded(color(R.color.panel), dp(22).toFloat())
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            addView(statusSpinner, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) })
            addView(texts)
            visibility = GONE
        }
        addView(statusPill, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        // 정보 칩: 왼쪽 위 모서리, 작게. 어두운 반투명 알약이라 밝은 화면에서도 읽힌다.
        infoChip = TextView(context).apply {
            setTextColor(color(R.color.tile_text))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = rounded(color(R.color.chip), dp(14).toFloat())
            maxLines = 4
            setLineSpacing(0f, 1.1f)
            visibility = GONE
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(infoChip, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            topMargin = dp(10)
            marginStart = dp(12)
        })

        // 상태 알림: 위쪽 가운데. 카메라 구멍을 피하고, 좁은 화면에서는 정보 칩 아래로 내린다.
        addView(notice, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { marginStart = dp(16); marginEnd = dp(16) })

        // 안내: 아래 가운데, 3초 뒤 사라진다.
        hint = TextView(context).apply {
            setTextColor(color(R.color.tile_text))
            textSize = 14f
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = rounded(color(R.color.panel), dp(20).toFloat())
            visibility = GONE
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            phraseBreak()
        }
        addView(hint, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(40)
        })

        // 끊기 전에 로그 전송을 기다리는 판: "로그 전송 중… N/M KB" + [그냥 끊기]
        uploadWaitText = TextView(context).apply {
            setTextColor(color(R.color.tile_text))
            textSize = 15f
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val skip = TextView(context).apply {
            setText(R.string.upload_skip)
            setTextColor(color(R.color.danger))
            textSize = 15f
            gravity = Gravity.CENTER
            minimumHeight = dp(52)
            minimumWidth = dp(160)
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), rounded(color(R.color.danger_tile), dp(20).toFloat()), null)
            isClickable = true
            isFocusable = true
            setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onUploadSkip?.invoke() }
        }
        uploadWait = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            background = rounded(color(R.color.panel), dp(24).toFloat())
            isClickable = true
            visibility = GONE
            elevation = dp(8).toFloat()
            addView(uploadWaitText)
            addView(skip, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(14) })
        }
        addView(uploadWait, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))

        // 메뉴: 1단계 빠른 막대(화면 조작) → [설정] 이면 2단계 오른쪽 시트(보기 설정).
        bar = ViewerQuickBar(context, tonal = true, listener = object : ViewerQuickBar.Listener {
            override fun back() { if (!guarded("back")) actions.back() }
            override fun home() { if (!guarded("home")) actions.home() }
            override fun recents() { if (!guarded("recents")) actions.recents() }
            override fun keyboard() { if (!guarded("keyboard")) { hideMenu(); actions.keyboard() } }
            override fun openSettings() { if (!guarded("settings")) showSheet() }
            override fun disconnect() { hideMenu(); actions.disconnect() }
            override fun touched() = restartAutoHide()
        })
        barView = bar.build()
        sheet = ViewerSettingsSheet(context, grouped = true, listener = object : ViewerSettingsSheet.Listener {
            override fun back() = showBar()
            override fun setFps(fps: Int) { hideMenu(); actions.setFps(fps) }
            override fun setRate(kbps: Int) { hideMenu(); actions.setRate(kbps) }
            override fun setCodec(pref: Int) { hideMenu(); actions.setCodec(pref) }
            override fun setTransport(choice: String) {
                io.github.tunameatball.scrcpyrelay.connect.TransportPref.set(context, choice); hideMenu(); actions.setTransport(choice)
            }
            override fun setAudio(on: Boolean) { hideMenu(); actions.setAudio(on) }
            override fun setInfoVisible(on: Boolean) { if (on != infoVisible) actions.toggleInfo() }
            override fun sendLog() { hideMenu(); actions.markNow() }
        })
        sheetView = sheet.build()

        scrim = FrameLayout(context).apply {
            visibility = GONE
            setOnClickListener { hideMenu() } // 판 밖을 누르면 닫는다(Redroid 로 가지 않는다)
            contentDescription = context.getString(R.string.menu_close_desc)
            // 떠 있는 알약: 화면 아래 끝에서 띄우고(시스템 inset + 16dp) 모서리가 잘리지 않게 자르기를 끈다.
            clipToPadding = false
            clipChildren = false
            addView(barView, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(16) })
            addView(sheetView, LayoutParams(dp(400), MATCH_PARENT, Gravity.END))
            // 노치·내비게이션 바 안쪽에 둔다(가로 보기에서 옆 막대).
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                v.setPadding(b.left + dp(12), b.top + dp(12), b.right + dp(12), b.bottom + dp(12)); insets
            }
        }
        addView(scrim, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    // ── 상태 ──────────────────────────────────────────────

    /** [text] 가 null 이면 숨긴다. [detail] 은 둘째 줄(실패 이유 등). */
    fun showStatus(text: String?, detail: String? = null, busy: Boolean = true) {
        if (text == null) {
            statusPill.visibility = GONE
            return
        }
        statusText.text = text
        statusDetail.text = detail
        statusDetail.visibility = if (detail.isNullOrEmpty()) GONE else VISIBLE
        statusSpinner.visibility = if (busy) VISIBLE else GONE
        statusPill.visibility = VISIBLE
    }

    /** [top] 이면 화면 위쪽에(키보드가 아래를 덮을 때). */
    fun showHint(text: String, top: Boolean = false) {
        hint.layoutParams = (hint.layoutParams as LayoutParams).apply {
            gravity = (if (top) Gravity.TOP else Gravity.BOTTOM) or Gravity.CENTER_HORIZONTAL
            topMargin = if (top) dp(24) else 0
            bottomMargin = if (top) 0 else dp(40)
            leftMargin = dp(24); rightMargin = dp(24)
        }
        hint.text = text
        hint.animate().cancel()
        hint.alpha = 0f
        hint.visibility = VISIBLE
        val anim = ValueAnimator.areAnimatorsEnabled()
        hint.animate().alpha(1f).setDuration(if (anim) ANIM_MS else 0).withEndAction {
            hint.animate().alpha(0f).setStartDelay(HINT_MS).setDuration(if (anim) 250 else 0)
                .withEndAction { hint.visibility = GONE; hint.animate().startDelay = 0 }.start()
        }.start()
    }

    fun showUploadWait(text: String, onSkip: () -> Unit) {
        hideMenu()
        onUploadSkip = onSkip
        uploadWaitText.text = text
        uploadWait.visibility = VISIBLE
        uploadWait.bringToFront()
    }

    fun updateUploadWait(text: String) {
        uploadWaitText.text = text
    }

    // ── 메뉴 ──────────────────────────────────────────────

    /** 메뉴가 열린 때(uptimeMillis). 연 손짓의 손가락이 바로 단추를 누르지 않게 [OPEN_GUARD_MS] 동안 단추를 막는다. */
    private var menuShownAt = 0L

    /** 열린 지 [OPEN_GUARD_MS] 안의 누름이면 남기고 true(무시). 세 손가락 둘째 탭의 손가락이 단추를 누르지 않게. */
    private fun guarded(button: String): Boolean {
        val since = android.os.SystemClock.uptimeMillis() - menuShownAt
        if (since >= OPEN_GUARD_MS) return false
        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Menu", "tap_ignored_open_guard button=$button since_open_ms=$since")
        return true
    }

    /** 시트가 열려 있나(뒤로 = 막대로). */
    val sheetVisible get() = menuVisible && sheetView.visibility == VISIBLE

    private val autoHide = Runnable { if (menuVisible && !sheetVisible) hideMenu() }

    /** 막대만 보일 때 [ViewerQuickBar.AUTO_HIDE_MS] 손대지 않으면 숨는다. 시트를 읽는 동안은 숨지 않는다. */
    private fun restartAutoHide() {
        removeCallbacks(autoHide)
        if (!sheetVisible) postDelayed(autoHide, ViewerQuickBar.AUTO_HIDE_MS)
    }

    /** 1단계 막대를 연다(세 손가락 더블탭). */
    fun showMenu() {
        if (menuVisible) return
        menuShownAt = android.os.SystemClock.uptimeMillis()
        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Menu", "open level=bar")
        statusPill.alpha = 0f // 막대 뒤로 상태 글이 비치지 않게
        bar.setConfirming(false)
        scrim.visibility = VISIBLE
        bar.fit((if (scrim.width > 0) scrim.width else resources.displayMetrics.widthPixels) - scrim.paddingLeft - scrim.paddingRight)
        showBar(log = false)
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(if (ValueAnimator.areAnimatorsEnabled()) ANIM_MS else 0).start()
        barView.requestFocus()
    }

    private fun showBar(log: Boolean = true) {
        if (log) io.github.tunameatball.scrcpyrelay.log.AppLog.i("Menu", "open level=bar from=sheet")
        io.github.tunameatball.scrcpyrelay.relay.ImeRemote.onChange = null
        sheetView.visibility = GONE
        barView.visibility = VISIBLE
        scrim.setBackgroundColor(0x33000000) // 막대: 화면이 잘 보이게 옅게
        restartAutoHide()
    }

    private fun showSheet() {
        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Menu", "open level=sheet")
        sheet.show(ownNow, memNow, io.github.tunameatball.scrcpyrelay.connect.TransportPref.get(context), audioNow, infoVisible)
        sheet.showIme()
        io.github.tunameatball.scrcpyrelay.relay.ImeRemote.onChange = { post { sheet.showIme() } }
        val avail = (if (scrim.width > 0) scrim.width else resources.displayMetrics.widthPixels) - scrim.paddingLeft - scrim.paddingRight
        // 세로 보기(영상 방향을 따른다)에서는 42% 가 약 165dp 라 줄이 깨진다: 적어도 320dp(창이 더 좁으면 창 폭).
        sheetView.layoutParams = (sheetView.layoutParams as LayoutParams).apply { width = minOf(dp(400), maxOf((avail * 0.42f).toInt(), minOf(dp(320), avail))) }
        barView.visibility = GONE
        sheetView.visibility = VISIBLE
        scrim.setBackgroundColor(0x66000000)
        removeCallbacks(autoHide)
        if (ValueAnimator.areAnimatorsEnabled()) { sheetView.translationX = dp(48).toFloat(); sheetView.alpha = 0f
            sheetView.animate().translationX(0f).alpha(1f).setDuration(ANIM_MS).start() }
        sheetView.requestFocus()
    }

    /** 뒤로: 시트면 막대로, 막대면 닫기. */
    fun backPressed() { if (sheetVisible) showBar() else hideMenu() }

    fun hideMenu() {
        io.github.tunameatball.scrcpyrelay.relay.ImeRemote.onChange = null
        if (!menuVisible) return
        io.github.tunameatball.scrcpyrelay.log.AppLog.i("Menu", "close")
        removeCallbacks(autoHide)
        bar.setConfirming(false)
        statusPill.alpha = 1f
        scrim.animate().cancel()
        if (!ValueAnimator.areAnimatorsEnabled()) { scrim.visibility = GONE; return }
        scrim.animate().alpha(0f).setDuration(ANIM_MS).withEndAction { scrim.visibility = GONE; scrim.alpha = 1f }.start()
    }

    // ── 프레임 수·비트레이트·소리(시트 값) ──

    fun setPicture(own: OwnSettings.State, mem: OwnSettings.Vals) { ownNow = own; memNow = mem; if (sheetVisible) sheet.show(ownNow, memNow, io.github.tunameatball.scrcpyrelay.connect.TransportPref.get(context), audioNow, infoVisible) }

    fun setAudioSelected(on: Boolean) { audioNow = on; if (sheetVisible) sheet.show(ownNow, memNow, io.github.tunameatball.scrcpyrelay.connect.TransportPref.get(context), audioNow, infoVisible) }

    // ── 정보 ──────────────────────────────────────────────

    fun setInfoVisible(visible: Boolean) {
        infoChip.visibility = if (visible) VISIBLE else GONE
    }

    /** 상태 알림을 띄운다. 띄웠으면(1분에 한 번 등을 지나) true. */
    fun showNotice(n: Notice, arg: String): Boolean {
        val hold = notice.holdMs()
        if (!gate.allow(n, hold, android.os.SystemClock.elapsedRealtime())) return false
        val cut = rootWindowInsets?.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())?.top ?: 0
        (notice.layoutParams as LayoutParams).topMargin = maxOf(cut, if (infoVisible && width < dp(600)) infoChip.bottom else 0) + dp(12)
        notice.show(context.getString(n.text, arg), n.warn, hold)
        return true
    }
    private val gate = NoticeGate()

    fun setInfo(text: String) {
        infoChip.text = text
    }

    // ── 만들기 ────────────────────────────────────────────

    /** 한국어를 어절 단위로 줄바꿈한다(API 33+). 그 아래는 기본 동작. */
    private fun TextView.phraseBreak() = apply {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            lineBreakWordStyle = android.graphics.text.LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE
        }
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    private fun color(id: Int) = context.getColor(id)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val ANIM_MS = 150L
        private const val HINT_MS = 3_000L
        /**
         * 메뉴는 세 손가락 둘째 탭의 마지막 손가락을 뗄 때 열린다. 그 리듬 그대로의 한 번 더 탭(두 탭 사이는 보통 0.2~0.4초,
         * 안드로이드 더블탭 기준 0.3초)은 막고, 메뉴를 보고(나타나는 데 0.15초) 겨눠 누르는 손(보통 0.6초 넘음)은 막지 않게 600ms.
         * 막힌 누름은 since_open_ms 와 함께 남아 길이를 고칠 근거가 된다.
         */
        const val OPEN_GUARD_MS = 600L
    }
}
