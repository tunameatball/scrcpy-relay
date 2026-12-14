package io.github.tunameatball.scrcpyrelay.vpn.tunnel

import java.util.concurrent.atomic.AtomicLong

/**
 * 내장 터널 켜기·끄기의 순서(0.3.0). 안드로이드 없이 시험한다(TunnelCoreTest, 가짜 backend).
 * - up·down 은 한 자물쇠로 줄 세운다: 켜는 중에 온 끄기는 켜기가 끝난 뒤 바로 돈다(`why=pending_after_up req=`).
 * - 거의 같이 온 두 번째 up 은 첫 시도를 기다려 그 결과를 그대로 쓴다(setState(UP) 을 두 번 부르지 않는다).
 * - 켜기가 끝나면 [afterUp] 으로 수명 규칙을 다시 본다(켜는 동안 뒤로 끝·홈이 왔을 수 있다).
 * 로그 줄은 예전 그대로: `up ms= result= why=`, `down ms= result= why=`.
 */
class TunnelCore(
    private val backend: Backend,
    private val now: () -> Long,
    private val log: (String) -> Unit,
) {
    interface Backend {
        /** 켠다. 설정을 못 읽으면 [ConfigUnreadable], 그 밖의 실패는 다른 예외. */
        fun start()
        fun stop()
    }

    /** 저장한 설정을 풀지 못했다(Keystore 키를 잃음 등). 화면은 "다시 가져와 주세요". */
    class ConfigUnreadable : Exception("config_unreadable")

    /** backend 가 까닭을 enum 이름으로 준 실패(예: VPN_NOT_AUTHORIZED). 화면·로그에는 그 이름만 낸다(설정 글은 넣지 않는다). */
    class StartFailed(val reason: String) : Exception(reason)

    private val lock = Any()
    /** 끝난 켜기 시도 수. 들어올 때보다 늘었으면 기다리는 동안 다른 호출이 시도한 것이다. */
    private val finished = AtomicLong()
    @Volatile private var lastOk = false

    @Volatile var isUp = false; private set
    @Volatile var turningOn = false; private set
    @Volatile var lastError: String? = null; private set

    /** 켜기가 끝난 뒤 부른다. 바로 끌 까닭을 돌려주면 끈다(null 이면 둔다). */
    @Volatile var afterUp: () -> String? = { null }

    fun up(why: String): Boolean {
        val seen = finished.get()
        synchronized(lock) {
            if (isUp) return true
            // 기다리는 동안 다른 호출의 켜기가 끝났다: 그 결과를 쓴다(다시 시도하지 않는다).
            if (finished.get() != seen) return lastOk
            turningOn = true
            val t0 = now()
            try {
                backend.start()
                isUp = true; lastOk = true; lastError = null
                log("up ms=${now() - t0} result=ok why=$why")
            } catch (t: Throwable) {
                lastOk = false
                lastError = when (t) {
                    is ConfigUnreadable -> CONFIG_UNREADABLE
                    is StartFailed -> "${t.javaClass.simpleName}:${t.reason}"
                    else -> t.javaClass.simpleName
                }
                log("up ms=${now() - t0} result=${if (t is ConfigUnreadable) "fail" else io.github.tunameatball.scrcpyrelay.log.Op.resultOf(t)} err=$lastError why=$why")
                return false
            } finally {
                turningOn = false
                finished.incrementAndGet()
            }
            afterUp()?.let { req -> stopLocked("pending_after_up req=$req") }
            return isUp
        }
    }

    /** 끈다. 켜는 중이면 켜기가 끝날 때까지 기다렸다가 끈다. */
    fun down(why: String) {
        val wasTurningOn = turningOn
        synchronized(lock) {
            if (!isUp) return
            stopLocked(if (wasTurningOn) "pending_after_up req=$why" else why)
        }
    }

    private fun stopLocked(why: String) {
        val t0 = now()
        val r = runCatching { backend.stop() }
        isUp = false
        log("down ms=${now() - t0} result=${if (r.isSuccess) "ok" else io.github.tunameatball.scrcpyrelay.log.Op.resultOf(r.exceptionOrNull())} why=$why")
    }

    companion object {
        const val CONFIG_UNREADABLE = "config_unreadable"
    }
}
