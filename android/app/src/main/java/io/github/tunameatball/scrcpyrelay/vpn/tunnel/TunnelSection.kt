package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.tunameatball.scrcpyrelay.log.Bg
import io.github.tunameatball.scrcpyrelay.R
import io.github.tunameatball.scrcpyrelay.log.AppLog

/**
 * 연결 화면 고급 설정의 "내장 VPN" 묶음(0.3.0): 상태 줄(1초마다), 주소·서버, 가져오기 또는 고치기·지우기.
 * 가져오기: [QR로 가져오기] → 카메라로 찍기(CameraX, 누를 때만 카메라 권한) / 앨범에서 선택(Photo Picker, 권한 없음),
 * [파일로 가져오기](문서 열기), [붙여넣기](성공하면 클립보드를 비운다). 결과는 모두 registerForActivityResult 로 받는다.
 * 화면이 onCreate 에서 만들어야 한다(결과 받기 등록은 STARTED 전에만 된다).
 */
class TunnelSection(private val a: ComponentActivity) {
    private val status = a.findViewById<TextView>(R.id.vpn_status)
    private val info = a.findViewById<TextView>(R.id.vpn_info)
    private val help = a.findViewById<TextView>(R.id.vpn_help)
    private val importBox = a.findViewById<View>(R.id.vpn_import_box)
    private val setBox = a.findViewById<View>(R.id.vpn_set_box)
    private val message = a.findViewById<TextView>(R.id.vpn_message)
    private val cameraSettings = a.findViewById<View>(R.id.vpn_camera_settings)
    /** VPN 자동 켜기(1.0.2). 화면 값은 설정이 없으면 늘 꺼짐([io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.isOn]). */
    @Suppress("UseSwitchCompatOrMaterialCode")
    private val auto = a.findViewById<android.widget.Switch>(R.id.vpn_auto)
    private val autoNote = a.findViewById<View>(R.id.vpn_auto_note)
    /** 1초마다 상태 줄(핸드셰이크 지난 시간 등). 화면이 보일 때만. */
    private var tick: Job? = null

