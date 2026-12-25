package io.github.tunameatball.scrcpyrelay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * 보기 화면 메뉴 2단계: [설정] 을 누르면 오른쪽에서 나오는 시트. 세로 목록이라 항목이 늘어도 아래로만 는다.
 * 줄마다 이름 + 지금 값을 바로 바꾸는 작은 분할 단추나 스위치. 한 단계 더 들어가는 화면은 없다. [←] 는 1단계 막대로.
 */
class ViewerSettingsSheet(private val context: Context, private val listener: Listener, private val grouped: Boolean = false) {
    interface Listener {
        fun back()
        fun setFps(fps: Int)
        fun setRate(kbps: Int)
        fun setCodec(pref: Int)
        fun setTransport(choice: String)
        fun setAudio(on: Boolean)
        fun setInfoVisible(on: Boolean)
        fun sendLog()
    }

    private val fpsButtons = HashMap<Int, TextView>()
    private val rateButtons = HashMap<Int, TextView>()
    private var rateNote: TextView? = null
    private val codecButtons = HashMap<Int, TextView>()
    private var codecNote: TextView? = null
    /** 화면 시안(MockActivity)이 정하는 값. null 이면 이 기기를 본다. */
    var canH265: Boolean? = null
    private var ownNote: TextView? = null
    private val transportButtons = HashMap<String, TextView>()
    private var audioSwitch: Switch? = null
    private var infoSwitch: Switch? = null
    private var imeSwitch: Switch? = null
    private var imeNote: TextView? = null
    private var quiet = false

    fun build(): View {
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        // 머리: [←] 보기 설정
        val head = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(ImageButton(context).apply {
            setImageResource(R.drawable.ic_back); imageTintList = ColorStateList.valueOf(color(R.color.tile_text))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, null)
            contentDescription = context.getString(R.string.back)
            setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); listener.back() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        head.addView(TextView(context).apply {
            setText(R.string.sheet_title); textSize = 18f; setTextColor(color(R.color.tile_text))
            setTypeface(typeface, Typeface.BOLD); isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8) })
        list.addView(head)

