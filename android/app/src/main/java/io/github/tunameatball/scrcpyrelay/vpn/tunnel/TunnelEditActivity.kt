package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.tunameatball.scrcpyrelay.R
import io.github.tunameatball.scrcpyrelay.log.Bg
import io.github.tunameatball.scrcpyrelay.log.AppLog

/**
 * 내장 VPN 설정 고치기(0.3.0): [칸 편집]·[원문 편집] 두 탭. 저장할 때 같은 검사를 거친다(WgForm).
 * 키는 가려 두고 [보기] 는 한 번 더 묻고 FLAG_SECURE 로 화면을 가린 동안만 보인다. 개인키는 복사하지 않는다.
 * 로그에는 바뀐 칸 이름만(`Tunnel config_edited fields=`), 값은 남기지 않는다.
 */
class TunnelEditActivity : androidx.activity.ComponentActivity() {
    private lateinit var original: WgConf
    private var textTab = false
    private var revealed = 0 // 보이는 키 칸 수 + QR 보이기
    private lateinit var fieldsBox: LinearLayout
    private lateinit var textBox: LinearLayout
    private lateinit var tabFields: TextView
    private lateinit var tabText: TextView
    private lateinit var raw: EditText
    private lateinit var rawError: TextView
    private lateinit var message: TextView
    private lateinit var publicKey: TextView
    private lateinit var allowedWarn: TextView
    private lateinit var previousBtn: TextView

