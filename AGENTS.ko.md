[English](AGENTS.md) | 한국어

# 기여자와 코딩 도우미를 위한 메모

scrcpy-relay 는 안드로이드 시스템(주로 Redroid)에 원격 접속하는 셀프 호스팅 도구 모음입니다. Go 중계기가 기기에서
공식 scrcpy-server 세션 하나를 돌리고 여러 시청자와 나눕니다: 브라우저 화면, 안드로이드 보기
앱, 그리고 한국어 입력을 위한 기기 안의 입력기. 참고용 코드로, 있는 그대로 공개합니다.

## 구성

- `relay/` — Go 중계기(`main.go` 에 모든 환경 변수가 있습니다). 웹 화면은 `relay/webui/dist` 에서 바이너리에 넣습니다.
- `web/` — TypeScript 브라우저 화면, 실행 의존성 없음. `relay/webui/dist` 로 빌드됩니다.
- `android/app` — Kotlin 보기 앱. `android/ime` — 기기 안 입력기(RemoteIme).
- `protocol/` — 통신 규약([`PROTOCOL.md`](protocol/PROTOCOL.md) 영어, [`PROTOCOL.ko.md`](protocol/PROTOCOL.ko.md) 한국어)과 세 언어가 함께 쓰는 시험 벡터.
- `tools/test/` — 실제 중계기용 프로브. `compose.yaml` — 최소 Redroid + 중계기 예시.

프로젝트를 고쳐 쓰려면(이름, 기본 주소, 화질, 소리, VPN, scrcpy 버전, 규약 칸)
[docs/CUSTOMIZING.ko.md](docs/CUSTOMIZING.ko.md) 를 보세요.

## 빌드와 시험

필요한 것: Go 1.27 이상과 libFLAC + libopus(pkg-config), Node(이미지는 node 26), JDK 17 과 Android SDK.

```bash
relay/scripts/fetch-scrcpy-server.sh        # scrcpy-server 를 받아 SHA-256 을 확인
(cd web && npm ci && npm run typecheck && npm test && npm run build)
(cd relay && go vet -tags nolibopusfile ./... && go test -tags nolibopusfile ./...)
#   libFLAC/libopus 가 없으면: 대신 -tags noaudioenc (raw 소리만), go vet/test/build 모두 같음
(cd android && ./gradlew testDebugUnitTest assembleDebug)
docker build -f relay/Dockerfile --target test .   # go vet 과 go test -race 를 돌리는 유일한 빌드
```

## 알아 두면 좋은 것

- 규약은 세 번 구현되어 있습니다(Go `relay/internal/proto`, TypeScript `web/src/proto.ts`,
  Kotlin `android/app/.../relay/RelayProtocol.kt`). `protocol/` 의 공용 벡터 때문에 한쪽만 바꾸면
  다른 언어의 시험이 실패하므로, 함께 바꾸는 편이 좋습니다.
- scrcpy-server 는 `relay/scripts/fetch-scrcpy-server.sh` 와 `relay/internal/scrcpy/scrcpy.go` 에서
  버전 하나(5.0.1)와 SHA-256 으로 고정되어 있습니다(앱의 `ScrcpyServer.kt` 도 버전을 적어 둠). jar 는 내려받을 뿐 커밋하지 않습니다.
- 보안 기본값은 일부러 닫혀 있습니다: 중계기는 앱 포트에도 웹 입구에도 인증이 없어서 `ALLOW_CIDR` 와 `WEB_ORIGINS` 는
  기본으로 비어 있습니다(설정하기 전에는 모든 연결과 모든 브라우저를 거절). compose 예시는 포트를
  모든 인터페이스에 열고, 누가 접속할 수 있는지는 `ALLOW_CIDR`(기본 비어 있음)가 정합니다. LAN 이나 VPN 안에서 쓰도록 만들었습니다(README "보안").
  진단 로그는 `LOG_UPLOAD=1` 일 때만 저장합니다. 브라우저는 묶음을 늘 보내고, 앱은 스위치가 켜져 있을 때만 보냅니다.
- 저장소 전체에 판 번호 하나, `VERSION`(앱·입력기·중계기·웹이 읽음). 판 올리기: `VERSION` 을 고치고,
  `CHANGELOG.md`·`CHANGELOG.ko.md` 의 `[Unreleased]` 내용을 새 판 아래로 옮긴 뒤 `vX.Y.Z` 로 태그합니다.
- 코드 주석과 로그 메시지는 대부분 한국어이고, 화면은 영어와 한국어입니다. 영어 식별자와 로그 키는
  바뀌지 않으며 grep 하기 좋습니다.
- 서명 키는 저장소에 없습니다. `README.ko.md` 의 "서명" 을 보세요.
- 문서는 같은 내용의 짝(`*.md` 영어, `*.ko.md` 한국어)으로 되어 있습니다. 둘 다 고치는 편이 좋습니다.
