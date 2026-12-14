[English](README.md) | 한국어

# 실제 환경 시험 도구

실제 Redroid 에 대고 중계기를 개발하면서 쓴 작은 프로브입니다. Python 프로브는 **스트림을 열기만** 합니다
(조작 메시지도, 입력도 기기에 보내지 않습니다). `emu_session.sh` 는 에뮬레이터에서 실제 앱을 움직입니다.
돌리기 전에 다른 사람이 보고 있지 않은지 확인하세요
(`docker compose exec relay /scrcpy-relay healthcheck` 가 `sessions=0 viewers=0` 을 보여야 합니다).
끝나면 공유 scrcpy 서버가 60초 뒤 스스로 멈춰야 합니다(중계기 로그의 `shared stop why=idle`).

| 파일 | 하는 일 |
|---|---|
| `emu_session.sh <name> <secs> <udp\|tcp> [raw\|flac\|opus]` | `emulator-5554`(root)의 앱을 씁니다: 앱 설정(prefs)에 전송 방식·소리 코덱을 넣고, `RELAY_HOST` 에 대고 보기 화면을 N초 연 뒤, 한 줄 요약과 중계기의 세션 줄(`ssh $RELAY_SSH docker logs` 로)을 찍습니다. 중계기에 이미 세션이 있으면 멈춥니다(`NOCHECK=1` 이면 확인을 건너뜀). |
| `probe_attach.py HOST PORT SECS [prefix]` | TCP 중계 길로 영상만 받는 두 번째 시청자: 따라잡기 부분(메타, GOP)과 실시간 프레임을 나눠 통계를 찍습니다. `prefix` 는 16진수입니다. |
| `probe_audio.py HOST PORT SECS prefix raw\|flac\|opus` | TCP 중계 길로 소리를 받아 코덱·설정 바이트, kbps, pts 틈을 찍습니다. `prefix` 는 16진수입니다. |
| `probe_udp_audio.py HOST PORT SECS prefix raw\|flac\|opus` | UDP attach. 처음 소리 패킷(0x22/0x27)의 머리를 찍어 처음 시작할 때의 코덱 순서를 확인합니다. `prefix` 는 16진수입니다. |

`emu_session.sh` 는 다음 환경 변수를 읽습니다:

| 변수 | 기본값 | 뜻 |
|---|---|---|
| `RELAY_HOST` | *(꼭 필요)* | 앱이 붙을 중계기 주소. |
| `RELAY_SSH` | `RELAY_HOST` | 중계기 컨테이너가 도는 호스트의 ssh 대상. |
| `RELAY_CONTAINER` | `scrcpy-relay` | 중계기 컨테이너 이름. 예시 `compose.yaml` 로 띄웠다면 `scrcpy-relay-relay-1` 입니다. |
| `OUT` | 지금 폴더 | 로그 `run-<이름>.log` 를 쓸 곳. |
| `PKG` | `io.github.tunameatball.scrcpyrelay` | 앱의 패키지 이름. |

앱은 arm64 로만 빌드하므로 에뮬레이터도 arm64 이미지여야 합니다(x86_64 에는 설치되지 않습니다).

메시지 형식은 [`protocol/PROTOCOL.ko.md`](../../protocol/PROTOCOL.ko.md)(영어: [`PROTOCOL.md`](../../protocol/PROTOCOL.md))에 있습니다.