    private class Row(val field: WgConf.Field?, val edit: EditText, val error: TextView)
    private val rows = LinkedHashMap<String, Row>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        original = TunnelStore.load(this) ?: run { finish(); return }
        setContentView(build())
        // 키가 담긴 화면: 최근 앱 미리보기는 늘 끈다(API 33+). 스크린숏 막기(FLAG_SECURE)는 키를 보일 때만.
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!dirty()) { finish(); return }
                AlertDialog.Builder(this@TunnelEditActivity).setTitle(R.string.vpn_discard_title)
                    .setPositiveButton(R.string.vpn_discard_ok) { _, _ -> finish() }.setNegativeButton(R.string.cancel, null).showPhrased()
            }
        })
        load(original)
        AppLog.i("Tunnel", "edit_open")
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun text(s: String, sp: Float, color: Int = R.color.text, bold: Boolean = false) = TextView(this).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(getColor(color))
        if (bold) setTypeface(typeface, Typeface.BOLD)
        phraseBreaks()
    }

    private fun link(s: String, color: Int = R.color.accent, onClick: () -> Unit) = text(s, 15f, color).apply {
        minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, dp(16), 0)
        val tv = TypedValue(); theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true); setBackgroundResource(tv.resourceId)
        setOnClickListener { onClick() }
    }

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }

    private fun field(key: String, label: Int, f: WgConf.Field?, secret: Boolean = false, number: Boolean = false, hint: String? = null, into: LinearLayout): Row {
        val l = text(getString(label), 13f, R.color.text_muted)
        val e = EditText(this).apply {
            id = View.generateViewId()
            setBackgroundResource(R.drawable.field); minHeight = dp(52); setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); setTextColor(getColor(R.color.text))
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            // 한 줄은 inputType 보다 먼저: setSingleLine 이 글자 가리기(PasswordTransformation)를 덮어쓴다.
            isSingleLine = true
            inputType = when {
                secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                number -> InputType.TYPE_CLASS_NUMBER
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            if (secret) typeface = Typeface.MONOSPACE
            if (hint != null) this.hint = hint
        }
        l.labelFor = e.id
        val err = text("", 13f, R.color.error).apply { visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        into.addView(l, lp(14)); into.addView(e, lp(6)); into.addView(err, lp(4))
        return Row(f, e, err).also { rows[key] = it }
    }

    private fun build(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(16), dp(24), dp(32)) }
        col.addView(text(getString(R.string.vpn_edit_title), 22f, bold = true).apply { isAccessibilityHeading = true }, lp())

        // 탭
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabFields = link(getString(R.string.vpn_tab_fields)) { switchTab(false) }
        tabText = link(getString(R.string.vpn_tab_text)) { switchTab(true) }
        tabs.addView(tabFields); tabs.addView(tabText)
        col.addView(tabs, lp(8))

        // 칸 편집
        fieldsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fieldsBox.addView(text(getString(R.string.vpn_sec_interface), 15f, bold = true).apply { isAccessibilityHeading = true }, lp(8))
        field("private", R.string.vpn_f_private, WgConf.Field.PRIVATE_KEY, secret = true, into = fieldsBox)
        val privActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        privActions.addView(revealLink("private"))
        privActions.addView(link(getString(R.string.vpn_new_keys)) { confirmNewKeys() })
        fieldsBox.addView(privActions, lp())
        fieldsBox.addView(text(getString(R.string.vpn_f_public), 13f, R.color.text_muted), lp(10))
        publicKey = text("", 15f).apply { typeface = Typeface.MONOSPACE; setTextIsSelectable(true) }
        fieldsBox.addView(publicKey, lp(4))
        fieldsBox.addView(link(getString(R.string.vpn_copy)) {
            val k = publicKey.text.toString(); if (WgConf.isKey(k)) { TunnelImport.copySensitive(this, "public key", k); say(getString(R.string.vpn_copied)) }
        }, lp())
        field("address", R.string.vpn_f_address, WgConf.Field.ADDRESS, into = fieldsBox)
        field("dns", R.string.vpn_f_dns, WgConf.Field.DNS, into = fieldsBox)
        field("mtu", R.string.vpn_f_mtu, WgConf.Field.MTU, number = true, into = fieldsBox)

        fieldsBox.addView(text(getString(R.string.vpn_sec_peer), 15f, bold = true).apply { isAccessibilityHeading = true }, lp(24))
        field("peer", R.string.vpn_f_peer_public, WgConf.Field.PEER_PUBLIC_KEY, into = fieldsBox)
        field("psk", R.string.vpn_f_psk, WgConf.Field.PRESHARED_KEY, secret = true, into = fieldsBox)
        fieldsBox.addView(revealLink("psk"), lp())
        field("endpoint", R.string.vpn_f_endpoint, WgConf.Field.ENDPOINT, into = fieldsBox)
        field("allowed", R.string.vpn_f_allowed, WgConf.Field.ALLOWED_IPS, hint = getString(R.string.vpn_allowed_hint), into = fieldsBox)
        allowedWarn = text(getString(R.string.vpn_allowed_all), 13f, R.color.warn).apply { visibility = View.GONE }
        fieldsBox.addView(allowedWarn, lp(4))
        field("keepalive", R.string.vpn_f_keepalive, WgConf.Field.KEEPALIVE, number = true, into = fieldsBox)
        col.addView(fieldsBox, lp())

        rows["private"]!!.edit.addTextChangedListener(watch { updatePublicKey() })
        rows["allowed"]!!.edit.addTextChangedListener(watch { updateAllowedWarn() })

        // 원문 편집
        textBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        textBox.addView(text(getString(R.string.vpn_text_help), 13f, R.color.text_muted), lp(8))
        raw = EditText(this).apply {
            setBackgroundResource(R.drawable.field); setPadding(dp(12), dp(12), dp(12), dp(12))
            typeface = Typeface.MONOSPACE; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setTextColor(getColor(R.color.text))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            gravity = Gravity.TOP or Gravity.START; minLines = 12
            contentDescription = getString(R.string.vpn_tab_text)
        }
        textBox.addView(raw, lp(8))
        rawError = text("", 13f, R.color.error).apply { visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        textBox.addView(rawError, lp(4))
        col.addView(textBox, lp())

        // 저장·되돌리기·이전 설정·QR
        message = text("", 14f, R.color.text_muted).apply { visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        col.addView(message, lp(16))
        val save = TextView(this).apply {
            text = getString(R.string.vpn_save); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); setTextColor(getColor(R.color.on_accent))
            setBackgroundResource(R.drawable.button_primary); gravity = Gravity.CENTER; minHeight = dp(52)
            setOnClickListener { save() }
        }
        col.addView(save, lp(12))
        col.addView(link(getString(R.string.vpn_revert)) { revert() }, lp(8))
        previousBtn = link(getString(R.string.vpn_previous)) { confirmPrevious() }
        col.addView(previousBtn, lp())
        col.addView(link(getString(R.string.vpn_export)) { confirmExport() }, lp(8))

        val scroll = ScrollView(this).apply { isFillViewport = true; addView(col) }
        // 화면 가장자리(상태 막대·내비게이션 막대·키보드)만큼 띄운다.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(io.github.tunameatball.scrcpyrelay.Adaptive.SAFE or android.view.WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom); insets
        }
        // 넓은 창: 편집 칸을 읽기 좋은 폭으로 가운데에(0.6.5).
        io.github.tunameatball.scrcpyrelay.Adaptive.limitWidth(col)
        renderTabs()
        return scroll
    }

    private fun watch(f: () -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) = f()
    }

    private fun revealLink(key: String): TextView {
        lateinit var t: TextView
        t = link(getString(R.string.vpn_show)) {
            val e = rows[key]!!.edit
            val shown = e.inputType and InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            if (shown) { setSecret(e, true); t.text = getString(R.string.vpn_show); secure(-1) }
            else confirm(R.string.vpn_show_title, R.string.vpn_show_message, R.string.vpn_show) {
                secure(+1); setSecret(e, false); t.text = getString(R.string.vpn_hide)
                AppLog.i("Tunnel", "edit_reveal field=$key")
            }
        }
        return t
    }

    private fun setSecret(e: EditText, hidden: Boolean) {
        val sel = e.selectionEnd
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            (if (hidden) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        e.typeface = Typeface.MONOSPACE
        e.setSelection(sel.coerceIn(0, e.length()))
    }

    /** 키가 보이는 동안 화면 가리기(스크린숏·최근 앱 미리보기 막기). */
    private fun secure(delta: Int) {
        revealed = (revealed + delta).coerceAtLeast(0)
        SecureScreen.set(this, revealed > 0)
    }

    private fun confirm(title: Int, msg: Int, ok: Int, onOk: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton(ok) { _, _ -> onOk() }.setNegativeButton(R.string.cancel, null).showPhrased()
    }

    private fun say(s: String, error: Boolean = false) {
        message.visibility = View.VISIBLE; message.text = s
        message.setTextColor(getColor(if (error) R.color.error else R.color.text_muted))
    }

    private fun load(c: WgConf) {
        val f = WgForm.fieldsOf(c)
        rows["private"]!!.edit.setText(f.privateKey); rows["address"]!!.edit.setText(f.address); rows["dns"]!!.edit.setText(f.dns)
        rows["mtu"]!!.edit.setText(f.mtu); rows["peer"]!!.edit.setText(f.peerPublicKey); rows["psk"]!!.edit.setText(f.presharedKey)
        rows["endpoint"]!!.edit.setText(f.endpoint); rows["allowed"]!!.edit.setText(f.allowedIps); rows["keepalive"]!!.edit.setText(f.keepalive)
        raw.setText(WgForm.maskedText(c, getString(R.string.vpn_mask)))
        rows.values.forEach { it.error.visibility = View.GONE }
        rawError.visibility = View.GONE
        previousBtn.visibility = if (TunnelStore.loadPrevious(this) != null) View.VISIBLE else View.GONE
        updatePublicKey(); updateAllowedWarn()
    }

    private fun formFields() = WgForm.Fields(
        rows["private"]!!.edit.text.toString(), rows["address"]!!.edit.text.toString(), rows["dns"]!!.edit.text.toString(),
        rows["mtu"]!!.edit.text.toString(), rows["peer"]!!.edit.text.toString(), rows["psk"]!!.edit.text.toString(),
        rows["endpoint"]!!.edit.text.toString(), rows["allowed"]!!.edit.text.toString(), rows["keepalive"]!!.edit.text.toString(),
    )

    private fun updatePublicKey() {
        val k = rows["private"]!!.edit.text.toString().trim()
        publicKey.text = if (WgConf.isKey(k)) runCatching { com.wireguard.crypto.KeyPair(com.wireguard.crypto.Key.fromBase64(k)).publicKey.toBase64() }.getOrDefault("-") else "-"
    }

    private fun updateAllowedWarn() {
        val a = rows["allowed"]!!.edit.text.toString().split(",").map { it.trim() }
        allowedWarn.visibility = if (a.any { it == "0.0.0.0/0" || it == "::/0" }) View.VISIBLE else View.GONE
    }

    /** 지금 탭의 내용 → 설정·오류. 원문이 꼴부터 틀리면 null(오류는 rawError 에). */
    private fun current(): Pair<WgConf, Map<WgConf.Field, WgConf.Error>>? = if (!textTab) WgForm.toConf(formFields(), original)
        else try { WgForm.fromText(raw.text.toString(), WgForm.toConf(formFields(), original).first, getString(R.string.vpn_mask)) } catch (e: WgConf.Companion.ParseError) {
            rawError.visibility = View.VISIBLE; rawError.text = getString(R.string.vpn_text_error, TunnelText.parseError(this, e)); null
        }

    private fun switchTab(toText: Boolean) {
        if (toText == textTab) return
        if (toText) {
            raw.setText(WgForm.maskedText(WgForm.toConf(formFields(), original).first, getString(R.string.vpn_mask)))
        } else {
            val c = current() ?: return
            val keepSecret = rows.values.map { it.edit.inputType }
            load(c.first)
            rows.values.forEachIndexed { i, r -> r.edit.inputType = keepSecret[i] }
        }
        rawError.visibility = View.GONE
        message.visibility = View.GONE
        textTab = toText
        renderTabs()
    }

    private fun renderTabs() {
        fieldsBox.visibility = if (textTab) View.GONE else View.VISIBLE
        textBox.visibility = if (textTab) View.VISIBLE else View.GONE
        for ((t, on) in listOf(tabFields to !textTab, tabText to textTab)) {
            t.setTextColor(getColor(if (on) R.color.accent else R.color.text_muted))
            t.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
            t.isSelected = on
            t.stateDescription = if (on) getString(R.string.state_selected) else null
        }
    }

    private fun showErrors(errs: Map<WgConf.Field, WgConf.Error>) {
        for (r in rows.values) {
            val e = r.field?.let { errs[it] }
            r.error.visibility = if (e == null) View.GONE else View.VISIBLE
            r.error.text = e?.let { TunnelText.error(this, it) } ?: ""
            r.edit.setBackgroundResource(if (e == null) R.drawable.field else R.drawable.field_error)
        }
        if (textTab && errs.isNotEmpty()) {
            rawError.visibility = View.VISIBLE
            rawError.text = errs.entries.joinToString("\n") { "${TunnelText.fieldName(this, it.key)}: ${TunnelText.error(this, it.value)}" }
        }
    }

    private fun save() {
        val (c, errs) = current() ?: return
        showErrors(errs)
        if (errs.isNotEmpty()) {
            say(getString(R.string.vpn_has_errors), error = true)
            AppLog.i("Tunnel", "config_edit_invalid fields=${errs.keys.joinToString(",") { it.key }} tab=${if (textTab) "text" else "fields"}")
            return
        }
        val changed = c.changedFields(original)
        if (changed.isEmpty()) { say(getString(R.string.vpn_unchanged)); return }
        try { TunnelStore.save(this, c) } catch (e: Exception) {
            AppLog.w("Tunnel", "config_edit_save_fail err=${e.javaClass.simpleName}")
            say(getString(R.string.vpn_save_failed), error = true); return
        }
        AppLog.i("Tunnel", "config_edited fields=${changed.joinToString(",") { it.key }} tab=${if (textTab) "text" else "fields"}")
        original = c
        if (textTab) raw.setText(WgForm.maskedText(c, getString(R.string.vpn_mask)))
        previousBtn.visibility = View.VISIBLE
        say(getString(R.string.vpn_saved))
        askReapply()
    }

    private fun askReapply() {
        if (!EmbeddedTunnel.isUp) return
        AlertDialog.Builder(this).setTitle(R.string.vpn_reapply_title).setMessage(R.string.vpn_reapply_message)
            .setPositiveButton(R.string.vpn_reapply_ok) { _, _ ->
                // 다시 연결은 화면을 닫아도 끝까지(앱 범위). 결과 줄은 화면이 있을 때만.
                Bg.launch("tunnel-reapply") {
                    val ok = EmbeddedTunnel.reapply(applicationContext)
                    withContext(Dispatchers.Main) { if (!isDestroyed) say(getString(if (ok) R.string.vpn_reapplied else R.string.vpn_reapply_failed), error = !ok) }
                }
            }
            .setNegativeButton(R.string.vpn_reapply_later) { _, _ -> AppLog.i("Tunnel", "config_reapply_later") }
            .showPhrased()
    }

    private fun revert() {
        load(original)
        say(getString(R.string.vpn_revert))
        AppLog.i("Tunnel", "edit_revert")
    }

    private fun confirmPrevious() = confirm(R.string.vpn_previous_title, R.string.vpn_previous_message, R.string.vpn_previous) {
        if (!runCatching { TunnelStore.restorePrevious(this) }.getOrDefault(false)) { say(getString(R.string.vpn_save_failed), error = true); return@confirm }
        val c = TunnelStore.load(this) ?: return@confirm
        AppLog.i("Tunnel", "config_restored_previous fields=${c.changedFields(original).joinToString(",") { it.key }}")
        original = c
        load(c)
        say(getString(R.string.vpn_previous_done))
        askReapply()
    }

    private fun confirmNewKeys() = confirm(R.string.vpn_new_keys_title, R.string.vpn_new_keys_message, R.string.vpn_new_keys) {
        val kp = com.wireguard.crypto.KeyPair()
        rows["private"]!!.edit.setText(kp.privateKey.toBase64())
        updatePublicKey()
        say(getString(R.string.vpn_new_keys_done))
        AppLog.i("Tunnel", "edit_new_keypair")
    }

    private fun confirmExport() = confirm(R.string.vpn_export_title, R.string.vpn_export_message, R.string.vpn_export) {
        val c = TunnelStore.load(this) ?: return@confirm
        secure(+1)
        val size = (minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 0.8).toInt()
        val img = ImageView(this).apply { setImageBitmap(TunnelImport.encodeQr(c.toWgQuick(), size)); contentDescription = getString(R.string.vpn_export) }
        val left = text("", 14f, R.color.text_muted).apply { gravity = Gravity.CENTER }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(8)); addView(img); addView(left, lp(8)) }
        val d = AlertDialog.Builder(this).setView(box).setPositiveButton(R.string.vpn_export_close, null).create()
        SecureScreen.apply(d, this)
        val t0 = System.currentTimeMillis()
        // 30초 뒤 저절로 닫는다(개인키가 든 QR 을 오래 두지 않게). 화면이 없어지면 함께 멈춘다.
        val tick = lifecycleScope.launch {
            while (true) {
                val s = 30 - ((System.currentTimeMillis() - t0) / 1000).toInt()
                if (s <= 0) { d.dismiss(); break }
                left.text = getString(R.string.vpn_export_left, s)
                delay(1000)
            }
        }
        d.setOnDismissListener { tick.cancel(); secure(-1); AppLog.i("Tunnel", "export_qr_closed shown_ms=${System.currentTimeMillis() - t0}") }
        d.show()
        AppLog.i("Tunnel", "export_qr_shown")
    }

    private fun dirty(): Boolean = current()?.first?.let { it != original } ?: true
}
