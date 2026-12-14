package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import io.github.tunameatball.scrcpyrelay.quietly
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import io.github.tunameatball.scrcpyrelay.R
import io.github.tunameatball.scrcpyrelay.log.AppLog

/**
 * 내장 VPN 설정 가져오기(0.3.0): QR(카메라·앨범)·.conf 파일·붙여넣기. 카메라로 찍을 때만 카메라 권한을 묻는다.
 * 원문·키는 로그에 남기지 않는다. 성공하면 `Tunnel config_imported from= addr=`.
 */
object TunnelImport {
    enum class Source { QR_CAMERA, QR_IMAGE, FILE, PASTE, DEBUG_FILE }

    sealed class Result {
        data class Ok(val conf: WgConf) : Result()
        /** 화면에 보일 까닭(영어·한국어 리소스, 키 없음). */
        data class Fail(val why: String, val code: String) : Result()
    }

    /** 원문을 검사해 저장한다. */
    fun importText(ctx: Context, text: String, from: Source): Result {
        val conf = try { WgConf.parse(text) } catch (e: WgConf.Companion.ParseError) {
            AppLog.w("Tunnel", "config_import_fail from=${from.name.lowercase()} reason=parse")
            return Result.Fail(ctx.getString(R.string.vpn_import_parse, TunnelText.parseError(ctx, e)), "parse")
        }
        val errs = conf.validate()
        if (errs.isNotEmpty()) {
            AppLog.w("Tunnel", "config_import_fail from=${from.name.lowercase()} reason=invalid fields=${errs.keys.joinToString(",") { it.key }}")
            return Result.Fail(ctx.getString(R.string.vpn_import_invalid, errs.keys.joinToString(", ") { TunnelText.fieldName(ctx, it) }), "invalid")
        }
        try { TunnelStore.save(ctx, conf) } catch (e: Exception) {
            AppLog.w("Tunnel", "config_import_fail from=${from.name.lowercase()} reason=save err=${e.javaClass.simpleName}")
            return Result.Fail(ctx.getString(R.string.vpn_save_failed), "save")
        }
        AppLog.i("Tunnel", "config_imported from=${from.name.lowercase()} addr=${conf.addresses.joinToString(",")} psk=${conf.presharedKey != null} " +
            "allowed_n=${conf.allowedIps.size} all=${conf.routesEverything}")
        return Result.Ok(conf)
    }

    /** QR 인식(zxing-cpp, 기기 안). 카메라 분석기와 같은 설정. */
    fun reader() = zxingcpp.BarcodeReader(zxingcpp.BarcodeReader.Options(
        formats = setOf(zxingcpp.BarcodeReader.Format.QR_CODE), tryHarder = true, tryRotate = true, tryInvert = true, tryDownscale = true))

