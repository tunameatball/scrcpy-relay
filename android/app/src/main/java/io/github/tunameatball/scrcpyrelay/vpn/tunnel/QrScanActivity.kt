package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.TorchState
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.core.Camera
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import io.github.tunameatball.scrcpyrelay.R
import io.github.tunameatball.scrcpyrelay.log.AppLog
import java.util.concurrent.Executors

/**
 * QR 로 찍기(0.3.0): CameraX ProcessCameraProvider 로 미리보기(PreviewView)·분석을 화면 수명에 묶고, 인식은 zxing-cpp 로
 * 기기 안에서만 한다. 외부로 보내는 구성 요소가 없다. (CameraController 는 녹화 모듈을 끌고 와 쓰지 않는다: build.gradle.kts)
 * 미리보기에 키가 담긴 QR 이 보이므로 FLAG_SECURE·최근 앱 미리보기 끔. 화면을 떠나면 카메라를 놓고 닫는다(cancelled).
 * 읽은 글은 [Holder] 로 메모리에서만 넘긴다(Intent 에 싣지 않는다). 로그는 `Tunnel qr_scan source=camera result= ms=` 만.
 */
class QrScanActivity : ComponentActivity() {
    private val exec = Executors.newSingleThreadExecutor()
    private var camera: Camera? = null
    private val reader = TunnelImport.reader()
    private val t0 = SystemClock.elapsedRealtime()
    @Volatile private var done = false
    private var lastNotWgAt = 0L
    private var torchOn = false
    private lateinit var hint: TextView

    /** 찍은 설정 원문을 한 번만 넘긴다. */
    object Holder {
        @Volatile private var text: String? = null
        fun put(t: String) { text = t }
        fun take(): String? = text.also { text = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SecureScreen.set(this, true)
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)

        val preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        val root = FrameLayout(this)
        root.addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(GuideView(this), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        hint = label(getString(R.string.vpn_scan_hint), 16f).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setBackgroundColor(getColor(R.color.chip))
        }
        root.addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setBackgroundColor(getColor(R.color.chip)) }
        val torch = button(getString(R.string.vpn_scan_torch_on)) { camera?.cameraControl?.enableTorch(!torchOn) }.apply { visibility = View.GONE }
        bar.addView(torch)
        bar.addView(button(getString(R.string.cancel)) { finishScan("cancelled") })
        root.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        // 상태 막대·내비게이션 막대만큼 안내·단추를 띄운다(edge-to-edge).
        root.setOnApplyWindowInsetsListener { _, insets ->
            val b = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            hint.setPadding(dp(16), b.top + dp(10), dp(16), dp(10)); bar.setPadding(b.left, dp(4), b.right, b.bottom + dp(4)); insets
        }
        setContentView(root)
        AppLog.i("Tunnel", "qr_scan_open source=camera")

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = runCatching { future.get() }.getOrNull() ?: return@addListener finishScan("no_camera")
            val sel = ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build()
            val p = Preview.Builder().setResolutionSelector(sel).build().also { it.surfaceProvider = preview.surfaceProvider }
            val analysis = ImageAnalysis.Builder().setResolutionSelector(sel)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                .also { it.setAnalyzer(exec) { img -> analyze(img) } }
            val which = when {
                provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) -> CameraSelector.DEFAULT_BACK_CAMERA
                provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) -> CameraSelector.DEFAULT_FRONT_CAMERA
                else -> return@addListener finishScan("no_camera")
            }
            // 화면 수명에 묶는다: 멈추면(onStop) 카메라를 놓는다.
            val cam = runCatching { provider.unbindAll(); provider.bindToLifecycle(this, which, p, analysis) }
                .onFailure { AppLog.w("Tunnel", "qr_scan_camera_fail err=${it.javaClass.simpleName}") }.getOrNull()
                ?: return@addListener finishScan("no_camera")
            camera = cam
            cam.cameraInfo.torchState.observe(this) { st ->
                torchOn = st == TorchState.ON
                torch.text = getString(if (torchOn) R.string.vpn_scan_torch_off else R.string.vpn_scan_torch_on)
            }
            if (cam.cameraInfo.hasFlashUnit()) torch.visibility = View.VISIBLE
        }, mainExecutor)
    }

    private fun analyze(img: ImageProxy) {
        try {
            if (done) return
            val text = decode(img) ?: return
            if (!looksLikeWg(text)) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastNotWgAt > 3000) {
                    lastNotWgAt = now
                    AppLog.i("Tunnel", "qr_scan source=camera result=not_wg ms=${now - t0}")
                    runOnUiThread { hint.text = getString(R.string.vpn_scan_not_wg); hint.setTextColor(getColor(R.color.danger)) }
                }
                return
            }
            done = true
            Holder.put(text)
            runOnUiThread {
                hint.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                finishScan("ok")
            }
        } finally { img.close() }
    }

    /** 가운데 네모(짧은 변의 80%)만 읽는다. */
    private fun decode(img: ImageProxy): String? {
        val side = (minOf(img.width, img.height) * 0.8).toInt()
        val left = (img.width - side) / 2; val top = (img.height - side) / 2
        img.setCropRect(Rect(left, top, left + side, top + side))
        return runCatching { reader.read(img).firstOrNull()?.text }.getOrNull()
    }

    private fun looksLikeWg(text: String): Boolean = runCatching { WgConf.parse(text); true }.getOrDefault(false)

    private fun finishScan(result: String) {
        if (isFinishing) return
        AppLog.i("Tunnel", "qr_scan source=camera result=$result ms=${SystemClock.elapsedRealtime() - t0}")
        setResult(if (result == "ok") RESULT_OK else RESULT_CANCELED)
        finish()
    }

    /** 다른 화면으로 가면(홈·최근 앱) 카메라를 놓고 닫는다. */
    override fun onStop() {
        super.onStop()
        if (!isFinishing) finishScan("cancelled")
    }

    override fun onDestroy() {
        exec.shutdown()
        super.onDestroy()
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun label(s: String, sp: Float) = TextView(this).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, sp); setTextColor(getColor(R.color.tile_text)); gravity = Gravity.CENTER
        phraseBreaks()
    }

    private fun button(s: String, onClick: () -> Unit) = label(s, 16f).apply {
        minHeight = dp(56); minWidth = dp(120); setPadding(dp(20), 0, dp(20), 0)
        val tv = TypedValue(); theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true); setBackgroundResource(tv.resourceId)
        setOnClickListener { onClick() }
    }

    /** 가운데 네모 가이드. */
    private class GuideView(ctx: Context) : View(ctx) {
        private val dim = Paint().apply { color = 0x88000000.toInt() }
        private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 3 * ctx.resources.displayMetrics.density }
        private val r = RectF()
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        override fun onDraw(c: Canvas) {
            val side = minOf(width, height) * 0.7f
            r.set((width - side) / 2, (height - side) / 2, (width + side) / 2, (height + side) / 2)
            c.drawRect(0f, 0f, width.toFloat(), r.top, dim); c.drawRect(0f, r.bottom, width.toFloat(), height.toFloat(), dim)
            c.drawRect(0f, r.top, r.left, r.bottom, dim); c.drawRect(r.right, r.top, width.toFloat(), r.bottom, dim)
            val rad = 12 * resources.displayMetrics.density
            c.drawRoundRect(r, rad, rad, edge)
        }
    }
}
