[English](README.md) | 한국어

# scrcpy-relay

공식 **scrcpy 서버** 위에 만든, 안드로이드 시스템(주로 집 서버에서 도는 [Redroid](https://github.com/remote-android/redroid-doc))에
폰 앱과 브라우저로 원격 접속하는 셀프 호스팅 도구입니다.

작은 Go 중계기가 기기에서 scrcpy 세션 하나를 띄우고, 이를 여러 시청자(한 번에 3명까지)에게 나눠 보냅니다:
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
 │ (WebCodecs)  │                        │   │ queues, audio │◄─────►│ android/ime      │   │
 │              │  direct UDP, no proxy  │   │ encoders      │       └──────────────────┘   │
 │              │── /wt (WebTransport, ──┤   └───────────────┘                              │
 └──────────────┘   UDP 27201 datagrams) │                                                  │
                                         └──────────────────────────────────────────────────┘
```

| 폴더 | 내용 |
|---|---|
| `relay/` | Go 중계기. adb 로 기기와 이야기하고, scrcpy-server 를 올려 띄우고, 스트림을 나누고, 웹 화면을 냅니다(바이너리에 넣어 둠). |
| `web/` | 브라우저 화면(TypeScript, 실행 의존성 없음): WebCodecs 영상, AudioWorklet 소리, 키보드·터치 입력. `relay/webui/dist` 로 빌드됩니다. |
| `android/app` | 안드로이드 보기 앱(Kotlin, Android 11 이상, arm64). 내장 WireGuard 터널은 선택. |
| `android/ime` | 기기 안에 까는 입력기. 클라이언트가 보낸 확정·조합 중인 글을 받아, 앱 안에서 한글 조합이 되게 합니다. |
| `protocol/` | 통신 규약([`PROTOCOL.ko.md`](protocol/PROTOCOL.ko.md), 영어: [`PROTOCOL.md`](protocol/PROTOCOL.md))과 Go·Kotlin·TypeScript 시험이 함께 쓰는 시험 벡터. |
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
4. **다음 키프레임을 기다리지 않는 다시 맞추기.** Redroid 의 인코더는 키프레임 요청을 무시하고 150 프레임
   (약 2.5초)마다만 키를 냅니다. 세션 중간에 한 시청자의 디코드가 끊기면(되살리지 못한 UDP 프레임, 대기열 넘침,
   브라우저 미디어 길 다시 붙기·내려가기, 디코더 다시 만들기) 중계기는 기억해 둔 GOP 를 그 시청자 대기열에 다시 넣고,
   시청자는 따라잡는 프레임을 그리지 않고 디코드만 하다가 실시간에 닿으면 그립니다. 중계기는 따라잡기가 다음
   키보다 먼저 끝날 때만 보냅니다: `remain` = 키 간격 − GOP 나이, `catchup` = GOP 크기 ÷ (그 시청자가 비운 속도 − 원천 속도)
   일 때 `catchup` + 150ms < `remain` 이면 보내고(잰 값이 없으면 원천 속도의 두 배로 보아 GOP 앞 절반에서만),
   아니면 전처럼 기다립니다. 가짜 기기 서버와 에뮬레이터 시험에서 브라우저 미디어 길을 다시 붙인 뒤의 평균 기다림은
   약 1.7초에서 0.6초로, 디코더를 다시 만든 뒤는 약 1.0초에서 0.25초로 줄었습니다. 자세한 것은 PROTOCOL "다시 맞추기",
   `RESYNC=off` 로 끕니다.
5. **스트림은 하나, 설정은 기기마다.** 프레임 수·비트레이트·코덱을 기기마다 기억해 혼자 볼 때 쓰고, 다른 사람이 보고 있으면 지금
   설정을 따릅니다. H.265 는 기기에 하드웨어 인코더가 있고 보는 화면이 모두 풀 수 있는 동안만 씁니다.

## 빠른 시작 (Docker Compose)

필요한 것: Redroid 를 돌릴 수 있는 리눅스 호스트(binder 지원, Redroid 문서 참고), Compose 가 되는 Docker.

```bash
git clone https://github.com/tunameatball/scrcpy-relay.git
cd scrcpy-relay
```

`compose.yaml` 은 `ALLOW_CIDR` 와 `WEB_ORIGINS` 를 비워 두고(주석으로 예시가 있음),
**`ALLOW_CIDR` 가 없으면 아무것도 접속할 수 없습니다**. 먼저 둘 다, 예를 들어 `compose.yaml` 옆의 `.env` 파일에 적으세요
(자기 LAN 이나 VPN 대역을 쓰세요. "보안" 참고):

```dotenv
ALLOW_CIDR=10.0.0.0/24
WEB_ORIGINS=https://relay.example.com
# 선택: 포트를 인터페이스 하나에만 열기(예: VPN 주소)
# BIND_ADDR=10.0.0.1
```

그다음 띄웁니다:

```bash
docker compose up -d --build
```

[`compose.yaml`](compose.yaml) 이 공식 `redroid/redroid` 이미지와 중계기를 띄웁니다. 중계기 이미지를 빌드할 때
scrcpy GitHub 릴리스에서 `scrcpy-server-v5.0.1` 을 받고, 바이너리에 넣기 전에 SHA-256 을 확인합니다.
포트는 모든 인터페이스에 엽니다(`compose.yaml` 의 `BIND_ADDR`, 기본 `0.0.0.0`). 누가 접속할 수 있는지는
`ALLOW_CIDR` 만으로 정합니다. `.env` 를 바꾼 뒤에는 `docker compose up -d` 를 다시 하세요.

- **브라우저:** LAN 이나 VPN 안에서, `HTTP_LISTEN`(포트 27280)으로 넘겨 주는 HTTPS 리버스 프록시를 거쳐 웹 화면을
  엽니다. WebSocket 업그레이드도 넘기고, 중계기의 COOP/COEP 헤더를 지우지 않아야 합니다(소리에 필요).
  WebCodecs 는 보안 컨텍스트가 필요해서, 평범한 `http://` 는 `localhost` 에서만 됩니다. WebTransport 는 프록시를
  거치지 않습니다: 브라우저가 페이지 출처에 적힌 호스트의 UDP 27201 에 바로 붙고, 붙지 못하면
  `/ws/media` 로 내려갑니다. 밖에서 닿게 하기 전에 "보안" 을 읽으세요.
- **안드로이드 앱:** 빌드해서(아래) 설치하고, 설정에 `<host>:27200` 을 적습니다(IPv4 주소나 호스트 이름).
- **한국어 입력:** `android/ime` 를 빌드해 adb 로 Redroid 컨테이너에 설치합니다
  (예: `adb connect <redroid-container-ip>:5555 && adb install android/ime/build/outputs/apk/debug/ime-debug.apk`).
  디버그 빌드는 런처에 시험 화면도 하나 더합니다. 평소에 쓰려면 자기 키로 서명한 `:ime:assembleRelease` 를
  빌드하세요("서명" 참고). 중계기는 공유 scrcpy 서버가 뜰 때마다, "화면 키보드" 설정이 꺼져 있으면(기본)
  이 입력기를 켜서 고르고 AOSP LatinIME 을 끕니다. 시청자가 붙어 있는 동안 설치했다면,
  다음에 서버가 뜰 때나 그 설정을 바꿀 때 적용됩니다.
  폰 브라우저에서는 이 입력기가 있어야만 글을 칠 수 있습니다. 입력기가 입력칸이 열렸다고 알리면 폰 키보드가 열립니다.
  누른 때만 키보드를 여는 브라우저(iOS Safari 등)에서는 대신 "키보드 열기" 단추가 나옵니다.
  **0.2.1 이상으로 올릴 때는 새 입력기를 먼저 깔고 중계기를 올리세요.** 이제 중계기가 붙은 것이 진짜 입력기인지
  확인하고, 0.2.0 이하의 입력기는 거절합니다(중계기 로그 `ime_link reject why=no_mac`). 입력기를 올릴 때까지
  글은 키 주입과 클립보드로 들어갑니다.

### 보통 안드로이드 기기에 쓰기

adb 가 허용을 묻는 폰이나 태블릿(`ro.adb.secure=1`)에도 붙을 수 있습니다.

> **`adb tcpip` 은 암호화되지 않습니다.** 중계기와 기기 사이에 있는 누구나 화면과 친 글을 포함해 오가는 것을 보고
> 바꿀 수 있습니다. 믿는 네트워크나 VPN 안에서만 쓰고, 기기의 5555 포트를 절대 밖으로 열지 마세요.

1. 기기에서 USB 디버깅을 켜고, 컴퓨터에 USB 로 연결해 `adb tcpip 5555` 를 실행합니다. 기기를 다시 켜면 USB 전용으로
   돌아가므로 그때 다시 해야 합니다. "무선 디버깅"(안드로이드 11 이상)의 포트로는 되지 않습니다.
2. 중계기에 `ADB_ADDR=<기기 주소>:5555` 를 넣고 띄웁니다. 중계기는 기기의 기본 H.264 인코더를 쓰고, 보는 화면이 모두
   H.265 를 받을 수 있으면 하드웨어 H.265 인코더를 씁니다. 영상이 제대로 나오지 않으면 먼저 `VIDEO_CODEC=h264` 로 해 보고,
   그래도 안 되면 `VIDEO_ENCODER` 로 다른 것을 고르세요(이름은 중계기 로그의 `encoder pick … h264=` 에 나옵니다).
3. 기기에 "USB 디버깅을 허용할까요?" 창이 뜹니다. 지문을 중계기 로그(`adb auth ask …`)의 `fingerprint=` 와 견주고,
   **이 컴퓨터에서 항상 허용**을 고른 뒤 허용을 누릅니다. 고르지 않으면 연결 하나만 허용되는데, 중계기는 여러 개가 필요합니다.

중계기는 기기가 처음 물을 때 키를 만들어 `STATE_DIR/adbkey` 에 둡니다(권한 0600). 이 파일은 암호처럼 다루세요. 이것을 가진
사람은 이 키를 허용한 모든 기기를 조작할 수 있습니다. `STATE_DIR` 이 비어 있으면 키를 메모리에만 두므로, 중계기를 다시 띄울
때마다 기기가 다시 묻습니다. 허용을 거두려면 기기의 개발자 옵션에서 "USB 디버깅 승인 취소"를 누르세요.

### 설정 (중계기 환경 변수)

| 변수 | 기본값 | 뜻 |
|---|---|---|
| `ADB_ADDR` | `127.0.0.1:5555` | 기기(Redroid)의 adbd. |
| `LISTEN` | `0.0.0.0:27200` | 앱 조작(TCP)과 미디어(UDP), 같은 포트. |
| `HTTP_LISTEN` | `0.0.0.0:27280` | 웹 화면과 `/ws`, `/ws/media`. `off` 면 웹 입구(와 WebTransport)를 끕니다. |
| `WT_LISTEN` | `0.0.0.0:27201` | WebTransport(UDP). `off` 면 끄고, 브라우저는 `/ws/media` 를 씁니다. |
| `WEB_ORIGINS` | *(비어 있음)* | `/ws`, `/ws/media`, `/wt` 에서 받는 `Origin`, 쉼표로 나눔. 비어 있으면 모든 브라우저를 거절합니다(중계기가 시작할 때 경고를 남김). |
| `ALLOW_CIDR` | *(비어 있음 — 모두 거절)* | 모든 입구에서 허용하는 출발 네트워크, 쉼표로 나눔. 비어 있으면 모든 연결을 거절하고(컨테이너 healthcheck 를 위해 루프백에서 온 HEALTH 요청에만 답함), 중계기가 시작할 때 경고를 남깁니다. |
| `STATE_DIR` | *(비어 있음)* | 화면 키보드 설정과 adb 키(기기가 요구할 때만)를 두는 곳(`compose.yaml` 이 볼륨 `/state` 로 정함). 비어 있으면 기억하지 않습니다. |
| `LOG_UPLOAD` | *(꺼짐)* | `1` 이면 클라이언트 진단 로그를 기기 안 `/data/local/tmp/viewer-logs` 에 저장합니다. 안드로이드 앱은 자기 스위치도 켜져 있을 때만 올리고, 브라우저 화면은 로그 묶음을 늘 보내므로 `1` 이면 모든 브라우저의 로그가 저장됩니다. 꺼져 있으면 중계기는 브라우저의 `Session`/`Stats` 줄만 자기 로그에 남깁니다. |
| `PACE_MBPS` | `40` | 시청자별 UDP 속도 맞추기 값. |
| `IDLE_S` | `15` | 조작 길이 이만큼(초) 조용하면 세션을 닫습니다. |
| `SHARED_IDLE_S` | `60` | 마지막 시청자가 나가고 이만큼(초) 뒤 공유 scrcpy 서버를 멈춥니다. |
| `VIDEO_ENCODER` | *(자동)* | 기기에서 쓸 H.264 인코더의 이름. 자동: Redroid 의 것(`OMX.redroid.h264.encoder`)이 있으면 그것, 없으면 기기의 기본. 중계기가 서버를 처음 띄우기 전에 기기에 한 번 묻습니다. 아주 느린 기기가 8초 안에 답하지 않으면, 연결할 때 Redroid 라고 밝힌 기기(제품 이름이 `redroid…`)에는 Redroid 의 이름을, 다른 기기에는 기기의 기본을 씁니다. 늦게 온 답은 다음에 서버를 띄울 때 씁니다. 제품 이름을 바꾼 Redroid 이미지가 그만큼 느리면 여기에 이름을 정하세요. |
| `VIDEO_CODEC` | `auto` | `auto` 는 기기에 하드웨어 H.265 인코더가 있고 보는 화면이 모두 하드웨어로 풀 수 있으면 H.265 를, 아니면 H.264 를 씁니다. `h264` 는 H.265 를 끕니다. Redroid 에서는 `VIDEO_ENCODER_H265` 를 정하지 않으면 H.264 입니다. |
| `VIDEO_ENCODER_H265` | *(자동)* | H.265 인코더의 이름. 자동: 기기가 하드웨어라고 알려 준 첫째 것. `VIDEO_ENCODER` 를 정하고도 H.265 를 쓰려 할 때나 소프트웨어 인코더(느림)를 써 볼 때 필요합니다. |
| `VIDEO_BIT_RATE_KBPS` | `8000` | 비트레이트를 따로 청하지 않는 시청자에게 쓰는 영상 비트레이트(kbit/s), 2000~25000. Redroid 의 인코더는 비트레이트를 무시하므로 거기서는 달라지는 것이 없습니다. |
| `VIDEO_KEY_INTERVAL_S` | *(자동)* | 키프레임 사이의 초, 0.5~8. 자동: Redroid 인코더에는 넣지 않고, 다른 인코더에는 2.5(scrcpy 의 기본 10초로는 새로 붙은 사람이 오래 기다리고, 중계기가 기억하기에도 영상이 너무 큽니다). 25 Mbps 에서는 약 4초를 넘겨도 너무 커서, 그때 붙은 사람은 다음 키프레임을 기다립니다. 이 값을 무시하는 인코더도 있을 수 있고, 늘 60fps 인 것처럼 프레임 수로 세는 인코더가 많아 화면이 드문드문 바뀌면 키프레임도 그만큼 드물게 옵니다. |
| `RESYNC` | *(켜짐)* | `off` 면 다시 맞추기를 끕니다(끊긴 뒤 전처럼 다음 키프레임을 기다림). |
| `TZ` | | 로그 시각의 시간대(`compose.yaml` 기본 `UTC`). |

`BIND_ADDR` 는 중계기 변수가 아닙니다: `compose.yaml` 이 포트를 열 인터페이스를 고를 때 씁니다.

개발·시험용 변수(`relay/main.go` 에서 읽음, 그 주석은 한국어):

| 변수 | 기본값 | 뜻 |
|---|---|---|
| `DEV_VIDEO_ENCODER` | *(비어 있음)* | `VIDEO_ENCODER` 의 옛 이름. 그것이 비어 있으면 지금도 읽습니다. |
| `DEV_VIDEO_CODEC_OPTIONS` | *(비어 있음)* | scrcpy `video_codec_options` 를 그대로 넣습니다. 위의 키프레임 간격을 대신하므로, 간격도 두려면 `i-frame-interval:float=2.5` 를 함께 넣으세요. |
| `DEV_NO_SWEEP` | *(꺼짐)* | `1` 이면 시작할 때 기기에 남은 공유 scrcpy 서버를 끝내는 쓸기를 건너뜁니다. |
| `DEV_SHARED_PREFIX` | *(비어 있음: `7fff`)* | 공유 서버에 쓸 다른 16진 4자리 접두(`0`·`7fff` 아님). 개발 중계기가 본 중계기와 섞이지 않게 합니다. |
| `WEB_DEV_ORIGINS` | *(비어 있음)* | 개발용으로 더 받을 `Origin`(예: `http://localhost:27280`), `WEB_ORIGINS` 에 더해집니다. |
| `TEST_LOSS_PCT` | `0` | 흉내 낸 패킷 손실(%, UDP·WebTransport 보내기). |
| `TEST_SPIKE_MS` / `TEST_EVERY_S` | `0` | N초마다 이만큼(ms)의 지연 튐을 흉내 냅니다. |
| `TEST_DROP_MS` | `0` | `TEST_EVERY_S` 와 함께: 주기마다 처음 이만큼(ms) UDP 보내기를 모두 버립니다(Wi-Fi 끊김 같은 몰린 손실). |

### 문제 해결

- **"기기가 아직 중계기를 허용하지 않았어요"(`adb=unauthorized`, 중계기 로그 `adb auth not_allowed`):** 기기는 답하지만 아무도
  허용을 누르지 않았거나 거절했습니다. 1분쯤 뒤에 다시 연결하면 창이 또 뜹니다. "보통 안드로이드 기기에 쓰기"를 보세요.
  `allowed_once` 는 "항상 허용"을 고르지 않았다는 뜻입니다.
- **"중계기의 adb 키를 읽지 못했어요"(`adb=key_error`):** 까닭은 중계기 로그의 `adb key read_fail` 줄에 있습니다. `STATE_DIR/adbkey` 를
  고치거나 지우세요. 지우면 중계기가 키를 새로 만들고 기기가 다시 묻습니다.
- **"기기가 응답하지 않아요"(`adb=unreachable`):** `ADB_ADDR` 에서 아무것도 답하지 않습니다. 주소와 기기가 켜져 있는지 보세요.
  폰이라면 다시 켠 뒤에 `adb tcpip 5555` 를 다시 해야 합니다.
- **올린 뒤 한국어가 조합하는 동안 보이지 않고(키 주입이나 클립보드로 들어감), 중계기 로그에
  `ime_link reject why=no_mac … hint="old input method…"` 이 보일 때:** 기기 안 입력기가 0.2.1 보다 옛것입니다.
  입력기를 먼저 올리고(`android/ime` 를 빌드해 설치) 중계기를 올리세요. 중계기는 10초 안에 스스로 다시 붙고
  `ime_link up` 을 남깁니다.
- **`ime_link reject why=not_default`:** 다른 입력기가 골라져 있습니다. "화면 키보드" 설정을 끄거나, adb 셸에서
  `ime set io.github.tunameatball.scrcpyrelay.ime/.RemoteIme` 을 실행하세요.
- **`ime_link reject why=mac_bad`:** 다른 앱이 `rv-ime` 소켓에서 답하고 있습니다. 중계기는 그 앱에 글을 보내지
  않습니다. 그 앱을 찾아 지우세요. 나머지 까닭은 [PROTOCOL.ko.md](protocol/PROTOCOL.ko.md)("nonce 핸드셰이크")에 있습니다.

## 소스에서 빌드하기

```bash
# 중계기: Go 1.27 이상, Node(이미지는 node 26), 소리 인코더용 libFLAC + libopus(pkg-config)
relay/scripts/fetch-scrcpy-server.sh          # scrcpy-server v5.0.1 을 받아 확인
(cd web && npm ci && npm run build)            # 웹 화면을 relay/webui/dist 로 빌드
(cd relay && go test -tags nolibopusfile ./... && go build -tags nolibopusfile -ldflags "-X main.version=$(cat ../VERSION)" -o scrcpy-relay .)
#   libFLAC/libopus 가 없으면: 대신 -tags noaudioenc (raw 소리만), go vet/test/build 모두 같음

# 안드로이드 앱과 입력기(JDK 17 과 Android SDK 필요)
(cd android && ./gradlew assembleDebug)
```

`docker build -f relay/Dockerfile .` 는 웹 화면을 빌드하고(타입 검사와 시험도 돌림), scrcpy-server 를 받아 확인하고,
`scratch` 이미지 위에 정적 바이너리를 만듭니다. `docker build -f relay/Dockerfile --target test .` 만이
`go vet` 과 `go test -race` 까지 돌립니다(`docker compose up --build` 는 돌리지 않음).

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

### 판 번호

저장소 전체가 판 번호 하나([유의적 버전](https://semver.org/lang/ko/))를 쓰고, 맨 위 `VERSION` 파일에 둡니다.
바뀐 것은 [CHANGELOG.ko.md](CHANGELOG.ko.md) 에 적습니다. 공개판은 `vX.Y.Z` 로 태그합니다. 실행 파일·이미지·APK 는
올리지 않습니다: 위처럼 직접 빌드하세요. 중계기는 빌드 때 번호를 받고(`-X main.version`, Dockerfile 이 해 줌) 시작할 때
찍습니다(`start version=`). 웹 빌드 표시는 `<판>+<커밋>.<해시>` 이고, 앱과 입력기는 Gradle 에서 읽으며
`versionCode = major*10000 + minor*100 + patch`(0.1.0 → 100)입니다. 판 코드는 0.1.0 에서 새로 시작하므로, 이 코드의
옛 빌드로 깐 앱이 더 높은 코드를 가졌다면 먼저 지워야 합니다.

## 고쳐 쓰기

자기 환경에 맞게 바꾸려면(이름과 아이콘, 기본 중계기 주소, 화질, 소리 형식, VPN, scrcpy 버전,
규약 칸, Redroid 가 아닌 기기) [docs/CUSTOMIZING.ko.md](docs/CUSTOMIZING.ko.md) 를 보세요. [AGENTS.ko.md](AGENTS.ko.md) 는
기여자와 코딩 도우미를 위한 짧은 안내입니다.

## 보안

**중계기에는 사용자 계정도, 암호도, 접근 토큰도 없습니다.** 포트에 닿는 사람은 누구나 화면을 보고 기기를
조작할 수 있습니다: 앱 포트(27200 TCP/UDP)에도 웹 입구(27280)에도 인증이 전혀 없고,
`Origin` 검사는 브라우저만 막을 뿐 다른 클라이언트는 막지 못합니다. 집 네트워크의 VPN 뒤에 두도록 만들었습니다.

- **권장:** LAN 이나 VPN 안에서만 쓰고, `ALLOW_CIDR` 를 그 대역으로 두세요. 밖에서 쓰려면
  WireGuard 같은 VPN 을 쓰세요(앱에 선택 내장 터널이 있음). 포트를 인터넷에 열지 마세요.
- `ALLOW_CIDR` 는 모든 입구에서 출발 주소를 거릅니다(QUIC 핸드셰이크 전의 UDP 포함). 기본값이
  없습니다: 비어 있으면 모든 연결을 거절합니다. 예:
  - LAN 만: `ALLOW_CIDR=192.168.0.0/16`(자기 LAN 대역)
  - VPN 만: `ALLOW_CIDR=10.0.0.0/24`(자기 VPN 대역) — 처음부터 염두에 둔 구성
- 누구에게나 열지 마세요(`ALLOW_CIDR=0.0.0.0/0,::/0`). 사용자를 인증하는 리버스 프록시 뒤라도 마찬가지입니다:
  프록시는 웹 입구만 지키고, 27200 이나 27280 에 바로 닿는 사람은 누구나 들어옵니다.
- 그래도 웹 화면만 리버스 프록시 뒤에 둔다면:
  - 27200(TCP/UDP)·27280·27201 을 방화벽으로 막아, 27280 에는 프록시만, 27200·27201 에는 LAN 이나 VPN 만
    닿게 하세요. 그러면 앱은 여전히 LAN 이나 VPN 으로만 붙습니다.
  - `ALLOW_CIDR` 는 웹 입구에서 프록시의 주소를 봅니다(`X-Forwarded-For` 는 믿지 않음). 그러니 프록시의
    주소를 넣으세요(같은 호스트의 프록시 컨테이너라면 그 Docker 네트워크, 예: `172.16.0.0/12`).
  - WebTransport 는 프록시를 거치지 않습니다: 브라우저가 페이지 출처에 적힌 호스트의 UDP 27201 에 바로
    붙습니다. 그 포트에 닿고 브라우저 주소가 `ALLOW_CIDR` 에 있을 때만 쓰이고,
    아니면 브라우저는 프록시를 거치는 `/ws/media` 로 내려갑니다.
  - 프록시에서 중계기의 응답 헤더(COOP/COEP)를 지우지 마세요. 없으면 소리가 나지 않습니다.
- `WEB_ORIGINS` 는 교차 사이트 요청을 막으려고 WebSocket/WebTransport 연결마다 확인합니다.
  리버스 프록시의 출처와 정확히 같게 설정하세요.
- UDP 미디어 세션과 WebTransport 세션은 조작 채널로 나눠 주는 세션별 무작위 토큰이 있어야
  합니다. 이 토큰은 미디어 스트림을 조작 세션에 묶을 뿐 로그인이 아닙니다. WebTransport 인증서는
  메모리에서 만든 수명이 짧은 자체 서명 인증서이고, 그 해시는 HTTPS 조작 채널로 고정합니다.
- 중계기는 글을 보내기 전에 기기 안 입력기를 확인합니다(adb shell 만 전할 수 있는 한 번 쓰는 nonce, 그다음 HMAC 답).
  그래서 다른 앱이 `rv-ime` 소켓 이름을 먼저 차지해도 아무것도 받지 못합니다.
- 기기의 adb 포트는 절대 밖으로 열지 마세요. TCP 로 쓰는 adb 는 기기가 허용을 묻더라도 암호화되지 않습니다. 허용은 누가 붙을 수
  있는지만 정합니다.
- adb 키(`STATE_DIR/adbkey`, 묻는 기기에만 만듦)로는 그 키를 허용한 모든 기기를 열 수 있습니다. 중계기는 권한 0600 으로 쓰고
  로그에 남기지 않습니다. 상태 볼륨을 남에게 보이지 마세요.

## 한계

- scrcpy-server **5.0.1** 만 지원합니다: 중계기는 바로 그 jar 를 넣어 둡니다(SHA-256 으로 고정, 실행 중에도
  다시 확인). 새 릴리스(5.1 이상)는 시험하지 않았습니다. [docs/CUSTOMIZING.ko.md](docs/CUSTOMIZING.ko.md) 의 "scrcpy-server 올리기" 를 보세요.
- Redroid 가 아닌 기기: TCP 로 쓰는 adb(`adb tcpip`)만 되고, "무선 디버깅"의 TLS 포트는 되지 않습니다. 안드로이드 14
  에뮬레이터(소프트웨어 인코더뿐)와 흉내 낸 기기로 시험했고, 실제 폰으로는 아직 시험하지 않았습니다. 허용을 묻는 창("USB 디버깅을
  허용할까요?")은 흉내 낸 기기로만 시험했습니다. 기기의 기본 인코더가 scrcpy 와 잘 맞지 않거나 키프레임 간격을 무시할 수 있습니다. 그때는 `VIDEO_ENCODER` 를 정하세요.
- H.265 는 기기에 하드웨어 H.265 인코더가 있고 보는 화면이 모두 하드웨어로 풀 수 있을 때만 씁니다. 기본 Redroid 이미지에는 그런
  인코더가 없어 H.264 그대로입니다(`VIDEO_ENCODER_H265` 로 이름을 정하면 예외). 받지 못하는 화면(0.2.x 앱 등)이 붙으면 모두 H.264 로 바뀌고, 다른 화면은 잠깐 다시 붙습니다.
  H.265 가 실패하면 중계기가 H.264 로 돌아갑니다. 시험 무늬로 맥의 크롬에서, 또 안드로이드 14 에뮬레이터의
  소프트웨어 H.265 인코더와 디코더로(중계기와 앱, 작은 화면, 30초까지) 확인했습니다. 실제 폰의 하드웨어 인코더·디코더와 더 긴 시간은 아직 확인하지 못했습니다.
- 중계기 하나에 기기 하나. 한 기기에 중계기를 둘 붙이지 마세요: 중계기는 시작할 때
  기기에 남은 공유 scrcpy 서버를 끝내는데, 다른 중계기의 서버도 끝냅니다.
- 시청자는 한 번에 3명까지. 모두 같은 영상을 봅니다: 기기마다 자기 설정을 기억해 혼자 볼 때 쓰고, 다른 사람이 보고
  있으면 지금 설정을 따릅니다. 한 시청자가 영상 설정을 바꾸면 공유 서버가 다시 떠서 다른 시청자는 모두
  잠깐 끊겼다가 다시 붙습니다.
- 영상 설정: fps 30 또는 60, 크기 0(원래 크기)·1280·960, 비트레이트(웹·앱 설정. "자동"은 `VIDEO_BIT_RATE_KBPS` 를 씁니다).
  Redroid 의 인코더는 비트레이트를 무시하므로 거기서는 그 칸이 흐려집니다. 다른 인코더는 지킨다고 보지만,
  에뮬레이터의 소프트웨어 인코더로만 확인했습니다. 클립보드 동기화는 없습니다.
- UDP 포트는 호스트와 컨테이너에서 같은 번호로 열어야 합니다(`27200/udp`, `27201/udp`): 중계기가
  클라이언트에게 자기 포트 번호를 알려 줍니다.
- 앱은 중계기 주소로 IPv4 주소나 호스트 이름만 받습니다(IPv6 주소는 안 됨).
- 브라우저: WebCodecs(`VideoDecoder`)와 `OffscreenCanvas` 가 필요합니다. 소리는 `AudioWorklet` 과 교차 출처
  격리(`crossOriginIsolated`)가 필요해서, 리버스 프록시는 중계기의 COOP/COEP 헤더를 지우지 않아야 합니다. 개발은
  Chromium 계열 브라우저로 했습니다. Safari 는 WebSocket 으로 내려가고, iOS Safari 와 Firefox 에서는 시험하지 않았습니다.
- 폰 브라우저에서 화면 키보드로 칠 때 "낱말 지우기"는 한 글자만 지웁니다.
- 앱과 웹 화면은 영어와 한국어입니다(기본은 영어, 기기나 브라우저 언어가 한국어면 한국어).
  코드 주석과 로그 메시지는 대부분 한국어입니다(식별자와 로그 키는 영어).
- 안드로이드 앱은 arm64 로만 빌드하고 Android 11(API 30) 이상이 필요합니다.
- 진단 로그는 `LOG_UPLOAD=1` 일 때만 저장합니다. 브라우저 화면은 로그 묶음을 늘 보냅니다(웹 화면에는
  스위치가 없음). 앱은 자기 스위치도 켜져 있을 때만 올리고, 그 스위치가 꺼져 있는 동안은
  네트워크 경로 점검(게이트웨이와 1.1.1.1 로 보내는 ping)도 하지 않습니다. 앱은 폰에 자기 로그
  파일을 늘 남깁니다.

## 라이선스

[Apache License 2.0](LICENSE). scrcpy 와 그 밖의 제3자 구성 요소는 [NOTICE](NOTICE) 를 보세요.