    /** 앨범 사진에서 QR 을 읽는다(긴 변 2000px 로 줄여서). 못 읽으면 null. */
    fun decodeQr(ctx: Context, uri: Uri): String? = runCatching {
        val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val long = maxOf(info.size.width, info.size.height)
            if (long > 2000) d.setTargetSampleSize((long + 1999) / 2000)
        }
        reader().read(bmp).firstOrNull()?.text
    }.getOrNull()

    /** 파일(.conf) 내용. 64KB 넘으면 설정이 아니다. */
    fun readText(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { s ->
            // readNBytes 는 API 33+ 라(minSdk 30, 0.5.0 lint 가 찾음) 64KB 까지 직접 읽는다.
            val out = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            while (true) {
                val n = s.read(chunk)
                if (n < 0) break
                out.write(chunk, 0, n)
                if (out.size() > 64 * 1024) return@use null
            }
            String(out.toByteArray(), Charsets.UTF_8)
        }
    }.getOrNull()

    /** 클립보드 글. 가져오기에 성공하면 [clearClipboard] 로 비운다(개인키가 남지 않게). */
    fun clipboardText(ctx: Context): String? {
        val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        return clip.getItemAt(0).coerceToText(ctx)?.toString()
    }

    fun clearClipboard(ctx: Context) {
        quietly { ctx.getSystemService(ClipboardManager::class.java)?.clearPrimaryClip() }
    }

    /** 공개키처럼 비밀이 아닌 값도 민감 표시를 붙여 복사한다(미리보기에 안 뜨게). 개인키는 복사하지 않는다. */
    fun copySensitive(ctx: Context, label: String, text: String) {
        val clip = android.content.ClipData.newPlainText(label, text)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = android.os.PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        ctx.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
    }

    /** 내보내기용 QR(검정·흰색). zxing-cpp 안드로이드 래퍼는 읽기만 있어 그리기는 zxing core 의 QRCodeWriter 를 쓴다. */
    fun encodeQr(text: String, size: Int): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2))
        val px = IntArray(size * size) { i -> if (m.get(i % size, i / size)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }

    /**
     * 시험용 가져오기(디버그 빌드만): adb 로 앱 전용 폴더 files/import.conf 에 올린 파일을 읽고 바로 지운다.
     * 원문이 터미널에 찍히지 않게 하려고(adb push). 릴리스 빌드는 이 길이 없다.
     */
    fun debugImport(ctx: Context): Result? {
        if (ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        val f = java.io.File(ctx.getExternalFilesDir(null), "import.conf")
        if (!f.exists()) return null
        val text = runCatching { f.readText() }.getOrNull()
        f.delete()
        return text?.let { importText(ctx, it, Source.DEBUG_FILE) }
    }
}

/** 화면 문구(영어·한국어 리소스). */
object TunnelText {
    fun fieldName(ctx: Context, f: WgConf.Field): String = when (f) {
        WgConf.Field.PRIVATE_KEY -> ctx.getString(R.string.vpn_field_private)
        WgConf.Field.ADDRESS -> ctx.getString(R.string.vpn_field_address)
        WgConf.Field.DNS -> "DNS"
        WgConf.Field.MTU -> "MTU"
        WgConf.Field.LISTEN_PORT -> "ListenPort"
        WgConf.Field.PEER_PUBLIC_KEY -> ctx.getString(R.string.vpn_field_peer_public)
        WgConf.Field.PRESHARED_KEY -> ctx.getString(R.string.vpn_field_psk)
        WgConf.Field.ENDPOINT -> ctx.getString(R.string.vpn_field_endpoint)
        WgConf.Field.ALLOWED_IPS -> "AllowedIPs"
        WgConf.Field.KEEPALIVE -> "PersistentKeepalive"
    }

    fun error(ctx: Context, e: WgConf.Error): String = when (e) {
        WgConf.Error.REQUIRED -> ctx.getString(R.string.vpn_err_required)
        WgConf.Error.KEY_FORMAT -> ctx.getString(R.string.vpn_err_key_format)
        WgConf.Error.CIDR -> ctx.getString(R.string.vpn_err_cidr)
        WgConf.Error.IP -> ctx.getString(R.string.vpn_err_ip)
        WgConf.Error.MTU_RANGE -> ctx.getString(R.string.vpn_err_mtu_range, WgConf.MTU_MIN, WgConf.MTU_MAX)
        WgConf.Error.PORT_RANGE -> ctx.getString(R.string.vpn_err_port_range)
        WgConf.Error.ENDPOINT -> ctx.getString(R.string.vpn_err_endpoint)
        WgConf.Error.KEEPALIVE_RANGE -> ctx.getString(R.string.vpn_err_keepalive_range)
    }

    /** 원문 꼴 오류(키·원문 없이 줄 번호와 까닭만). */
    fun parseError(ctx: Context, e: WgConf.Companion.ParseError): String = when (e.kind) {
        WgConf.Companion.Kind.TWO_PEERS -> ctx.getString(R.string.vpn_parse_two_peers, e.line)
        WgConf.Companion.Kind.UNKNOWN_SECTION -> ctx.getString(R.string.vpn_parse_unknown_section, e.line)
        WgConf.Companion.Kind.NOT_PAIR -> ctx.getString(R.string.vpn_parse_not_pair, e.line)
        WgConf.Companion.Kind.OUTSIDE_SECTION -> ctx.getString(R.string.vpn_parse_outside, e.line)
        WgConf.Companion.Kind.NO_INTERFACE -> ctx.getString(R.string.vpn_parse_no_interface)
        WgConf.Companion.Kind.NO_PEER -> ctx.getString(R.string.vpn_parse_no_peer)
        WgConf.Companion.Kind.NOT_NUMBER -> ctx.getString(R.string.vpn_parse_not_number, e.name)
    }
}
