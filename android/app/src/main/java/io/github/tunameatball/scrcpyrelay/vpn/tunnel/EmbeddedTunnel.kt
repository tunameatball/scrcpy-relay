package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import android.content.Context
import android.net.VpnService
import android.os.SystemClock
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import io.github.tunameatball.scrcpyrelay.log.AppLog
import io.github.tunameatball.scrcpyrelay.log.Op
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 내장 WireGuard 설정 보관(0.3.0): Android Keystore 의 AES-GCM 키로 감싸 files/ 에 둔다(지금 것과 직전 것 하나).
 * 키는 기기 밖으로 나가지 않으므로 백업에서도 뺀다(backup_rules·data_extraction_rules). 원문·키는 로그에 남기지 않는다.
 */
object TunnelStore {
    private const val ALIAS = "redroid_wg_config"
    private const val CUR = "tunnel.conf.enc"
    private const val PREV = "tunnel.prev.enc"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        gen.init(android.security.keystore.KeyGenParameterSpec.Builder(ALIAS,
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return gen.generateKey()
    }

    private fun write(f: File, text: String) {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val body = c.doFinal(text.toByteArray(Charsets.UTF_8))
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.outputStream().use { o -> o.write(c.iv.size); o.write(c.iv); o.write(body) }
        // 바꿔 넣기에 실패하면 저장이 조용히 사라지지 않게 알린다(부른 곳이 실패를 보인다).
        if (!tmp.renameTo(f)) {
            tmp.delete()
            AppLog.w("Tunnel", "config_write_fail file=${f.name}")
            throw java.io.IOException("config_write_fail")
        }
    }

    private fun read(f: File): String? {
        if (!f.exists()) return null
        return runCatching {
            val b = f.readBytes()
            val ivLen = b[0].toInt()
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 1, ivLen)) }
            String(c.doFinal(b, 1 + ivLen, b.size - 1 - ivLen), Charsets.UTF_8)
        }.onFailure { AppLog.w("Tunnel", "config_read_fail err=${it.javaClass.simpleName}") }.getOrNull()
    }

    private fun file(ctx: Context, name: String) = File(ctx.filesDir, name)

    fun has(ctx: Context): Boolean = file(ctx, CUR).exists()

    fun load(ctx: Context): WgConf? = read(file(ctx, CUR))?.let { runCatching { WgConf.parse(it) }.getOrNull() }

    fun loadPrevious(ctx: Context): WgConf? = read(file(ctx, PREV))?.let { runCatching { WgConf.parse(it) }.getOrNull() }

    /** 앱 아이디 바꾸기(0.6.6): 이 앱의 키로 푼 원문(지금 것). 넘겨주기 provider 만 쓴다(파일·로그에 남기지 않는다). */
    fun loadText(ctx: Context): String? = read(file(ctx, CUR))

    /** 같은 일, 직전 것. */
    fun loadPreviousText(ctx: Context): String? = read(file(ctx, PREV))

    /** 앱 아이디 바꾸기(1.0.0): 옛 앱에서 받은 원문을 이 앱의 키로 감싸 둔다. 맞는 wg-quick 이 아니면 저장하지 않고 false. */
    fun importTexts(ctx: Context, cur: String, prev: String?): Boolean {
        if (runCatching { WgConf.parse(cur) }.isFailure) return false
        write(file(ctx, CUR), cur)
        if (prev != null && runCatching { WgConf.parse(prev) }.isSuccess) write(file(ctx, PREV), prev)
        return true
    }

    /** 새 설정을 저장한다. 지금 것은 직전 것으로 옮긴다(하나만). */
    fun save(ctx: Context, conf: WgConf) {
        read(file(ctx, CUR))?.let { write(file(ctx, PREV), it) }
        write(file(ctx, CUR), conf.toWgQuick())
        // VPN 자동 켜기는 저절로 켜지 않는다: 사용자가 설정 화면에서 켠다.
    }

    /** 직전 설정으로 되돌린다(지금 것과 자리를 바꾼다). 직전 것이 없으면 false. */
    fun restorePrevious(ctx: Context): Boolean {
        val prev = read(file(ctx, PREV)) ?: return false
        val cur = read(file(ctx, CUR))
        write(file(ctx, CUR), prev)
        if (cur != null) write(file(ctx, PREV), cur) else file(ctx, PREV).delete()
        return true
    }

    fun clear(ctx: Context) {
        file(ctx, CUR).delete(); file(ctx, PREV).delete()
        io.github.tunameatball.scrcpyrelay.vpn.VpnAuto.onConfigCleared(ctx)
    }
}

