package android.util

/** 단위 시험용 Log: android.jar 의 빈 껍데기 대신 쓰인 줄을 모은다(로그에 값이 새지 않는지 보려고). */
object Log {
    val lines = mutableListOf<String>()

    @JvmStatic fun i(@Suppress("UNUSED_PARAMETER") tag: String?, msg: String): Int { lines += msg; return 0 }
    @JvmStatic fun w(@Suppress("UNUSED_PARAMETER") tag: String?, msg: String): Int { lines += msg; return 0 }
}
