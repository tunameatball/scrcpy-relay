[English](README.md) | 한국어

# scrcpy-relay

공식 **scrcpy 서버** 위에 만든, 안드로이드 시스템(주로 집 서버에서 도는 [Redroid](https://github.com/remote-android/redroid-doc))에
폰 앱과 브라우저로 원격 접속하는 셀프 호스팅 도구입니다.

작은 Go 중계기가 기기에서 scrcpy 세션 하나를 띄우고, 이를 여러 시청자에게 나눠 보냅니다:
안드로이드 보기 앱, 브라우저 화면, 그리고 기기 안에서 도는 한국어 입력기.

> **참고용, 있는 그대로.** 개인 프로젝트를 "이렇게 만들어 봤다, 쓸모 있는 것은 가져가라"는 뜻으로 공개합니다.
> 지원·로드맵이 없고, 여러분의 환경에서 동작한다는 보장도 없습니다.
> 이슈와 PR 에 답하지 못할 수 있습니다. 쓰는 책임은 쓰는 사람에게 있습니다.
>
> **비공식 프로젝트.** scrcpy·Genymobile 과 관계가 없고, 그쪽의 보증을 받지도 않았습니다.
> 고치지 않은 scrcpy 서버(Apache-2.0)를 쓰며, 빌드할 때 공식 릴리스에서 받습니다.

## 무엇인가

```
                    VPN (WireGuard etc.)                         Docker host
 ┌──────────────┐                        ┌──────────────────────────────────────────────────┐
 │ Android app  │── TCP 27200 (control) ─┤                                                  │
 │ android/app  │── UDP 27200 (media,  ──┤   relay (Go, relay/)          Redroid             │
 │              │   FEC + NACK)          │   ┌───────────────┐  adb  ┌──────────────────┐   │
 └──────────────┘                        │   │ hub: one      │◄─────►│ scrcpy-server    │   │
 ┌──────────────┐  HTTPS (reverse proxy) │   │ shared scrcpy │       │ (official 5.0.1) │   │
 │ Browser      │── /ws  (control)  ─────┤   │ session       │       │                  │   │
 │ web/         │── /ws/media (WebSocket)┤   │ per-viewer    │  adb  │ RemoteIme        │   │
 │ (WebCodecs)  │── /wt (WebTransport, ──┤   │ queues, audio │◄─────►│ android/ime      │   │
 └──────────────┘   UDP 27201 datagrams) │   │ encoders      │       └──────────────────┘   │
                                         │   └───────────────┘                              │
                                         └──────────────────────────────────────────────────┘
```

| 폴더 | 내용 |
|---|---|
| `relay/` | Go 중계기. adb 로 기기와 이야기하고, scrcpy-server 를 올려 띄우고, 스트림을 나누고, 웹 화면을 냅니다(바이너리에 넣어 둠). |
| `web/` | 브라우저 화면(TypeScript, 실행 의존성 없음): WebCodecs 영상, AudioWorklet 소리, 키보드·터치 입력. `relay/webui/dist` 로 빌드됩니다. |
| `android/app` | 안드로이드 보기 앱(Kotlin, Android 11 이상, arm64). 내장 WireGuard 터널은 선택. |
| `android/ime` | 기기 안에 까는 입력기. 클라이언트가 보낸 확정·조합 중인 글을 받아, 앱 안에서 한글 조합이 되게 합니다. |
| `protocol/` | 통신 규약(`PROTOCOL.md`, 영어·한국어 — 한국어는 [`PROTOCOL.ko.md`](protocol/PROTOCOL.ko.md))과 Go·Kotlin·TypeScript 시험이 함께 쓰는 시험 벡터. |
| `tools/test/` | 실제 중계기에 대고 시험하는 작은 프로브. |

## 다른 scrcpy 화면과 다른 점

1. **기기 세션 하나, 시청자 여럿, 시청자마다 소리 형식.** 중계기는 scrcpy 서버 하나(영상 + raw 소리)를
   돌려 나눠 보냅니다. 시청자마다 대기열이 따로 있고(느린 시청자는 다른 시청자를 막지 않고 다음 키프레임으로
   건너뜁니다), 늦게 붙은 시청자는 지금 GOP 를 먼저 받으며, 시청자마다 raw PCM·FLAC·Opus 를 고릅니다 —
   중계기는 누군가 그 형식을 원할 때만 형식별로 부호화합니다.
2. **손실을 되살리는 비신뢰 전송.** 안드로이드 앱은 Reed-Solomon FEC 와 NACK 다시 보내기가 붙은 UDP 로
   미디어를 받습니다. 브라우저는 같은 패킷 형식의 WebTransport 데이터그램을 쓰고,
   UDP 가 막히면 저절로 WebSocket 으로 내려갑니다.
3. **기기 안의 입력기.** `android/ime`(RemoteIme)를 Redroid 에 깝니다. 폰이나 PC 키보드로 친 글은 —
   조합 중인 한글까지 — 키 이벤트 주입이 아니라 `InputConnection` 으로 넣으므로, 입력칸(켜진 입력기가 없으면
   닫히는 Unity 입력칸 포함)이 실제 폰에서처럼 움직입니다.

## 빠른 시작 (Docker Compose)

필요한 것: Redroid 를 돌릴 수 있는 리눅스 호스트(binder 지원, Redroid 문서 참고), Compose 가 되는 Docker.

```bash
git clone https://github.com/tunameatball/scrcpy-relay.git
cd scrcpy-relay
docker compose up -d --build
```

[`compose.yaml`](compose.yaml) 이 공식 `redroid/redroid` 이미지와 중계기를 띄웁니다. 중계기 이미지를 빌드할 때
scrcpy GitHub 릴리스에서 `scrcpy-server-v5.0.1` 을 받고, 바이너리에 넣기 전에 SHA-256 을 확인합니다.

기본으로 포트는 모든 인터페이스에 열고(`BIND_ADDR`, 기본 `0.0.0.0`), 누가 접속할 수 있는지는 `ALLOW_CIDR` 만으로
정합니다. `compose.yaml` 은 `ALLOW_CIDR` 와 `WEB_ORIGINS` 를 비워 둡니다(주석으로 예시가 있음).
**`ALLOW_CIDR` 가 없으면 아무것도 접속할 수 없으니**, 둘 다 예를 들어 `compose.yaml` 옆의 `.env` 파일에 적으세요:

```dotenv
ALLOW_CIDR=10.0.0.0/24
WEB_ORIGINS=https://relay.example.com
# 선택: 포트를 인터페이스 하나에만 열기(예: VPN 주소)
# BIND_ADDR=10.0.0.1
```

- **브라우저:** `HTTP_LISTEN`(포트 27280)으로 넘겨 주는 HTTPS 리버스 프록시를 거쳐 웹 화면을 엽니다.
  WebSocket 업그레이드도 넘겨야 합니다. WebCodecs 는 보안 컨텍스트가 필요해서, 평범한 `http://` 는 `localhost` 에서만 됩니다.
  개발은 Chromium 계열 브라우저로 했습니다.
- **안드로이드 앱:** 빌드해서(아래) 설치하고, 설정에 `<host>:27200` 을 적습니다.
- **한국어 입력:** `android/ime` 를 빌드해 adb 로 Redroid 컨테이너에 설치합니다
  (예: `adb connect <redroid-container-ip>:5555 && adb install android/ime/build/outputs/apk/debug/ime-debug.apk`). 클라이언트가 키보드를 열면
  중계기가 켭니다.

### 설정 (중계기 환경 변수)

| 변수 | 기본값 | 뜻 |
|---|---|---|
| `ADB_ADDR` | `127.0.0.1:5555` | 기기(Redroid)의 adbd. |
| `LISTEN` | `0.0.0.0:27200` | 앱 조작(TCP)과 미디어(UDP), 같은 포트. |
| `HTTP_LISTEN` | `0.0.0.0:27280` | 웹 화면과 `/ws`, `/ws/media`. `off` 면 웹 입구를 끕니다. |
| `WT_LISTEN` | `0.0.0.0:27201` | WebTransport(UDP). `off` 면 끄고, 브라우저는 `/ws/media` 를 씁니다. |
| `WEB_ORIGINS` | *(비어 있음)* | `/ws`, `/ws/media`, `/wt` 에서 받는 `Origin`, 쉼표로 나눔. 비어 있으면 모든 브라우저를 거절합니다. |
| `ALLOW_CIDR` | *(비어 있음 — 모두 거절)* | 모든 입구에서 허용하는 출발 네트워크, 쉼표로 나눔. 비어 있으면 모든 연결을 거절하고(컨테이너 healthcheck 를 위해 루프백에서 온 HEALTH 요청에만 답함), 중계기가 시작할 때 경고를 남깁니다. |
| `STATE_DIR` | *(비어 있음)* | 작은 상태를 기억해 두는 곳(이미지는 `/state` 를 씀). |
| `LOG_UPLOAD` | *(꺼짐)* | `1` 이면 클라이언트가 진단 로그를 올릴 수 있고, 기기 안 `/data/local/tmp/viewer-logs` 에 저장됩니다. 앱도 설정에서 켜야 합니다. |
| `PACE_MBPS` | `40` | 시청자별 UDP 속도 맞추기 값. |
| `TZ` | | 로그 시각의 시간대. |

개발용 변수(`DEV_*`, `TEST_*`, `WEB_DEV_ORIGINS`)는 `relay/main.go` 에 설명이 있습니다.

## 소스에서 빌드하기

```bash
# relay (needs Go, and libFLAC/libopus via pkg-config for the audio encoders)
relay/scripts/fetch-scrcpy-server.sh          # downloads and verifies scrcpy-server v5.0.1
(cd web && npm ci && npm run build)            # builds the web client into relay/webui/dist
(cd relay && go test ./... && go build -o scrcpy-relay .)
#   without libFLAC/libopus: go test -tags noaudioenc ./...  (raw audio only)

# Android app and IME (needs JDK 17 and the Android SDK)
cd android && ./gradlew assembleDebug
```

컨테이너 빌드(`docker build -f relay/Dockerfile .`)는 중계기 단계를 모두 하고, 시험을 돌리고
(`--target test`), `scratch` 이미지 위에 정적 바이너리를 만듭니다.

### 서명

서명 키는 들어 있지 않습니다. 디버그 빌드는 안드로이드 표준 디버그 키를 씁니다. 릴리스 빌드(또는 설치된 앱을
업데이트할 수 있도록 여러 컴퓨터에서 같은 키)를 원하면 자기 키를 만드세요:

```bash
mkdir -p android/signing
keytool -genkeypair -keystore android/signing/release.jks -storetype PKCS12 \
  -alias scrcpy-relay -keyalg RSA -keysize 4096 -validity 10000
cat > android/signing/keystore.properties <<'EOF'
storeFile=signing/release.jks
storePassword=<your password>
keyAlias=scrcpy-relay
keyPassword=<your password>
EOF
```

`android/signing/` 은 git 이 무시합니다. 아니면 `SCRCPY_RELAY_KEYSTORE`, `SCRCPY_RELAY_KEYSTORE_PASSWORD`,
`SCRCPY_RELAY_KEY_ALIAS`, `SCRCPY_RELAY_KEY_PASSWORD` 를 설정하세요(`android/signing.gradle.kts` 참고).
앱의 기본 서버 주소는 `./gradlew assembleRelease -PdefaultRelayHost=relay.example.org` 로 넣어 둘 수 있습니다.

## 고쳐 쓰기

자기 환경에 맞게 바꾸려면(이름과 아이콘, 기본 중계기 주소, 화질, 소리 형식, VPN, scrcpy 버전,
규약 칸, Redroid 가 아닌 기기) [docs/CUSTOMIZING.ko.md](docs/CUSTOMIZING.ko.md) 를 보세요. [AGENTS.ko.md](AGENTS.ko.md) 는
기여자와 코딩 도우미를 위한 짧은 안내입니다.

## 보안

**중계기에는 사용자 계정도 암호도 없습니다.** 포트에 닿는 사람은 누구나 화면을 보고 기기를 조작할 수
있습니다. 집 네트워크의 VPN 뒤에 두도록 만들었습니다.

- 모든 포트(27200 TCP/UDP, 27280 TCP, 27201 UDP)는 WireGuard 같은 VPN 이나 LAN 에서만
  닿게 두세요. 인터넷에 곧바로 열지 마세요.
- `ALLOW_CIDR` 는 모든 입구에서 출발 주소를 거릅니다(QUIC 핸드셰이크 전의 UDP 포함). 기본값이
  없습니다: 비어 있으면 모든 연결을 거절합니다. 환경에 맞는 것을 고르세요. 예:
  - LAN 만: `ALLOW_CIDR=192.168.0.0/16`(자기 LAN 대역)
  - VPN 만: `ALLOW_CIDR=10.0.0.0/24`(자기 VPN 대역) — 처음부터 염두에 둔 구성
  - 누구에게나: `ALLOW_CIDR=0.0.0.0/0,::/0` — 사용자를 인증하는 TLS 리버스 프록시 뒤에서만. 중계기
    자신에는 사용자 계정도 접근 토큰도 없습니다. 아래의 세션별 토큰은 미디어 스트림을 조작 세션에 묶을 뿐,
    로그인이 아닙니다.
- `WEB_ORIGINS` 는 교차 사이트 요청을 막으려고 WebSocket/WebTransport 연결마다 확인합니다.
  리버스 프록시의 출처와 정확히 같게 설정하세요.
- UDP 미디어 세션과 WebTransport 세션은 조작 채널로 나눠 주는 세션별 무작위 토큰이 있어야
  합니다. WebTransport 인증서는 메모리에서 만든 수명이 짧은 자체 서명 인증서이고, 그 해시는
  HTTPS 조작 채널로 고정합니다.
- 기기의 adb 포트는 절대 밖으로 열지 마세요.

## 한계

- Redroid 와 scrcpy-server **5.0.1** 에서만 개발하고 시험했습니다. 영상 부호기 이름의 기본값은
  Redroid 의 것(`OMX.redroid.h264.encoder`)이라, 다른 기기는 `DEV_VIDEO_ENCODER` 가 필요합니다.
- 중계기 하나에 기기 하나. 영상은 H.264 만.
- 앱과 웹 화면은 영어와 한국어입니다(기본은 영어, 기기나 브라우저 언어가 한국어면 한국어).
  코드 주석과 로그 메시지는 대부분 한국어입니다(식별자와 로그 키는 영어).
- 안드로이드 앱은 arm64 로만 빌드하고 Android 11(API 30) 이상이 필요합니다.
- 진단 로그 올리기는 기본으로 꺼져 있습니다(`LOG_UPLOAD`, 그리고 앱의 스위치). 꺼져 있는 동안 앱은
  네트워크 경로 점검(게이트웨이와 1.1.1.1 로 보내는 ping)도 하지 않습니다. 앱은 폰에 자기 로그 파일을
  늘 남깁니다.

## 라이선스

[Apache License 2.0](LICENSE). scrcpy 와 그 밖의 제3자 구성 요소는 [NOTICE](NOTICE) 를 보세요.