/**
 * 앱 안 WireGuard 터널(0.3.0): 공식 tunnel 라이브러리의 GoBackend. 앱 전용 분할 터널(IncludedApplications = 이 앱)이라
 * 다른 앱의 인터넷·DNS 는 그대로다. 막히는 호출(setState)은 배경 스레드에서 부른다. 켜기·끄기 순서는 [TunnelCore].
 */
@android.annotation.SuppressLint("StaticFieldLeak") // 앱 Context(applicationContext)만 쥔다.
object EmbeddedTunnel {
    private const val NAME = "redroid"
    @Volatile private var goBackend: GoBackend? = null
    @Volatile private var app: Context? = null
    /** 켠 뒤 핸드셰이크가 15초 안에 없었다(화면 상태 줄). */
    @Volatile var handshakeTimedOut = false; private set
    private val tunnel = object : Tunnel {
        override fun getName() = NAME
        override fun onStateChange(newState: Tunnel.State) {}
    }

    private val core = TunnelCore(
        backend = object : TunnelCore.Backend {
            override fun start() {
                val ctx = app ?: throw IllegalStateException("no_context")
                val conf = TunnelStore.load(ctx) ?: throw TunnelCore.ConfigUnreadable()
                try {
                    backend(ctx).setState(tunnel, Tunnel.State.UP, libraryConfig(ctx, conf))
                } catch (e: com.wireguard.android.backend.BackendException) {
                    throw TunnelCore.StartFailed(e.reason.name)
                }
            }
            override fun stop() { app?.let { backend(it).setState(tunnel, Tunnel.State.DOWN, null) } }
        },
        now = { SystemClock.elapsedRealtime() },
        log = { AppLog.i("Tunnel", it) },
    ).also { it.afterUp = { TunnelKeeper.onUpDone() } }

    private fun backend(ctx: Context): GoBackend = goBackend ?: synchronized(this) { goBackend ?: GoBackend(ctx.applicationContext).also { goBackend = it } }

    val isUp: Boolean get() = core.isUp
    /** 켜는 중(화면 상태 줄). */
    val turningOn: Boolean get() = core.turningOn
    /** 마지막 켜기 실패 까닭(화면 상태 줄). 설정을 못 풀면 [TunnelCore.CONFIG_UNREADABLE]. */
    val lastError: String? get() = core.lastError

    /** VPN 연결 동의(VpnService.prepare)를 아직 안 받았으면 그 화면 Intent, 받았으면 null. */
    fun consentIntent(ctx: Context): android.content.Intent? = VpnService.prepare(ctx)

    /** 라이브러리 Config: 우리 설정 + 이 앱만 지나가게(IncludedApplications). */
    fun libraryConfig(ctx: Context, conf: WgConf): Config {
        val text = conf.toWgQuick().replaceFirst("[Interface]\n", "[Interface]\nIncludedApplications = ${ctx.packageName}\n")
        return Config.parse(text.byteInputStream())
    }

    /** 켠다(동의가 있어야 한다). 켜졌으면 true. 첫 핸드셰이크까지 따로 잰다(`Tunnel handshake_ms=`). */
    fun up(ctx: Context, why: String): Boolean {
        app = ctx.applicationContext
        val wasUp = core.isUp
        val ok = core.up(why)
        if (ok && !wasUp) watchHandshake(ctx)
        return ok
    }

    fun down(ctx: Context, why: String) {
        app = ctx.applicationContext
        core.down(why)
    }

