// APK 서명 설정(app·ime 공용). 키는 저장소에 넣지 않는다.
//
// 다음 중 하나로 준다(앞이 이긴다):
//   1) 환경 변수: SCRCPY_RELAY_KEYSTORE(파일 경로), SCRCPY_RELAY_KEYSTORE_PASSWORD, SCRCPY_RELAY_KEY_ALIAS, SCRCPY_RELAY_KEY_PASSWORD
//   2) android/signing/keystore.properties(.gitignore 됨): storeFile(android/ 기준 경로), storePassword, keyAlias, keyPassword
// 둘 다 없으면 debug 는 안드로이드 기본 디버그 키로, release 는 서명 없이 만든다. 만드는 법은 README 의 "Signing".
import java.util.Properties

val signingFile = rootProject.file("signing/keystore.properties")
val fileProps = Properties().apply { if (signingFile.exists()) signingFile.inputStream().use { load(it) } }
fun pick(env: String, key: String): String? = System.getenv(env)?.takeIf { it.isNotBlank() } ?: fileProps.getProperty(key)

val storePath = pick("SCRCPY_RELAY_KEYSTORE", "storeFile")
extra["relaySigning"] = if (storePath == null) null else mapOf(
    "storeFile" to rootProject.file(storePath).also { if (!it.exists()) throw GradleException("signing key not found: ${it.path}") },
    "storePassword" to (pick("SCRCPY_RELAY_KEYSTORE_PASSWORD", "storePassword") ?: throw GradleException("storePassword missing")),
    "keyAlias" to (pick("SCRCPY_RELAY_KEY_ALIAS", "keyAlias") ?: throw GradleException("keyAlias missing")),
    "keyPassword" to (pick("SCRCPY_RELAY_KEY_PASSWORD", "keyPassword") ?: throw GradleException("keyPassword missing")),
)
