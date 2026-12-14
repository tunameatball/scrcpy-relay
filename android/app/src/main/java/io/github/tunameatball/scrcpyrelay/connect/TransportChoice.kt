package io.github.tunameatball.scrcpyrelay.connect

import io.github.tunameatball.scrcpyrelay.R
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.widget.LinearLayout
import android.widget.TextView
import io.github.tunameatball.scrcpyrelay.scrcpy.Transport

/**
 * 사용자가 고르는 연결 방식(0.2.0): TCP 또는 UDP(0.4.0 부터 기본 UDP). 첫 화면과 보기 화면 메뉴가 같은 값(prefs "transport")을 쓴다.
 * TCP 를 고르면 중계기 TCP(tcp-relay)부터, UDP 면 udp 부터 시도하고, 안 되면 tcp-relay → tcp-adb 로 내려간다(ViewerActivity).
 */
object TransportPref {
    const val KEY = "transport"
    const val TCP = "tcp"
    const val UDP = "udp"

    private fun prefs(c: Context) = c.getSharedPreferences("main", Context.MODE_PRIVATE)

    fun get(c: Context): String = resolve(prefs(c).getString(KEY, null))

    /**
     * 저장값 → 연결 방식. 0.4.0 부터 기본은 UDP. 사용자가 고른 값(TCP 포함)이 있으면 그대로 둔다.
     */
    fun resolve(stored: String?): String = when (stored) {
        TCP -> TCP
        UDP -> UDP
        else -> DEFAULT
    }

    const val DEFAULT = UDP

    fun set(c: Context, v: String) { prefs(c).edit().putString(KEY, v).apply() }

    /** 고른 값으로 처음 시도할 길. */
    fun firstTransport(choice: String): Transport = if (choice == UDP) Transport.UDP else Transport.TCP_RELAY
}

/**
 * TCP / UDP 두 칸 선택(첫 화면 XML 과 보기 화면 메뉴가 같이 쓴다). 누르면 prefs 에 쓰고 [onChange] 를 부른다.
 * 다른 화면에서 바뀌어도 prefs 를 지켜보다 표시를 맞춘다. [dark] 면 보기 화면 메뉴 색(어두운 판).
 */
class TransportChoiceView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null, dark: Boolean = false) :
    LinearLayout(context, attrs) {

    var onChange: ((String) -> Unit)? = null
    private val tcp: TextView
    private val udp: TextView
    private val prefs = context.getSharedPreferences("main", Context.MODE_PRIVATE)
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == TransportPref.KEY) refresh() }

    /** 붙은 분할 단추(0.4.0 첫 화면, XML android:tag="connected"): 둥근 알약 그릇 안에 두 칸, 고른 쪽은 강조색 채움. */
    private val connected = tag == "connected"

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        contentDescription = context.getString(R.string.transport_label)
        tcp = choice(R.string.transport_tcp, R.string.transport_tcp_desc, dark) { pick(TransportPref.TCP) }
        udp = choice(R.string.transport_udp, R.string.transport_udp_desc, dark) { pick(TransportPref.UDP) }
        if (connected) {
            background = GradientDrawable().apply { setColor(context.getColor(R.color.surface)); cornerRadius = dp(28).toFloat() }
            setPadding(dp(4), dp(4), dp(4), dp(4))
            addView(tcp, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(udp, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        } else {
            addView(tcp, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
            addView(udp, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        }
        refresh()
    }

    private fun pick(v: String) {
        if (TransportPref.get(context) == v) return
        // 첫 화면에서 고른 것. 보기 화면 메뉴는 onChange 쪽(ViewerActivity.setTransport)이 같은 줄을 남긴다.
        if (onChange == null) io.github.tunameatball.scrcpyrelay.log.AppLog.i("Config", "transport_setting_changed to=$v where=home")
        TransportPref.set(context, v)
        refresh()
        onChange?.invoke(v)
    }

    private fun refresh() {
        val v = TransportPref.get(context)
        tcp.isSelected = v == TransportPref.TCP
        udp.isSelected = v == TransportPref.UDP
        for (b in listOf(tcp, udp)) b.stateDescription = if (b.isSelected) context.getString(R.string.state_selected) else null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefs.registerOnSharedPreferenceChangeListener(listener)
        refresh()
    }

    override fun onDetachedFromWindow() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        super.onDetachedFromWindow()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun choice(label: Int, description: Int, dark: Boolean, onClick: () -> Unit) = TextView(context).apply {
        setText(label)
        textSize = if (dark) 14f else 15f
        gravity = Gravity.CENTER
        minimumHeight = dp(if (dark) 52 else 48)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        contentDescription = context.getString(description)
        val idle = context.getColor(if (dark) R.color.tile_text else R.color.text)
        setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
            intArrayOf(if (dark) 0xFFFFFFFF.toInt() else context.getColor(R.color.accent), idle)))
        if (connected) {
            setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_selected), intArrayOf()),
                intArrayOf(context.getColor(R.color.on_accent), idle)))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_selected), GradientDrawable().apply { setColor(context.getColor(R.color.accent)); cornerRadius = dp(24).toFloat() })
                addState(intArrayOf(), GradientDrawable().apply { setColor(0x00000000); cornerRadius = dp(24).toFloat() })
            }, null)
            isClickable = true; isFocusable = true
            setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onClick() }
            return@apply
        }
        val radius = dp(if (dark) 20 else 14).toFloat()
        val selected = GradientDrawable().apply {
            setColor(if (dark) 0x4D125BD9 else 0x1A125BD9)
            setStroke(dp(2), 0xFF5B8FEA.toInt())
            cornerRadius = radius
        }
        val normal = GradientDrawable().apply {
            setColor(if (dark) context.getColor(R.color.tile) else 0x00000000)
            if (!dark) setStroke(dp(1), context.getColor(R.color.text_muted) and 0x55FFFFFF)
            cornerRadius = radius
        }
        background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_selected), selected)
            addState(intArrayOf(), normal)
        }, null)
        isClickable = true
        isFocusable = true
        setOnClickListener { it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); onClick() }
    }
}
