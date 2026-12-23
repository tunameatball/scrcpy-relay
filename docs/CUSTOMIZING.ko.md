[English](CUSTOMIZING.md) | 한국어

# scrcpy-relay 고쳐 쓰기

이 코드를 자기 환경에 맞게 바꾸기 위한 지도입니다 — 사람에게도, 코딩 도우미에게도.
무엇이 어디에 있고 무엇을 함께 맞춰야 하는지 적은 것이지, 규칙 모음이 아닙니다.
경로는 저장소 뿌리 기준입니다. 아래의 `APP` 은
`android/app/src/main/java/io/github/tunameatball/scrcpyrelay` 를 뜻합니다.

## 조각들이 이어지는 방식

```
 android/app (viewer)  ──TCP 27200 control / UDP 27200 media───────┐
 web/ (browser)  ──HTTPS proxy → 27280 /ws, /ws/media──────────────┼─► relay/ (Go) ──adb──► device: scrcpy-server + android/ime
 web/ (browser)  ──UDP 27201 /wt (direct, not through the proxy)───┘
```

- **relay/** 가 기기를 맡습니다: adbd(`ADB_ADDR`)에 붙고, 넣어 둔 scrcpy-server 를 올리고, 함께 쓰는 세션
  하나(`internal/hub`)를 띄워 영상·소리를 모든 시청자에게 나눕니다. 시작점과 모든 환경 변수:
  `relay/main.go`. 입구와 시청자별 전송: `relay/internal/relay/`.
- **web/** 은 정적 TypeScript 클라이언트입니다. `npm run build` 가 `relay/webui/dist` 에 써 넣고, 중계기가
  그것을 바이너리에 넣어(`relay/webui/embed.go`) `HTTP_LISTEN` 에서 냅니다.
- **android/app** 은 폰 보기 앱입니다. 규약 코드: `APP/relay/`; scrcpy 조작 메시지: `APP/scrcpy/`;
  풀기·그리기: `APP/VideoDecoder.kt`, `APP/audio/`; 선택 WireGuard 터널: `APP/vpn/`.
- **android/ime**(RemoteIme)는 기기 안에서 돕니다. 중계기는 adb 로 그것과 이야기하고
  (`relay/internal/relay/imelink.go`, `ime.go`) 클라이언트의 글을 넘겨 줍니다.
- **protocol/** 은 통신 형식([`PROTOCOL.md`](../protocol/PROTOCOL.md) 영어, [`PROTOCOL.ko.md`](../protocol/PROTOCOL.ko.md) 한국어)을 적고, Go·
  TypeScript·Kotlin 시험이 모두 읽는 시험 벡터(`constants.json`, `vectors.json`, `web_vectors.json`, `ime_vectors.json`,
  `touch_hold_vectors.json`, `resync_vectors.json`, `phone_kbd_vectors.json`, `own_vectors.json`, `audio_pieces.bin`)를 둡니다. 한쪽이 상수를 바꾸면 다른 쪽 시험이 실패합니다.

## 이걸 하고 싶다 → 볼 곳

| 목표 | 어디 | 참고 |
|---|---|---|
| 앱 이름 / 런처 이름 바꾸기 | `android/app/src/main/res/values/strings.xml` (`app_name`), `android/ime/src/main/res/values/strings.xml` (`ime_name`), 그리고 `values-ko/strings.xml` 의 한국어 이름. 웹: `web/src/index.html` 의 `<title>` 과 `web/src/i18n.ts` 의 키 `title`(두 언어 모두) | 화면은 영어와 한국어입니다. 다른 언어는 `values-<lang>/` 에 넣으면 됩니다. |
| 안쪽 이름 `rv.` / `rv-ime` 바꾸기 | 웹: `web/src/main.ts` 의 localStorage 키 접두 `rv.`. 중계기 ↔ 입력기: 추상 소켓 이름 `rv-ime`(`relay/internal/relay/imelink.go`, 시험용 `relay/internal/fakeadb/redroid.go` 도, 그리고 `android/ime/.../ImeLink.kt`) | 저장된 상태와 규약의 이름이라 그대로 둡니다. 바꾸려면 양쪽을 함께 바꾸세요(`rv.` 접두를 바꾸면 브라우저에 저장된 설정도 잊습니다). |
| 아이콘 바꾸기 | 앱: `android/app/src/main/res/drawable/ic_launcher_bg.xml`, `ic_launcher_fg.xml`. 웹: `web/src/icons/` (`favicon.svg`; PNG 는 `CHROME=<chrome-headless-shell 경로> node web/scripts/icons.mjs` 가 만듦) | 이미지 빌드에 브라우저가 없어서 PNG 를 커밋해 둡니다. |
| 안드로이드 패키지 이름 바꾸기 | `android/app/build.gradle.kts` 와 `android/ime/build.gradle.kts` 의 `applicationId`/`namespace`, `src/*/java/` 아래 소스 폴더, `relay/internal/relay/ime.go` 의 입력기 컴포넌트 이름 `imeRemoteID` 와 `imeNonceID`(시험용 `relay/internal/fakeadb/redroid.go` 도), `tools/test/emu_session.sh` 의 `PKG` 기본값과 `ViewerActivity` 컴포넌트 이름 | 중계기는 컴포넌트 이름으로 입력기를 고릅니다. 이름이 다르면 한국어 입력이 말없이 키 주입으로 내려갑니다. |
| 기본 중계기 주소 넣어 두기 | `./gradlew assembleRelease -PdefaultRelayHost=relay.example.org [-PfallbackRelayIp=10.0.0.1]` → `APP/connect/Endpoints.kt` | 사용자는 앱 설정에서 여전히 바꿀 수 있습니다(IPv4 주소나 호스트 이름). 기본 포트는 `RelayProtocol.PORT`(27200). |
| VPN 없이 쓰기 | 다르게 빌드할 것은 없습니다: 앱의 WireGuard 터널(`APP/vpn/`)은 설정을 가져오고 자동 연결을 켰을 때만 씁니다 | 중계기는 앱 포트(27200 TCP/UDP)에도 웹 입구(27280)에도 인증이 없고, `Origin` 검사는 브라우저만 막습니다. 권장: LAN 이나 VPN 안에서만 쓰고(`ALLOW_CIDR` = 그 대역), 밖에서는 VPN 을 쓰세요. 그래도 웹 화면만 리버스 프록시 뒤에 둔다면 README 의 "보안" 을 보세요: 27200·27280·27201 을 방화벽으로 막아 27280 에는 프록시만 닿게 하고, WebTransport(UDP 27201)는 프록시를 거치지 않으며, `ALLOW_CIDR` 는 프록시의 주소를 봅니다. |
| 내장 WireGuard 터널을 아예 빼기 | `APP/vpn/`(와 `vpn/tunnel/`), 그것을 부르는 곳(`scrcpyrelay.vpn` 으로 grep), `android/app/build.gradle.kts` 의 `com.wireguard.android:tunnel`·zxing·CameraX 의존성, `CAMERA` 권한 | 컴파일 오류를 따라가며 꽤 정리해야 합니다. `vpn/VpnPath.kt` 와 `vpn/WgPath.kt` 는 남기거나 옮기세요: 닿기 확인은 터널 없이도 돕니다. |
| 누가 접속할 수 있는지 정하기 | `ALLOW_CIDR`(출발 네트워크, 모든 입구), `WEB_ORIGINS`(허용할 브라우저 `Origin`), `compose.yaml` / 환경 변수로 설정; 검사는 `relay/internal/relay/server.go`, `web.go`, `wt.go` | 둘 다 기본은 비어 있습니다: 빈 `ALLOW_CIDR` 는 모든 연결을 거절하고(루프백에서 온 HEALTH 요청에만 답함), 빈 `WEB_ORIGINS` 는 모든 브라우저를 거절합니다. 예: LAN 만 `ALLOW_CIDR=192.168.0.0/16`; VPN 만 `ALLOW_CIDR=10.0.0.0/24`(처음부터 염두에 둔 구성). 리버스 프록시 뒤에서는 `ALLOW_CIDR` 가 웹 입구에서 프록시의 주소를 봅니다(`X-Forwarded-For` 는 믿지 않음). UDP·WebTransport 미디어는 조작 채널에서 나눠 주는 세션별 토큰이 필요합니다(`media_udp.go`, `wt.go`). 이 토큰은 미디어를 조작 세션에 묶을 뿐 로그인이 아닙니다. |
| 화질·fps·크기 바꾸기 | 기본 비트레이트: `VIDEO_BIT_RATE_KBPS`(Redroid 의 인코더는 무시합니다). 비트레이트 범위: `relay/internal/proto/settings.go`(2000~25000). 서버 명령: `relay/internal/scrcpy/scrcpy.go` 의 `startTemplate`. H.264 와 H.265: `VIDEO_CODEC`·`VIDEO_ENCODER_H265`, 규칙은 `relay/internal/hub/h265.go`. 허용 fps·크기 값: `relay/internal/proto/params.go`(`MaxFps` 30/60, `MaxSize` 0/1280/960) | 새 값은 클라이언트도 내놓아야 하고(비트레이트: `web/src/own.ts` 의 `RATES` 와 `web/src/index.html` 의 단추, `APP/OwnSettings.kt`. fps: `web/src/index.html`, `APP/ViewerSettingsSheet.kt`) `Validate()` 도 받아야 합니다. 가장 높은 비트레이트를 올리면 `PACE_MBPS`(UDP 는 영상의 약 1.27배를 보냅니다)와 `relay/internal/hub/hub.go` 의 `gopMaxBytes` 도 함께 보세요. `relay/internal/scrcpy/scrcpy_test.go` 의 scrcpy 시험이 명령을 글자 그대로 확인합니다. |
| 소리 형식이나 기본값 바꾸기 | 인코더: `relay/internal/audioenc/`(FLAC, Opus, cgo; `noaudioenc` 빌드 태그로 끔). 시청자별 선택: `relay/internal/hub/`. 기본값: `web/src/main.ts`(`"opus"`), `APP/audio/AudioCodecDefault.kt` | 기기는 늘 raw PCM(48 kHz 스테레오)으로 잡습니다. 중계기는 누군가 쓰는 동안만 형식별로 부호화합니다. |
| 화면 키보드 / 입력기 동작 바꾸기 | 중계기 쪽: `relay/internal/relay/ime.go`(AOSP LatinIME 켜기·끄기, `STATE_DIR/ime` 에 기억), `imelink.go`. 기기 쪽: `android/ime/src/main/java/.../ime/RemoteIme.kt`. 클라이언트: `web/src/input/`, `APP/input/` | 메시지 형식은 `protocol/PROTOCOL.ko.md`("원격 입력기")와 `protocol/ime_vectors.json` 에 있습니다. |
| 터치 시작 붙잡기(세 손가락 메뉴) 바꾸기 | 앱: `APP/TouchRouter.kt` 의 `HOLD_MS`(상태 기계 `APP/TouchHold.kt`). 웹: `web/src/main.ts` 의 `HOLD_MS`(상태 기계 `web/src/input/touchhold.ts`). 공용 장면: `protocol/touch_hold_vectors.json` | 세 손가락 두 번 탭(메뉴 제스처)이 기기에 아무것도 보내지 않도록 터치마다 처음 60ms 를 붙잡아 둡니다. 나중에 CANCEL 을 보내는 것으로는 모자랍니다: 어떤 UI 툴킷(예: Unity uGUI)은 그것을 손 뗌으로 다뤄 손가락 아래 단추를 누릅니다. 한 손가락 터치의 시작이 최대 60ms 늦습니다. `0` 이면 붙잡지 않습니다. 마우스와 펜 입력은 붙잡지 않습니다. 사용자가 실행 중에 메뉴 제스처를 끌 수도 있습니다(설정 "세 손가락 메뉴": 앱 `APP/TripleMenuPref.kt`, 웹 localStorage `rv.triple_menu`). 끄면 아무것도 붙잡지 않고 세 손가락 탭도 기기로 가며, 메뉴는 뒤로 가기(앱)나 오른쪽 가장자리 밀기(웹)로 엽니다. |
| 다시 맞추기(GOP 다시 보내기) 고치기·끄기 | 중계기 `RESYNC=off` 로 끕니다. 판단: `relay/internal/hub/resync.go` 의 `DecideResync`(상수는 `protocol/constants.json` 의 `resync`). 그리기 규칙: `APP/CatchUpRender.kt`, `web/src/resync.ts`. 공용 장면: `protocol/resync_vectors.json` | 세션 중간에 끊기면 중계기는 따라잡기가 다음 키프레임보다 먼저 끝날 때만 기억해 둔 GOP 를 그 시청자에게 다시 보냅니다(PROTOCOL "다시 맞추기"). 상수는 `constants.json` 과 세 구현을 함께 바꾸세요. 공용 표가 양쪽을 시험합니다. 키프레임 요청을 따르거나 키 간격이 짧은 인코더의 기기라면 다시 맞추기의 쓸모가 줄어듭니다. |
| 늦게 붙을 때 무엇을 그릴지 고치기 | `APP/stats/GopCatchup.kt`(붙든 출력은 `APP/stats/CatchupOutputs.kt`), `web/src/catchup.ts`. 공용 시험 값: `protocol/catchup_vectors.json` | 시청자는 첫 키프레임을 그린 뒤, 기억해 둔 GOP 의 나머지는 실시간에 닿을 때까지(최대 5초) 그리지 않고 디코드만 하고, 화면이 멈춰 있으면 80ms 뒤에 가장 새 프레임을 그립니다(PROTOCOL "늦게 붙기 따라잡기"). 두 구현과 시험 값을 함께 바꾸세요. |
| 웹의 선명하게 키우기를 다듬거나 빼기 | 켜고 끄는 판단: `web/src/hq.ts`(`HQ`). 셰이더: `web/src/upscale.ts`. 기본값: `web/src/main.ts` 의 `hqPref` | PC 모습에서만 돕니다. 워커의 WebGL2 가 필요하고, 없으면 2D 캔버스 그대로입니다. |
| scrcpy-server 올리기 | `relay/scripts/fetch-scrcpy-server.sh`(`VERSION`, `SHA256`), `relay/internal/scrcpy/scrcpy.go`(`scrcpyVersion`, `JarSHA`, `//go:embed` 파일 이름, `startTemplate` 옵션, `encoder.go` 가 읽는 `list_encoders` 출력, 기기 위 경로 `/data/local/tmp/scrcpy-server-v5.jar`), `APP/scrcpy/ScrcpyServer.kt`(`VERSION`). 버전은 `README.md`, `NOTICE`, `protocol/PROTOCOL.md` 에도 적혀 있습니다 | SHA-256 은 공식 릴리스에서 가져오세요. 중계기는 실행 중에도 `JarSHA` 를 다시 확인하고, 다르면 서버를 띄우지 않습니다. 시험한 것은 5.0.1 뿐입니다. 서버 옵션과 조작·스트림 형식을 scrcpy 릴리스 노트와 다시 맞춰 보세요 — 중계기는 서버 스트림을 직접 읽고(설정 묶기·GOP 캐시·키프레임 판정: PROTOCOL "Hub"), 웹·앱은 조작 메시지를 바이트 단위로 만듭니다(`web/src/coords.ts`, `APP/scrcpy/Control.kt`). |
| 중계기 규약에 칸 더하기 | Go: `relay/internal/proto/`; TypeScript: `web/src/proto.ts`; Kotlin: `APP/relay/RelayProtocol.kt`(입력기: `android/ime/.../Wire.kt`); 벡터: `protocol/*.json`; 문서: `protocol/PROTOCOL.md` 와 `protocol/PROTOCOL.ko.md` | 세 구현과 벡터를 함께 고치세요. 쪽마다 상수·벡터 시험이 있습니다(`*/constants_test.go`, `web/test/protocol.test.ts`, `ProtocolConstantsTest.kt`). 옛 클라이언트가 계속 돌도록 칸 순서를 바꾸지 말고 끝에 더하세요. |
| Redroid 대신 다른 기기 쓰기 | `ADB_ADDR=<device>:5555`(기기의 TCP adb), 저절로 고른 것이 맞지 않을 때만 `VIDEO_ENCODER=<encoder>`; 코드: `relay/internal/scrcpy/encoder.go` | 기기가 허용을 물으면 기기 화면에서 중계기를 허용하세요(README "보통 안드로이드 기기에 쓰기", 코드: `relay/internal/adb/auth.go`). `adb tcpip` 은 암호화되지 않으니 믿는 네트워크나 VPN 안에서만 쓰세요. `OMX.redroid.h264.encoder` 가 없으면 중계기는 기기의 기본 인코더를 쓰고, 키프레임을 2.5초마다 둡니다(`VIDEO_KEY_INTERVAL_S`). RemoteIme 는 Android 11 이상 어느 기기에나 깔 수 있습니다. |
| 진단 로그 저장 켜기 | 중계기 `LOG_UPLOAD=1`; 앱은 설정의 스위치도 켜야 함; 코드: `relay/internal/logup/`, `relay/internal/relay/web_log.go`, `APP/log/LogSync.kt` | 로그는 기기 안 `/data/local/tmp/viewer-logs` 에 저장됩니다. 기본은 꺼짐입니다. 브라우저 화면은 로그 묶음을 늘 보내고(스위치 없음), 앱은 스위치가 켜져 있을 때만 올리며, 꺼져 있는 동안 앱은 네트워크 경로 점검도 하지 않습니다. |
| 포트 바꾸기 | `LISTEN`, `HTTP_LISTEN`, `WT_LISTEN`(중계기 환경 변수), `compose.yaml` 의 공개 포트, 앱 기본 포트 `RelayProtocol.PORT` | 앱은 TCP 와 UDP 에 같은 포트를 씁니다. 중계기는 자기 UDP 포트(OK `udpPort`)와 WT 포트(W_OK `wt.url`)를 알려 주므로, 27200/udp 와 27201/udp 는 `LISTEN`/`WT_LISTEN` 과 같은 호스트 포트 번호로 여세요. |

## 빌드와 시험

```bash
relay/scripts/fetch-scrcpy-server.sh                       # go build/test 전에 꼭 필요
(cd web && npm ci && npm run typecheck && npm test && npm run build)
(cd relay && go vet -tags nolibopusfile ./... && go test -tags nolibopusfile ./...)  # libFLAC/libopus 필요
#   libFLAC/libopus 가 없으면: 대신 -tags noaudioenc (raw 소리만), go vet/test/build 모두 같음
(cd android && ./gradlew testDebugUnitTest assembleDebug)
docker build -f relay/Dockerfile --target test .            # go vet 과 go test -race 를 돌리는 유일한 빌드
```

필요한 것: Go 1.27 이상, Node(이미지는 node 26), JDK 17 과 Android SDK.
