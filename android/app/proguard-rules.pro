# 배포 판 R8 규칙(0.3.1).
# 이름을 바꾸지 않는다: 로그의 err=<클래스 이름>(RelayUnavailable, UpdateTimeout, StartFailed 등)과 충돌 기록을 그대로 읽으려고.
# 덜어 내기(shrink)와 최적화만 한다.
-dontobfuscate

# 내장 WireGuard(tunnel 라이브러리는 규칙을 싣지 않는다): libwg-go 가 부르는 native 메서드와 VpnService 를 둔다.
-keep class com.wireguard.android.backend.GoBackend { native <methods>; *; }
-keep class com.wireguard.android.backend.GoBackend$VpnService { *; }
-keep class com.wireguard.android.util.SharedLibraryLoader { *; }