    /** 저장한 새 설정으로 다시 켠다(`Tunnel config_reapplied ms= result=`). */
    fun reapply(ctx: Context): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        down(ctx, "reapply")
        val ok = up(ctx, "reapply")
        AppLog.i("Tunnel", "config_reapplied ms=${SystemClock.elapsedRealtime() - t0} result=${if (ok) "ok" else "fail"}")
        return ok
    }

    /** (받은 바이트, 보낸 바이트, 마지막 핸드셰이크 epoch ms). 꺼져 있으면 null. */
    fun stats(ctx: Context): Triple<Long, Long, Long>? {
        if (!isUp) return null
        return runCatching {
            val s = backend(ctx).getStatistics(tunnel)
            val hs = s.peers().maxOfOrNull { s.peer(it)?.latestHandshakeEpochMillis ?: 0L } ?: 0L
            Triple(s.totalRx(), s.totalTx(), hs)
        }.getOrNull()
    }

    private fun watchHandshake(ctx: Context) {
        val t0 = SystemClock.elapsedRealtime()
        handshakeTimedOut = false
        io.github.tunameatball.scrcpyrelay.log.Bg.launch("tunnel-handshake") {
            while (isUp && SystemClock.elapsedRealtime() - t0 < 15_000) {
                val hs = stats(ctx)?.third ?: 0L
                if (hs > 0) { AppLog.i("Tunnel", "handshake_ms=${SystemClock.elapsedRealtime() - t0} result=ok"); return@launch }
                kotlinx.coroutines.delay(100)
            }
            if (isUp) { handshakeTimedOut = true; AppLog.w("Tunnel", "handshake_ms=${SystemClock.elapsedRealtime() - t0} result=timeout") }
        }
    }
}

/**
 * 수명 규칙([TunnelLifecycle])을 앱 전체에서 적용한다(0.3.0). 뒤로 = 바로 끄기, 홈 = 60초 뒤, 보는 중 = 둔다.
 * 켜기가 끝나면([onUpDone]) 그 사이에 온 뒤로 끝·홈을 다시 본다.
 */
@android.annotation.SuppressLint("StaticFieldLeak") // 앱 Context(applicationContext)만 쥔다.
object TunnelKeeper {
    private var state = TunnelLifecycle.State()
    /** 홈 60초 뒤 끄기(앱 범위). 다시 걸면 앞의 것은 거둔다. */
    @Volatile private var delayedDown: kotlinx.coroutines.Job? = null
    private var app: Context? = null

    fun init(ctx: Context) { app = ctx.applicationContext }

    @Synchronized fun on(event: TunnelLifecycle.Event) {
        val (action, next) = TunnelLifecycle.on(event, state)
        state = next
        apply(action, event.name.lowercase())
    }

    /** 켜기가 끝났을 때(켜기 스레드에서). 바로 끌 까닭이면 돌려준다(그 자리에서 끈다). */
    @Synchronized fun onUpDone(): String? {
        val (action, next) = TunnelLifecycle.on(TunnelLifecycle.Event.UP_DONE, state)
        state = next
        return when (action) {
            TunnelLifecycle.Action.DownNow -> { cancelDelayedDown(); "back_exit" }
            else -> { apply(action, "up_done"); null }
        }
    }

    private fun apply(action: TunnelLifecycle.Action, why: String) {
        when (action) {
            TunnelLifecycle.Action.DownNow -> { cancelDelayedDown(); downAsync(why) }
            // 켜는 중이어도 걸어 둔다: 60초 뒤 그때 켜져 있으면 끈다.
            is TunnelLifecycle.Action.DownAfter -> {
                cancelDelayedDown()
                delayedDown = io.github.tunameatball.scrcpyrelay.log.Bg.launch("tunnel-down-later") { kotlinx.coroutines.delay(action.ms); downAsync("background_60s") }
            }
            TunnelLifecycle.Action.CancelPendingDown -> cancelDelayedDown()
            TunnelLifecycle.Action.Up, TunnelLifecycle.Action.Keep -> {}
        }
    }

    private fun cancelDelayedDown() { delayedDown?.cancel(); delayedDown = null }

    private fun downAsync(why: String) {
        val ctx = app ?: return
        // 켜는 중이면 down 이 켜기를 기다렸다가 끈다(TunnelCore). 꺼져 있고 켜는 중도 아니면 할 일이 없다.
        if (!EmbeddedTunnel.isUp && !EmbeddedTunnel.turningOn) return
        io.github.tunameatball.scrcpyrelay.log.Bg.launch("tunnel-down") { EmbeddedTunnel.down(ctx, why) }
    }
}