    private val scanLauncher = a.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val text = QrScanActivity.Holder.take()
        if (r.resultCode == android.app.Activity.RESULT_OK && text != null) importAndShow(text, TunnelImport.Source.QR_CAMERA)
    }
    private val cameraPermission = a.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> onCameraPermission(granted) }
    private val albumLauncher = a.registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> onPicked(uri, album = true) }
    private val fileLauncher = a.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> onPicked(uri, album = false) }
    private val editLauncher = a.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { render() }

    init {
        a.findViewById<View>(R.id.vpn_import_qr).setOnClickListener { chooseQrSource() }
        // 설정 화면(0.4.0): 설정이 있을 때 "QR·파일로 다시 가져오기"
        a.findViewById<View?>(R.id.vpn_reimport)?.setOnClickListener { chooseAnySource() }
        a.findViewById<View>(R.id.vpn_import_file).setOnClickListener {
            AppLog.i("Tunnel", "import_pick kind=file")
            fileLauncher.launch(arrayOf("*/*"))
        }
        a.findViewById<View>(R.id.vpn_import_paste).setOnClickListener { paste() }
        cameraSettings.setOnClickListener {
            a.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", a.packageName, null)))
        }
        a.findViewById<View>(R.id.vpn_edit).setOnClickListener { editLauncher.launch(Intent(a, TunnelEditActivity::class.java)) }
        a.findViewById<View>(R.id.vpn_clear).setOnClickListener { confirmClear() }
        auto.setOnCheckedChangeListener { _, on -> onAutoChanged(on) }
        render()
    }

    private var renderingAuto = false

    private fun onAutoChanged(on: Boolean) {
        if (renderingAuto) return
        if (on && !TunnelStore.has(a)) {
            // 설정 없이 켜려 함: 되돌리고 바로 아래 가져오기로 안내한다.
            AppLog.i("Vpn", "auto_set_refused why=no_config")
            renderAuto()
            autoNote.visibility = View.VISIBLE
            return
        }
        io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.set(a, on, "settings")
        renderStatus()
        // 켰는데 지금 꺼져 있으면 바로 켠다(앱을 열 때와 같은 판단).
        if (on) Bg.launch("vpn-auto-settings") { io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.onAppVisible(a.applicationContext, "settings") }
    }

    private fun renderAuto() {
        renderingAuto = true
        auto.isChecked = io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.isOn(a)
        renderingAuto = false
    }

    fun start() {
        tick?.cancel()
        tick = a.lifecycleScope.launch { while (true) { renderStatus(); delay(1000) } }
        if (cameraGranted()) cameraSettings.visibility = View.GONE
    }
    fun stop() { tick?.cancel(); tick = null }

    fun render() {
        val conf = TunnelStore.load(a)
        val none = conf == null
        importBox.visibility = if (none) View.VISIBLE else View.GONE
        help.visibility = importBox.visibility
        setBox.visibility = if (none) View.GONE else View.VISIBLE
        info.visibility = setBox.visibility
        if (conf != null) info.text = a.getString(R.string.vpn_info, conf.addresses.joinToString(", "), conf.endpoint, conf.peerPublicKey.take(8))
        renderAuto()
        if (!none) autoNote.visibility = View.GONE
        renderStatus()
    }

    private fun renderStatus() {
        status.text = when {
            !TunnelStore.has(a) -> a.getString(R.string.vpn_status_none)
            EmbeddedTunnel.turningOn -> a.getString(R.string.vpn_status_turning_on)
            EmbeddedTunnel.isUp -> {
                val hs = EmbeddedTunnel.stats(a)?.third ?: 0L
                when {
                    hs > 0 -> a.getString(R.string.vpn_status_on_hs, ((System.currentTimeMillis() - hs) / 1000).coerceAtLeast(0).toInt())
                    EmbeddedTunnel.handshakeTimedOut -> a.getString(R.string.vpn_status_on_no_hs)
                    else -> a.getString(R.string.vpn_status_on)
                }
            }
            EmbeddedTunnel.lastError == TunnelCore.CONFIG_UNREADABLE -> a.getString(R.string.vpn_status_unreadable)
            EmbeddedTunnel.lastError != null -> a.getString(R.string.vpn_status_error, EmbeddedTunnel.lastError)
            io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.isOn(a) -> a.getString(R.string.vpn_status_off_auto)
            else -> a.getString(R.string.vpn_status_off)
        }
    }

    private fun showMessage(text: String, error: Boolean = false) {
        message.visibility = View.VISIBLE
        message.text = text
        message.setTextColor(a.getColor(if (error) R.color.error else R.color.text_muted))
    }

    /** [QR·파일로 다시 가져오기](0.4.0): 카메라·앨범·파일·붙여넣기 중 하나. 가져오면 지금 설정은 직전 설정으로 남는다. */
    private fun chooseAnySource() {
        AlertDialog.Builder(a)
            .setTitle(R.string.vpn_reimport)
            .setItems(arrayOf(a.getString(R.string.vpn_qr_camera), a.getString(R.string.vpn_qr_album),
                a.getString(R.string.vpn_import_file), a.getString(R.string.vpn_import_paste))) { _, which ->
                when (which) {
                    0 -> scan(); 1 -> pickAlbum()
                    2 -> { AppLog.i("Tunnel", "import_pick kind=file"); fileLauncher.launch(arrayOf("*/*")) }
                    else -> paste()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** [QR로 가져오기]: 카메라로 찍기 / 앨범에서 선택. */
    private fun chooseQrSource() {
        AlertDialog.Builder(a)
            .setTitle(R.string.vpn_import_qr)
            .setItems(arrayOf(a.getString(R.string.vpn_qr_camera), a.getString(R.string.vpn_qr_album))) { _, which ->
                if (which == 0) scan() else pickAlbum()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun cameraGranted() = a.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** 카메라 권한은 이때만 묻는다. */
    private fun scan() {
        if (cameraGranted()) scanLauncher.launch(Intent(a, QrScanActivity::class.java))
        else { AppLog.i("Tunnel", "camera_permission_ask"); cameraPermission.launch(android.Manifest.permission.CAMERA) }
    }

    private fun onCameraPermission(granted: Boolean) {
        // 거절 뒤 다시 물을 수 없으면(다시 묻지 않음) 설정으로 가는 단추를 보인다.
        val forever = !granted && !a.shouldShowRequestPermissionRationale(android.Manifest.permission.CAMERA)
        AppLog.i("Tunnel", "camera_permission result=${if (granted) "granted" else if (forever) "denied_forever" else "denied"}")
        cameraSettings.visibility = if (forever) View.VISIBLE else View.GONE
        if (granted) scan()
        else showMessage(a.getString(if (forever) R.string.vpn_camera_denied_forever else R.string.vpn_camera_denied), error = true)
    }

    private fun pickAlbum() {
        AppLog.i("Tunnel", "import_pick kind=album")
        albumLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun onPicked(uri: Uri?, album: Boolean) {
        val kind = if (album) "album" else "file"
        if (uri == null) { AppLog.i("Tunnel", "import_pick_cancelled kind=$kind"); return }
        val t0 = android.os.SystemClock.elapsedRealtime()
        Bg.launch("tunnel-import", a.lifecycleScope) {
            val text = if (album) TunnelImport.decodeQr(a, uri) else TunnelImport.readText(a, uri)
            if (album) AppLog.i("Tunnel", "qr_scan source=album result=${when {
                text == null -> "unreadable"; runCatching { WgConf.parse(text) }.isFailure -> "not_wg"; else -> "ok" }} ms=${android.os.SystemClock.elapsedRealtime() - t0}")
            withContext(Dispatchers.Main) {
                if (text == null) {
                    AppLog.w("Tunnel", "config_import_fail from=$kind reason=unreadable")
                    showMessage(a.getString(if (album) R.string.vpn_qr_unreadable else R.string.vpn_file_unreadable), error = true)
                } else importAndShow(text, if (album) TunnelImport.Source.QR_IMAGE else TunnelImport.Source.FILE)
            }
        }
    }

    private fun paste() {
        val text = TunnelImport.clipboardText(a)
        if (text.isNullOrBlank()) { showMessage(a.getString(R.string.vpn_clipboard_empty), error = true); return }
        if (importAndShow(text, TunnelImport.Source.PASTE)) TunnelImport.clearClipboard(a) // 개인키가 클립보드에 남지 않게
    }

    private fun importAndShow(text: String, src: TunnelImport.Source): Boolean = when (val r = TunnelImport.importText(a, text, src)) {
        is TunnelImport.Result.Ok -> {
            render()
            // 처음 넣은 설정이면 자동 켜기가 켜졌다(1.0.2): 단추를 켤 때처럼 바로 켠다.
            if (io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.isOn(a)) Bg.launch("vpn-auto-import") { io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.onAppVisible(a.applicationContext, "config_added") }
            showMessage(a.getString(R.string.vpn_imported) + if (src == TunnelImport.Source.QR_IMAGE) "\n" + a.getString(R.string.vpn_delete_photo) else "")
            true
        }
        is TunnelImport.Result.Fail -> {
            val qr = src == TunnelImport.Source.QR_IMAGE || src == TunnelImport.Source.QR_CAMERA
            showMessage(if (qr && r.code == "parse") a.getString(R.string.vpn_qr_not_wg) else r.why, error = true)
            false
        }
    }

    /** 디버그 빌드 시험 가져오기(adb push 한 파일). 앱이 앞에 올 때 본다. */
    fun checkDebugImport() {
        Bg.launch("tunnel-debug-import", a.lifecycleScope) {
            val r = TunnelImport.debugImport(a) ?: return@launch
            withContext(Dispatchers.Main) {
                when (r) {
                    is TunnelImport.Result.Ok -> { render(); showMessage(a.getString(R.string.vpn_imported)) }
                    is TunnelImport.Result.Fail -> showMessage(r.why, error = true)
                }
            }
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(a)
            .setTitle(R.string.vpn_clear_title)
            .setMessage(R.string.vpn_clear_message)
            .setPositiveButton(R.string.vpn_clear) { _, _ ->
                // 지우기는 화면이 닫혀도 끝까지(앱 범위). 화면 갱신은 화면이 있을 때만.
                Bg.launch("tunnel-clear") {
                    EmbeddedTunnel.down(a, "config_cleared")
                    TunnelStore.clear(a)
                    AppLog.i("Tunnel", "config_cleared")
                    withContext(Dispatchers.Main) { if (!a.isDestroyed) { render(); showMessage(a.getString(R.string.vpn_cleared)) } }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .showPhrased()
            // 위험 동작은 빨강(1.0.2).
            .getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(a.getColor(R.color.error))
    }
}