        // 보기: 프레임 수·연결 방식·소리를 한 묶음에(줄마다 묶음 제목을 두면 같은 말이 되풀이됐다).
        var g = section(list, R.string.sheet_section_view)
        g.addView(row(R.string.sheet_fps, segmented(listOf(60 to "60", 30 to "30"), fpsButtons) { listener.setFps(it) }))
        g.addView(divider())
        // 비트레이트: 단추가 다섯이라 이름 아래 한 줄을 통째로 쓴다.
        g.addView(TextView(context).apply { setText(R.string.sheet_rate); textSize = 16f; setTextColor(color(R.color.tile_text)); setPadding(0, dp(12), 0, dp(8)) })
        g.addView(segmented(OwnSettings.RATES.map { it to if (it == 0) context.getString(R.string.sheet_rate_auto) else OwnSettings.mbps(it) }, rateButtons, fill = true) { listener.setRate(it) },
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        rateNote = rowNote().apply { setPadding(0, dp(8), dp(8), dp(12)) }
        g.addView(rateNote)
        g.addView(divider())
        g.addView(row(R.string.sheet_codec, segmented(listOf(0 to context.getString(R.string.sheet_rate_auto), 1 to "H.264"), codecButtons) { listener.setCodec(it) }))
        codecNote = rowNote()
        g.addView(codecNote)
        // 프레임 수·비트레이트·코덱 모두에 걸리는 말이라 선 없이 여백으로만 띄운다.
        ownNote = rowNote()
        g.addView(ownNote)
        g.addView(divider())
        g.addView(row(R.string.sheet_transport, segmented(listOf("tcp" to context.getString(R.string.transport_tcp), "udp" to context.getString(R.string.transport_udp)), transportButtons) { listener.setTransport(it) }))
        g.addView(divider())
        audioSwitch = switch { listener.setAudio(it) }
        g.addView(row(R.string.sheet_sound, audioSwitch!!, toggles = audioSwitch))
        g.addView(divider())
        g.addView(volumeRow())
        list.addView(TextView(context).apply {
            setText(R.string.sheet_reconnect_note); textSize = 13f; setTextColor(0xB3F1F3F6.toInt())
            setPadding(dp(if (grouped) 16 else 0), dp(8), 0, 0)
        })

        // Redroid 화면 키보드: 중계기가 알려 준 실제 상태. 누르면 중계기에 보내고 다음 알림으로 맞춘다.
        g = section(list, R.string.ime_section)
        imeSwitch = switch { on ->
            if (!io.github.tunameatball.scrcpyrelay.relay.ImeRemote.request(on, "sheet")) showIme()
        }
        g.addView(row(R.string.ime_title_short, imeSwitch!!, toggles = imeSwitch))
        // 설명은 스위치마다 바로 아래에(두 문단이 묶음 아래 한 덩어리면 어느 줄 설명인지 헷갈렸다).
        imeNote = rowNote().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        g.addView(imeNote)
        // ③ 조합 중 글자를 앱 입력칸에 바로 보이기(기본 켬, 설정은 이 기기에만).
        val prefs = context.getSharedPreferences("main", Context.MODE_PRIVATE)
        val composeSwitch = Switch(context).apply {
            minimumHeight = dp(48)
            isChecked = io.github.tunameatball.scrcpyrelay.input.ComposePref.on(prefs)
            setOnCheckedChangeListener { _, on ->
                io.github.tunameatball.scrcpyrelay.input.ComposePref.set(prefs, on)
                io.github.tunameatball.scrcpyrelay.log.AppLog.i("Ime", "compose_setting on=$on")
            }
        }
        g.addView(divider())
        g.addView(row(R.string.ime_compose, composeSwitch, toggles = composeSwitch))
        g.addView(rowNote().apply { setText(R.string.ime_compose_help) })
        showIme()

        // 세 손가락 메뉴: 끄면 터치 붙잡기(60ms)가 없고 메뉴는 뒤로 가기로. 바로 적용(다음 터치부터), 세션은 그대로.
        g = section(list, R.string.triple_menu_section)
        val tripleSwitch = Switch(context).apply {
            minimumHeight = dp(48)
            isChecked = io.github.tunameatball.scrcpyrelay.TripleMenuPref.on(prefs)
            setOnCheckedChangeListener { _, on -> TripleMenuLog.change(prefs, on, "sheet") }
        }
        g.addView(row(R.string.triple_menu_title, tripleSwitch, toggles = tripleSwitch))
        g.addView(rowNote().apply { setText(R.string.triple_menu_help) })

        g = section(list, R.string.sheet_section_info)
        infoSwitch = switch { listener.setInfoVisible(it) }
        g.addView(row(R.string.sheet_info_overlay, infoSwitch!!, toggles = infoSwitch))
        val noticeSwitch = Switch(context).apply {
            minimumHeight = dp(48)
            isChecked = io.github.tunameatball.scrcpyrelay.notice.NoticePref.on(prefs)
            setOnCheckedChangeListener { _, on ->
                io.github.tunameatball.scrcpyrelay.notice.NoticePref.set(prefs, on)
                io.github.tunameatball.scrcpyrelay.log.AppLog.i("Config", "status_notice_changed to=${if (on) "on" else "off"}")
            }
        }
        g.addView(divider())
        g.addView(row(R.string.notice_setting, noticeSwitch, toggles = noticeSwitch))
        g.addView(rowNote().apply { setText(R.string.notice_setting_help) })
        // [로그 보내기]는 설정의 "진단 로그를 중계기로 보내기"가 켜져 있을 때만(기본 끔).
        if (io.github.tunameatball.scrcpyrelay.log.LogSync.isEnabled(context)) {
            g.addView(divider())
            g.addView(row(R.string.sheet_send_log, null, onClick = { listener.sendLog() }))
        }

        return ScrollView(context).apply {
            background = rounded(color(R.color.panel), dp(24).toFloat())
            elevation = dp(8).toFloat()
            clipToOutline = true
            isClickable = true // 시트 안 누름이 Redroid 로 새지 않게
            addView(list, android.widget.FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    /** 지금 값 표시(바깥에서 바뀌었을 때도). 리스너는 부르지 않는다. */
    fun show(own: OwnSettings.State, mem: OwnSettings.Vals, transport: String, audio: Boolean, info: Boolean) {
        quiet = true
        val v = own.shown(mem)
        fpsButtons.forEach { (k, b) -> b.markSelected(k == v.fps) }
        val on = own.rate == OwnSettings.Rate.OK
        rateButtons.forEach { (k, b) -> b.markSelected(k == v.kbps); b.isEnabled = on; b.alpha = if (on) 1f else 0.45f }
        rateNote?.text = when (own.rate) {
            OwnSettings.Rate.OLD -> context.getString(R.string.sheet_rate_old)
            OwnSettings.Rate.IGNORED -> context.getString(R.string.sheet_rate_ignored)
            OwnSettings.Rate.OK -> context.getString(R.string.sheet_rate_note) +
                if (own.nowKbps > 0 && (v.kbps == 0 || v.kbps !in OwnSettings.RATES)) " " + context.getString(R.string.sheet_rate_now, OwnSettings.mbps(own.nowKbps)) else ""
        }
        val codecOff = when {
            own.rate == OwnSettings.Rate.OLD -> R.string.sheet_rate_old
            !own.avail -> R.string.sheet_codec_no_encoder
            !(canH265 ?: (VideoCaps.bits(context) and io.github.tunameatball.scrcpyrelay.scrcpy.VideoCodec.H265.bit != 0)) -> R.string.sheet_codec_no_decoder
            else -> null
        }
        codecButtons.forEach { (k, b) -> b.markSelected(k == v.codec); b.isEnabled = codecOff == null; b.alpha = if (codecOff == null) 1f else 0.45f }
        codecNote?.text = when {
            codecOff != null -> context.getString(codecOff)
            own.fell -> context.getString(R.string.sheet_codec_fell)
            else -> context.getString(R.string.sheet_codec_note, if (own.h265) "H.265" else "H.264")
        }
        ownNote?.setText(when {
            own.rate == OwnSettings.Rate.OLD -> R.string.sheet_own_old
            own.follows(mem) -> R.string.sheet_own_follow
            else -> R.string.sheet_own_note
        })
        transportButtons.forEach { (k, v) -> v.markSelected(k == transport) }
        audioSwitch?.isChecked = audio
        infoSwitch?.isChecked = info
        quiet = false
    }

    /** 화면 키보드 줄을 지금 상태로(중계기 알림·시트 열기 때). 리스너는 부르지 않는다. 메인 스레드에서. */
    fun showIme() {
        val st = io.github.tunameatball.scrcpyrelay.relay.ImeRemote.state
        quiet = true
        imeSwitch?.isEnabled = st != null
        // 단추는 중계기가 지키는 값(want): 실제와 다르면(바꾸기 실패) 알림 줄에 실제 상태. 실제를 단추에 보이면 실패 뒤 되돌릴 수 없었다.
        imeSwitch?.isChecked = st?.wantOn ?: (io.github.tunameatball.scrcpyrelay.relay.ImeRemote.lastKnown() ?: false)
        quiet = false
        imeNote?.setText(when {
            st == null -> R.string.ime_waiting
            st.on == null || st.err != "-" -> R.string.ime_no_answer
            st.on != st.wantOn -> if (st.on) R.string.ime_mismatch_on else R.string.ime_mismatch_off
            else -> R.string.ime_help
        })
    }

    /** 묶음 제목을 넣고 줄을 담을 곳을 돌려준다. [grouped] 면 둥근 그릇 안(다듬은 판), 아니면 목록 그대로. */
    private fun section(list: LinearLayout, title: Int): LinearLayout {
        list.addView(header(title))
        if (!grouped) return list
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(color(R.color.tile), dp(20).toFloat())
            setPadding(dp(16), dp(4), dp(12), dp(4))
        }
        list.addView(box, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return box
    }

    private fun divider() = View(context).apply { setBackgroundColor(0x1FFFFFFF) }.also {
        it.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(1))
    }

    private fun header(text: Int) = TextView(context).apply {
        setText(text); textSize = 13f; setTypeface(typeface, Typeface.BOLD); setTextColor(0xFF9FC1FF.toInt())
        isAccessibilityHeading = true
        setPadding(0, dp(16), 0, dp(4))
    }

    /**
     * 소리 크기: "소리 크기 ……… 70%" 줄과 그 아래 슬라이더(0~100%, 5% 단위). 끄는 동안 바로 들리고(다시 연결 없음),
     * 손을 뗄 때 기억하고 `Audio gain pct= db=` 한 줄. 소리 끄기와 따로 기억한다. 곡선은 [io.github.tunameatball.scrcpyrelay.audio.AppGain].
     */
    private fun volumeRow(): View {
        val gain = io.github.tunameatball.scrcpyrelay.audio.AppGain
        val prefs = context.getSharedPreferences("main", android.content.Context.MODE_PRIVATE)
        val value = TextView(context).apply {
            textSize = 16f; setTextColor(color(R.color.tile_text)); fontFeatureSettings = "tnum"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO // 슬라이더가 읽는다
        }
        fun pctText(p: Int) = context.getString(R.string.sheet_volume_pct, p)
        val bar = android.widget.SeekBar(context).apply {
            max = 100 / io.github.tunameatball.scrcpyrelay.audio.AppGain.STEP
            progress = gain.current / io.github.tunameatball.scrcpyrelay.audio.AppGain.STEP
            contentDescription = context.getString(R.string.sheet_volume)
            stateDescription = pctText(gain.current)
            progressTintList = ColorStateList.valueOf(color(R.color.sheet_accent))
            thumbTintList = ColorStateList.valueOf(color(R.color.sheet_accent))
            progressBackgroundTintList = ColorStateList.valueOf(color(R.color.sheet_switch_off))
            minimumHeight = dp(48)
            setPadding(dp(4), 0, dp(4), 0)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                    val pct = p * io.github.tunameatball.scrcpyrelay.audio.AppGain.STEP
                    gain.current = pct // 재생 스레드가 다음 덩어리부터 20ms 램프로 따른다
                    value.text = pctText(pct)
                    s.stateDescription = pctText(pct)
                    if (!fromUser) settle() // 키보드·TalkBack 으로 바꿀 때는 손 떼기가 없다
                }
                override fun onStartTrackingTouch(s: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(s: android.widget.SeekBar) = settle()
                private fun settle() {
                    val pct = gain.current
                    if (pct == gain.load(prefs)) return
                    gain.save(prefs, pct)
                    io.github.tunameatball.scrcpyrelay.log.AppLog.i("Audio", "gain pct=$pct db=${gain.dbText(pct)} from=sheet")
                }
            })
        }
        value.text = pctText(gain.current)
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(6))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(context).apply { setText(R.string.sheet_volume); textSize = 16f; setTextColor(color(R.color.tile_text))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(value)
            })
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })
        }
    }

    /** 묶음 안 스위치 바로 아래 작은 설명 줄. */
    private fun rowNote() = TextView(context).apply {
        textSize = 13f; setTextColor(0xB3F1F3F6.toInt())
        setPadding(0, 0, dp(8), dp(12))
    }

    /** 한 줄: 이름(왼쪽) + 조작(오른쪽). [toggles] 면 줄 어디를 눌러도 스위치를 바꾼다. */
    private fun row(label: Int, control: View?, toggles: Switch? = null, onClick: (() -> Unit)? = null) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        addView(TextView(context).apply { setText(label); textSize = 16f; setTextColor(color(R.color.tile_text)) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (control != null) marginEnd = dp(16) }) // 글자를 키워도 조작에 붙지 않게
        control?.let { addView(it) }
        if (toggles != null || onClick != null) {
            background = RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), null, rounded(0xFFFFFFFF.toInt(), dp(12).toFloat()))
            isClickable = true; isFocusable = true
            setOnClickListener { toggles?.toggle(); onClick?.invoke() }
        }
    }

    private fun switch(onChange: (Boolean) -> Unit) = Switch(context).apply {
        minimumHeight = dp(48)
        setOnCheckedChangeListener { _, on -> if (!quiet) onChange(on) }
    }

    /** 작은 분할 단추(여럿 중 하나, [fill] 이면 폭을 고르게 나눠 채운다). 고른 쪽은 강조색 채움, TalkBack "선택됨". */
    private fun <T> segmented(items: List<Pair<T, String>>, into: HashMap<T, TextView>, fill: Boolean = false, onPick: (T) -> Unit) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        background = rounded(color(R.color.tile), dp(20).toFloat())
        setPadding(dp(4), dp(4), dp(4), dp(4))
        for ((key, label) in items) {
            val b = TextView(context).apply {
                text = label; textSize = 14f; gravity = Gravity.CENTER; maxLines = 1
                minimumWidth = if (fill) 0 else dp(64); minimumHeight = dp(40)
                if (!fill) setPadding(dp(12), 0, dp(12), 0)
                setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
                    intArrayOf(0xFFFFFFFF.toInt(), color(R.color.tile_text))))
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_selected), rounded(color(R.color.accent), dp(16).toFloat()))
                    addState(intArrayOf(), rounded(0x00000000, dp(16).toFloat()))
                }
                isClickable = true; isFocusable = true
                setOnClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    into.forEach { (k, v) -> v.markSelected(k == key) }
                    onPick(key)
                }
            }
            into[key] = b
            addView(b, if (fill) LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) else LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        }
    }

    private fun View.markSelected(on: Boolean) {
        isSelected = on
        stateDescription = if (on) context.getString(R.string.state_selected) else null
    }

    private fun rounded(c: Int, r: Float) = GradientDrawable().apply { setColor(c); cornerRadius = r }
    private fun color(id: Int) = context.getColor(id)
    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()
}
