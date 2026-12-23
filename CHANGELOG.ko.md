[English](CHANGELOG.md) | 한국어

# 바뀐 것

scrcpy-relay 의 눈여겨볼 변경입니다. 꼴은 [Keep a Changelog](https://keepachangelog.com/ko/1.1.0/) 를 따르고,
저장소 전체가 판 번호 하나를 함께 씁니다([유의적 버전](https://semver.org/lang/ko/), 파일 `VERSION`).

## [Unreleased]

### 더한 것

- **중계기, H.265**: 기기에 하드웨어 H.265 부호기가 있고 보는 화면이 모두 하드웨어로 풀 수 있으면 H.265 를 씁니다. 같은 비트레이트에서
  더 또렷합니다. 그 밖에는 H.264 그대로이고, Redroid 도 `VIDEO_ENCODER_H265` 를 정하지 않으면 그렇습니다. H.265 를 받지 못하는 화면(0.2.x 앱 등)이 붙으면 모두 H.264 로
  바뀌고, H.265 가 실패하면 중계기가 스스로 H.264 로 돌아갑니다. 새 변수 `VIDEO_CODEC`·`VIDEO_ENCODER_H265`(PROTOCOL "코덱 고르기").
  실제 폰으로는 아직 확인하지 못했습니다.
- **웹·앱, H.265**: 브라우저나 폰이 하드웨어로 풀 수 있으면 H.265 로 봅니다. 보기 설정에 "영상 코덱"(자동·H.264)이 생겼습니다.
- **웹·앱, 비트레이트 설정**: 보기 설정에서 자동·4·8·15·25 Mbps 를 고릅니다. 기기의 부호기가 비트레이트를 무시하거나(Redroid) 중계기가
  0.3.0 보다 오래됐으면 까닭과 함께 흐려집니다.
- **웹·앱, 기기마다 자기 설정**: 기기마다 프레임 수와 비트레이트를 따로 기억합니다. 혼자 볼 때는 그것을 쓰고, 다른 사람이 보고 있으면
  지금 설정을 따르며 그렇다고 알려 줍니다. 그래도 자기 설정은 잊지 않습니다.
- **중계기, 영상 비트레이트**: `VIDEO_BIT_RATE_KBPS` 로 비트레이트를 정합니다(2000~25000, 기본은 전과 같은 8000). Redroid 의 부호기는
  비트레이트를 무시하므로 서버 명령이 0.2.1 과 똑같습니다. 다른 부호기는 흉내 낸 기기로만 확인했습니다.
- **규약, 설정 꼬리**: 시청자가 비트레이트를 청하고, 풀 수 있는 영상 코덱을 알리고, 다른 기기가 보고 있지 않을 때만 자기 설정을 쓰게 할 수
  있습니다. 중계기는 지금 쓰는 값을 답합니다. 옛 앱·브라우저·중계기와도 그대로 붙습니다. 꼬리가 없으면 모든 바이트가 0.2.1 과 같습니다.
  (PROTOCOL "설정 꼬리")
- **중계기, 영상 부호기 저절로 고르기**: Redroid 가 아닌 기기에서도 부호기 이름을 넣지 않아도 됩니다. 중계기가 기기에 어떤 부호기가
  있는지 한 번 묻습니다. Redroid 의 부호기가 있으면 서버 명령은 0.2.1 과 똑같고, 없으면 기기의 기본 부호기를 쓰며 키프레임을 2.5초마다
  청합니다. 새 변수 `VIDEO_ENCODER`·`VIDEO_KEY_INTERVAL_S` 로 직접 정할 수 있습니다. `DEV_VIDEO_ENCODER` 도 계속 듣고, 이제
  `DEV_VIDEO_CODEC_OPTIONS` 가 없으면 2.5초 간격이 함께 들어갑니다. 흉내 낸 기기로만 확인했습니다.
- **중계기, adb 인증**: Redroid 뿐 아니라 "USB 디버깅을 허용할까요?" 하고 묻는 기기에도 붙을 수 있습니다. 기기가 처음 물을 때
  `STATE_DIR` 에 RSA 키를 만듭니다(권한 0600, 로그에 남기지 않음). `adb tcpip` 은 암호화되지 않으니 믿는 네트워크나 VPN 안에서만
  쓰세요(README "보통 안드로이드 기기에 쓰기"). 웹과 앱은 이제 "기기가 허용하지 않음"과 "기기가 응답하지 않음"을 다른 말로
  알려 줍니다(HEALTH `adb=unauthorized`, ERR `shared_start: adb_unauthorized`). 중계기가 키 파일을 읽지 못한 것도 따로 알려 줍니다(`adb=key_error`). Redroid 에서는 달라지는 것이 없습니다.
- **웹, 폰에서 글 치기**: 기기 안의 앱이 입력칸을 열면 브라우저에서 폰의 화면 키보드가 열리고, 친 글이 그 칸에 들어갑니다. 조합 중인
  한글도 바로 보입니다. 영상은 키보드에 가리지 않게 옮깁니다. 누른 때만 키보드를 여는 브라우저(iOS Safari 등)에서는 "키보드 열기" 단추가
  나옵니다. 기기 안의 입력기(`android/ime`)가 있어야 합니다. "치는 중인 글자 바로 보이기"를 폰 설정에도 넣었습니다.
- **웹, 선명하게 키우기(PC 모습)**: 창이 영상보다 크면 WebGL2 와 샤프닝으로 키워 그려, 글자와 테두리가 또렷합니다. 기본으로 켜져
  있습니다(설정 → 화면 모습). 창이 영상보다 크지 않으면 쉬고, 컴퓨터가 버겁거나 WebGL2 가 없으면 저절로 꺼집니다. 그리는 코드(1.2KB)는
  처음 필요할 때만 받습니다. 셰이더는 AMD FidelityFX Super Resolution 1.0 을 줄여 옮긴 것입니다(NOTICE).

### 고친 것

- **웹, 비밀번호 칸**: 비밀번호 칸에 친 글자 수를 브라우저 로그에 남기지 않습니다.
- **중계기, 멈춘 화면**: 화면이 바뀌지 않는 동안 다시 맞춰야 하는 시청자(예: 미디어 길을 다시 붙인 뒤)가 무언가 움직일 때까지 옛 그림에
  남을 수 있었습니다. 중계기가 오지 않을 키프레임을 기다렸기 때문입니다. 이제 기억한 GOP 를 바로 보냅니다(PROTOCOL "다시 맞추기").
  중계기 `resync` 줄에 `reason=still`·`reason=key_late` 가 생겼습니다.
- **웹, 패킷 손실**: WebTransport 로 볼 때 프레임을 잃으면 다음 키프레임까지 화면이 멈췄습니다. 이제 앱이 하던 것처럼 곧바로 중계기에
  GOP 를 다시 청합니다(`Video resync why=udp_loss`).

### 바꾼 것

- 웹: "화질"(60·30)의 이름을 앱과 같은 "프레임 수"로 바꿨습니다.
- 중계기: 마지막 키프레임부터의 영상을 12MB 까지 기억하고(전에는 8MB), 그것을 모두 다시 보낼 수 있습니다(전에는 4MB). 비트레이트를
  올릴 자리를 둔 것입니다.
- 웹: 소리 받기 코드를 따로 나눠, 화면을 연 뒤 낮은 차례로 받습니다. 첫 화면에 필요한 JS 가 gzip 48.7KB 에서 42.0KB 로 줄었습니다.
  그 코드가 오기 전에 온 소리는 줄에 둡니다. 예산 50KB 는 처음 받는 JS 만 세고, 나중에 받는 조각은 따로 16KB 입니다.

## [0.2.1] - 2026-12-22

**올릴 때:** 새 입력기(`android/ime`)를 먼저 깔고 중계기를 올리세요. 새 중계기는 0.2.0 이하의 입력기를 거절합니다.
입력기를 올릴 때까지 글은 키 주입과 클립보드로 들어갑니다.

### 보안

- **원격 입력기 확인**: 기기 안의 아무 앱이나 `rv-ime` 소켓 이름을 먼저 열어 입력기로 갈 글을 받을 수 있었습니다. 이제
  중계기는 adb shell 로 한 번 쓰는 nonce 를 보내고, 고른 입력기가 우리 것인지 보고, 맞는 HMAC 답을 받은 뒤에만 글을
  보냅니다(PROTOCOL "nonce 핸드셰이크"). 새 입력기는 옛 중계기와도 됩니다. 로그 `ime_link reject why= hello= reject_n= next_s=`,
  입력기가 옛것이면 `hint=` 가 붙습니다(README "문제 해결").
- 중계기 이미지를 Go 1.27.5(`golang:1.27.5-alpine`, digest 고정)로 빌드하고, `relay/go.mod` 의 golang.org/x/net 을
  v0.65.0, golang.org/x/crypto 를 v0.61.0 으로 올렸습니다(`go mod tidy` 로 golang.org/x/text 도 v0.45.0).
  - Go 1.27.4·1.27.5: net/http 서버 크래시(CVE-2026-97054), JSON 디코딩 메모리(CVE-2026-97050), media type 과
    Content-Disposition 파싱(CVE-2026-97048, CVE-2026-97049), IDNA CPU(CVE-2026-97044), ReverseProxy trailers
    (CVE-2026-97047), HTTPS 프록시 HTTP/2 연결 재사용(CVE-2026-97053). 앞의 둘과 trailers 는 중계기가 실제로 부르는 길입니다.
  - golang.org/x/net: HTTP/2(CVE-2026-78659, CVE-2026-78660, CVE-2026-78669, CVE-2026-78663, CVE-2026-97032),
    idna(CVE-2026-39821), html(CVE-2026-78661, CVE-2026-97045).
  - golang.org/x/crypto: ssh(CVE-2026-56854, CVE-2026-78662, CVE-2026-56855). 중계기는 ssh 를 쓰지 않습니다.
  - govulncheck(`-tags noaudioenc`)는 이제 어느 단계에서도 취약점을 찾지 않습니다.

### 고친 것

- 늦게 붙을 때 빨리감기처럼 보이던 것: 앱과 브라우저가 첫 키프레임을 그린 뒤, 기억해 둔 GOP 의 나머지는 그리지 않고
  디코드만 하다가 실시간에 닿으면 다시 그립니다(최대 5초, PROTOCOL "늦게 붙기 따라잡기"). 화면이 멈춰 있어 더 오는 것이
  없으면 80ms 뒤에 가장 새 프레임을 그립니다. 공용 시험 값은 `protocol/catchup_vectors.json`. `Decoder catchup` 로그 줄에 `skip_n= why=` 를 더했습니다.
- 느린 기계에서 가끔 실패하던 중계기 시험 셋을 고쳤습니다.

### 바꾼 것

- STATS, 중계기의 1분 `stats` 줄, HEALTH_OK 에 원격 입력기 칸(`ime_link= ime_ver=` 와 셈)을 더했습니다.

## [0.2.0] - 2026-12-14

### 더한 것

- **다시 맞추기**: 세션 중간에 한 시청자의 디코드가 끊기면, 중계기가 다음 키프레임을 기다리게 두지 않고 기억해 둔
  GOP 를 그 시청자 대기열에 다시 넣습니다(Redroid 의 부호기는 키프레임 요청을 무시하고 150 프레임, 약 2.5초마다만
  키를 냅니다). 계기: 앱이 다 못 채운 UDP 프레임을 버림, 시청자 대기열 넘침, 브라우저가 미디어 길을 다시 붙이거나
  WebTransport 에서 WebSocket 으로 내려감, 디코더를 다시 만듦. 중계기는 따라잡기가 다음 키보다 먼저 끝날 때만
  보내고(잰 비우기 속도와 원천 속도로 판단, PROTOCOL "다시 맞추기"), 시청자는 실시간에 닿을 때까지 따라잡는 프레임을
  그리지 않고 디코드만 합니다. 판단·그리기 공용 장면은 `protocol/resync_vectors.json`.
- 규약(하위 호환): RESYNC 틀(TCP 0x1F, why u8), HELLO attach flags bit6, attach OK 끝 features 바이트(bit0 = RESYNC
  를 받음), 웹은 W_HELLO `resync`·W_OK `features`. 옛 앱·중계기는 그대로 돌고 다음 키프레임을 기다릴 뿐입니다.
- 중계기 `RESYNC=off` 로 끕니다. 로그: `resync why= decision= reason= …` 줄과 세션 끝·1분 줄의 `resync_n= resync_wait_n=
  resync_kb=`, 앱·웹 `Video resync …`, Stats `resync_n=`, 웹 `Video key_wait …`.
- 개발·시험용 변수: `DEV_VIDEO_CODEC_OPTIONS`(예: 에뮬레이터의 키 간격), `TEST_DROP_MS`(`TEST_EVERY_S` 마다 몰린 UDP 손실).

### 바꾼 것

- 앱: UDP 손실로 얼었다 키프레임으로 풀린 멈춤을 `src` 가 아니라 `Stall kind=loss` 로 셉니다(세션 끝 줄
  `stall_loss_n= stall_loss_ms=`).
- 웹: JS 크기 예산을 gzip 50KB 로(전에는 48KB).

## [0.1.0] - 2026-12-14

첫 공개판입니다. 참고용 코드이고 있는 그대로 제공합니다. 실행 파일은 올리지 않습니다 — 소스에서 빌드하세요.

### 더한 것

- **중계기**(Go, `relay/`): 기기(TCP adb, 예: Redroid)에서 공식 scrcpy-server 5.0.1 세션 하나를 돌리고,
  시청자별 대기열로 최대 3명에게 나눕니다. 소리는 raw PCM·FLAC·Opus 이고, 누군가 그 형식을 쓰는 동안만
  부호화합니다. 앱 미디어는 Reed-Solomon FEC 와 NACK 를 붙인 UDP(또는 TCP), 브라우저 미디어는
  WebTransport 나 WebSocket 입니다. 웹 화면을 바이너리에 넣어 냅니다. `healthcheck` 하위 명령이 있는
  정적 `scratch` 이미지와 최소 Redroid + 중계기 `compose.yaml`.
- **웹 화면**(TypeScript, 실행 의존성 없음, `web/`): WebCodecs 영상, AudioWorklet 소리, 터치·마우스·키보드 입력,
  폰·PC 모습, 설정 패널.
- **안드로이드 보기 앱**(`android/app`): 하드웨어 디코딩, 소리, 터치·키보드 입력, 선택 내장 WireGuard 터널,
  화질·연결 방식·소리 설정, 켜야만 도는 진단 로그 올리기.
- **RemoteIme**(`android/ime`): 기기 안 입력기. 클라이언트의 한국어·영어 글이 키 누름이 아니라 조합된 글로 들어갑니다.
- **규약** 문서(`protocol/PROTOCOL.md`)와 Go·TypeScript·Kotlin 시험이 함께 읽는 시험 벡터.
- 영어·한국어 화면과 문서.
- 닫힌 보안 기본값: `ALLOW_CIDR` 와 `WEB_ORIGINS` 가 비어 있어, 설정하기 전에는 모든 연결과 모든 브라우저를
  거절합니다. 진단 로그는 `LOG_UPLOAD=1` 일 때만 저장합니다.
- 세 손가락 메뉴 설정(앱·웹, 기본 켬). 끄면 터치가 바로 가고 세 손가락 탭도 기기로 갑니다. 메뉴는 뒤로 가기(앱)나
  오른쪽 가장자리 밀기(웹)로 엽니다.
- 저장소 전체에 판 번호 하나(`VERSION`): 중계기 시작 로그, `version`·`healthcheck` 출력, 웹 빌드 표시
  (`0.1.0+<커밋>.<해시>`), 앱과 입력기의 `versionName`.

### 고친 것

- 세 손가락 메뉴 제스처가 앞 손가락의 터치를 기기에 남기지 않습니다: 터치의 처음 60ms 를 붙잡아 두었다가
  셋째 손가락이 오면 버립니다(어떤 UI 툴킷에는 나중에 보내는 CANCEL 로 모자랍니다).
- 앱 소리: 디코더 스레드(push)와 재생 스레드(pull)가 겹치지 않게 소리 버퍼를 잠급니다.
- 앱 영상 디코더: configure 나 start 가 던지면 그 디코더를 놓습니다. 시작에 실패하면 같은 연결 안에서
  0.2·0.5·1초 뒤 다시 하고, 그래도 안 되면 소프트웨어 디코더로 내려갑니다.
- 앱 다시 붙기: 같은 까닭으로 이어 실패하면 기다림을 늘립니다(2·4·8초).

[Unreleased]: https://github.com/tunameatball/scrcpy-relay/compare/v0.2.1...HEAD
[0.2.1]: https://github.com/tunameatball/scrcpy-relay/compare/v0.2.0...v0.2.1
[0.2.0]: https://github.com/tunameatball/scrcpy-relay/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/tunameatball/scrcpy-relay/releases/tag/v0.1.0
