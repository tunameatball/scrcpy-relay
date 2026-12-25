[English](PROTOCOL.md) | 한국어

# 중계기 프로토콜 (v1)

앱(폰)·브라우저와 중계기(`scrcpy-relay`) 사이의 약속. 아래 주소는 예시다(문서용 192.0.2.10, VPN 대역 10.0.0.0/24). 앱 코드(`android/app/…/relay/`)·웹(`web/src/proto.ts`)와 중계기(`relay/`)는 이 문서를 따른다.
바이트 꼴은 [vectors.json](vectors.json) 의 시험 벡터로 양쪽 시험이 함께 확인한다(`relay/` 에서 `go test ./internal/proto -run Vectors -update` 가 만든다).
정수는 모두 빅엔디언(scrcpy 와 같다).

> 상수(틀 type·플래그·코덱 id·상한·까닭 코드)의 원본은 [constants.json](constants.json) 이다. 중계기·앱·웹 시험이 각자 그 값과 같은지 본다.
> 예시 바이트는 [vectors.json](vectors.json)(중계기가 만들고 앱이 읽는다), [web_vectors.json](web_vectors.json)(웹), [audio_pieces.bin](audio_pieces.bin)(소리 조각).

## 누가 무엇을 하나

```
중계기 ──adb(같은 호스트)──────▶ Redroid adbd: jar 확인(필요하면 올리기)·공유 scrcpy 서버 하나 실행(tunnel_forward=true)
중계기 ──adb────────────────────▶ localabstract:scrcpy_<scid>  영상 → (소리) → 조작 순서로 연다
앱 ──TCP 192.0.2.10:27200───────▶ 중계기: HELLO(attach), 조작, 알림 (세션 하나에 하나)
브라우저 ──HTTPS 리버스 프록시──▶ 중계기: /ws 조작, /ws/media 미디어
브라우저 ──UDP 27201 (바로)─────▶ 중계기: /wt 미디어(WebTransport, 프록시를 거치지 않음)
중계기 ──▶ 앱  영상·소리:  tcp-relay 면 TCP 연결을 따로(ATTACH),  udp 면 UDP 27200
```

- **중계기가 공유 scrcpy 서버 하나를 띄우고, 클라이언트는 모두 거기에 붙는다**(아래 "공유 서버·attach"). 앱·브라우저는
  서버를 띄우지 않고 adb 도 쓰지 않는다. jar(`scrcpy-server-v5.0.1`, sha256 `764eb6f7…bc536`)를
  중계기 바이너리에 넣는다(go:embed). 띄울 때 Redroid `/data/local/tmp/scrcpy-server-v5.jar` 의 `sha256sum` 이
  다르거나 없으면 adb `sync:` SEND 로 올린다. 서버는 adb `shell,v2,raw:` 로 띄워 stdout·stderr·종료 코드를 따로 읽는다.
  그 서버를 끝내는 것도 중계기다(아래 "Hub").
- 중계기는 CNXN·OPEN·WRTE·OKAY·CLSE 를 쓴다. 기기가 adb 인증을 요구하면(`ro.adb.secure=1`) AUTH 도 쓴다: 20바이트 토큰을 자기 RSA-2048 키(`STATE_DIR/adbkey`, 권한 0600, 기기가 처음 요구할 때 만든다)로 서명해 답하고,
  모르는 키라고 하면 따로 연 연결로 공개 키를 보내 기기에 "USB 디버깅을 허용할까요?" 창을 띄우고 60초 기다린다. 창은 중계기 프로세스마다 처음 한 번, 그 뒤로는 시청자가 붙으려 할 때만 30초 이상 간격으로 띄운다.
  `ro.adb.secure=0`(Redroid)이면 AUTH 가 오지 않고, 키도 만들지 않으며, 바이트는 전과 같다. TLS(무선 디버깅 포트)는 지원하지 않는다. 로그: `adb auth ask addr= key=new|saved|memory fingerprint= wait_s=`,
  `adb auth allowed|allowed_once|not_allowed addr= ms=`(기기는 거절을 알려 주지 않아, 거절과 아직 누르지 않은 것이 같게 보인다), `adb key save_fail|mode=`. 키는 로그에 남기지 않는다. 지문은 허용 창에 보이는 것과 같은 공개 키의 MD5 다. 여는 서비스는
  `localabstract:scrcpy_<scid>`, `localabstract:rv-ime`(RemoteIme), `shell:`(서버 끝내기·화면 키보드 명령), `shell,v2,raw:`(jar 확인·서버 띄우기·로그 파일), `sync:`(jar·로그 올리기)이고,
  셸 명령은 모두 중계기 안의 고정 틀로 만든다(바뀌는 값은 검사한 scid·허용 목록 설정·로그 접두·이름·숫자뿐).
- 받는 연결은 `ALLOW_CIDR` 에서 온 것만(기본값 없음: 비어 있으면 모두 거절하고, 루프백에서 온 HEALTH 만 답한다).

## TCP 틀

TCP 연결의 첫 메시지와 조작 연결의 모든 메시지는 틀에 담는다: `type u8 | len u32 | payload[len]`. payload 는 1MiB 이하.

| type | 이름 | 방향 | payload |
|---|---|---|---|
| 0x01 | HELLO | 앱→중계기 | `"SRLY"` · ver u8(=1) · scid u32(=0) · prefix u16 · flags u8 · maxFps u8 · audioCodec u8 · maxSize u16 (아래 "HELLO attach"). flags bit2 attach 가 꼭 있어야 한다: 없는 HELLO 는 ERR `attach required` 로 답하고 닫는다 |
| 0x02 | OK | 중계기→앱 | session u32 · token u32 · udpPort u16 · name[64](NUL 채움) · videoCodec u32 |
| 0x03 | ERR | 중계기→앱 | 까닭(UTF-8). 그 뒤 연결을 닫는다 |
| 0x04 | ATTACH | 앱→중계기(새 연결) | session u32 · token u32 · stream u8(0 영상, 1 소리) |
| 0x05 | HEALTH | 아무나→중계기 | 없음. 답은 HEALTH_OK |
| 0x06 | HEALTH_OK | 중계기→ | `proto=1 adb=ok\|unreachable\|unauthorized\|key_error sessions=N adb_streams=N goroutines=N viewers=N shared=up\|down\|starting ime_link=up\|down ime_ver=N` (앱 첫 화면의 중계기 상태 줄이 proto·adb 를 본다) |
| 0x07 · 0x08 | W_HELLO · W_OK | 웹 | 웹 조작 길의 JSON 인사와 답(아래 "웹") |
| 0x10 | CTRL | 양쪽 | scrcpy 조작 소켓 바이트 그대로(앱→기기: 조작 메시지, 기기→앱: 기기 메시지) |
| 0x11 | PING | 앱→중계기 | t u64(앱 시각 ms). 1초마다. 15초(`IDLE_S`) 동안 아무것도 안 오면 중계기가 세션을 닫는다 |
| 0x12 | PONG | 중계기→앱 | PING 의 t 그대로 |
| 0x13 | STATS | 중계기→앱 | `k=v …` 한 줄(5초마다). 앱 Stats 줄 뒤에 붙인다 |
| 0x14 · 0x15 | W_LOG · EVENT | 웹 | 웹 로그 묶음, 중계기 알림(예약, 아래 "웹") |
| 0x16 | IME_SET | 시청자→중계기 | 1바이트: 0 끔, 1 켬. Redroid 화면 키보드(아래 "화면 키보드", 앱·웹 같음) |
| 0x17 | IME_STATE | 중계기→시청자 | `state=on\|off\|unknown want=on\|off by=… err=… remote=…` 한 줄(아래 "화면 키보드") |
| 0x1D | IME_EDIT | 시청자→중계기 | 원격 입력기 편집 op(아래 "원격 입력기") |
| 0x1E | IME_INFO | 중계기→시청자 | `ime=up\|down` 한 줄(아래 "원격 입력기") |
| 0x1F | RESYNC | 시청자→중계기 | why u8: 중계기에 GOP 를 다시 보내 달라고 한다(아래 "다시 맞추기"). attach OK 의 features bit0 이 선 중계기에만 |
| 0x18~0x1C | LOG_* | 앱→중계기 | 로그 올리기(아래 "로그 올리기") |

순서:
1. 앱이 조작 연결을 열고 flags bit2 attach 를 세운 HELLO 를 보낸다(adb 를 쓰지 않고 서버를 띄우지 않는다).
2. 중계기가 세션을 Hub 에 붙인다. 공유 서버가 없으면 띄우고 adb 로 영상·(소리)·조작을 연다(서버가 아직 listen 전이면 100ms 마다
   15초까지, 또는 서버 프로세스가 끝날 때까지 다시). 영상에서 더미 바이트·기기 이름 64B·코덱 u32 를 읽는다. 이름·코덱은 OK 로 돌려준다. 같은 기기 접두의 옛 세션이 있으면 먼저 닫는다. 실패하면 ERR.
3. tcp-relay: 앱이 새 TCP 연결 둘(소리면)을 열어 ATTACH. 중계기는 그 연결에 스트림을 scrcpy 꼴로 쓴다
   (영상은 코덱 뒤의 패킷들, 세션 메타·설정·GOP 부터; 소리는 코덱 u32 부터). 모두 TCP_NODELAY, 영상은 TCP_NOTSENT_LOWAT 32KiB.
   밀림(보내지 못한 바이트, 프레임이 중계기에 머문 시간)을 STATS 로 알린다. 시청자 대기열이 넘치면 그 시청자만 다음 키프레임까지 영상을 건너뛴다(아래 "Hub"). 다시 맞추기가 GOP 를 다시 보내면 그러지 않는다(아래 "다시 맞추기").
4. udp: 앱이 자기 UDP 소켓에서 중계기 UDP 포트로 U_HELLO 를 200ms 마다 보낸다. 중계기는 그 출발 주소로 U_HELLO_ACK 와 영상·소리를 보낸다.
   앱은 3초 안에 아무 UDP 도 못 받으면 tcp-relay 로 내려간다.
5. 조작 연결이 닫히면 중계기는 세션을 닫고 시청자를 Hub 에서 뗀다. 공유 서버는 다른 시청자를 위해 그대로 돈다(언제 끝내는지는 아래 "Hub").

## 공유 서버·attach

**Redroid 안 scrcpy 서버는 늘 하나.** 중계기가 그 서버를 띄우고 끝내며,
영상·소리를 붙은 시청자(앱·웹) 모두에게 나눠 보낸다. 앱은 adb 를 쓰지 않고 중계기에만 붙는다(udp·tcp-relay, 직접 연결 없음).

```
Redroid ─ scrcpy 서버 1개(scid 0x7fffXXXX) ─adb→ 중계기 Hub ─┬→ 시청자(앱 udp / tcp-relay)
                                                           └→ 시청자(웹 ws / wt)
```

### HELLO attach

HELLO flags **bit2 = attach** 가 꼭 있어야 한다: 시청자는 Hub 에 붙는다(없는 HELLO 는 ERR `attach required` 를 받고 닫힌다). payload 끝에 4바이트를 더한다:

| 자리 | 칸 | 뜻 |
|---|---|---|
| 0 | `"SRLY"` · ver u8(=1) · scid u32(=0) · prefix u16 · flags u8 | 지금 꼴. flags: bit0 소리 받기, bit1 udp, **bit2 attach**, **bit3 설정 적용**, **bit4 IME_STATE 받기**(아래 "화면 키보드"), **bit5 원격 입력기 길**(아래 "원격 입력기"), **bit6 따라잡기 그리기 규칙을 지킨다**(아래 "다시 맞추기"), **bit7 뒤에 설정 꼬리 8바이트가 있다**(아래 "설정 꼬리") |
| 12 | maxFps u8 | 30 또는 60 (서버 설정) |
| 13 | audioCodec u8 | **이 시청자가 받을 소리 꼴**(서버 설정 아님): 1 raw, 2 flac, 3 opus. 0 은 raw 로 본다. 4 이상은 ERR `bad_settings` |
| 14 | maxSize u16 | 0 = 원래 크기(웹용, 앱은 0) · 1280 · 960 (서버 설정) |

- 서버 설정은 maxFps·maxSize 와, 설정 꼬리의 비트레이트·코덱 선호다. 서버가 없으면 이 값으로 띄운다(허용 목록 밖이면 ERR `bad_settings`).
- 서버가 있으면 무시한다. 단 **bit3** 이 서 있고 값이 다르면 서버를 새 값으로 다시 띄운다(`own_if_alone` 시청자는 bit3 없이도 그럴 수 있다, "누구의 설정을 쓰나"). 이때 다른 시청자는 연결이 닫히고(ERR `settings_changed`) 스스로 다시 붙는다.
  앱의 화질 바꾸기가 이 길이다. 다른 시청자에게는 알림을 띄우지 않고 로그만 남긴다. **소리 꼴은 bit3 과 상관없이 서버를 다시 띄우지 않는다.**
- 소리: 공유 서버는 소리를 늘 **raw**(`audio_codec=raw`, audio_bit_rate 없음, 48kHz 스테레오 s16le, 패킷마다 1024 샘플 = 21.33ms
  = 4096B)로 잡는다. 시청자마다 audioCodec 으로 받을 꼴을 고른다. 중계기는 raw 를 그대로 주거나, 그 꼴을 고른 시청자 모두가 나눠 쓰는 인코더 하나(꼴마다)로
  바꿔 준다(아래 "소리 인코더"). 소리 꼴 때문에 서버를 다시 띄우지 않는다.
  bit0 은 "이 시청자에게 소리를 보낼지" 다(끄면 인코더를 만들지 않는다). tcp-relay 소리 연결은 코덱 u32(`raw`·`fLaC`·`opus`) 뒤 패킷 그대로(scrcpy 꼴),
  udp 는 아래 UDP 절(raw 는 AUDIO_PIECE, flac·opus 는 프레임 크기로 AUDIO·AUDIO_PIECE).

attach OK 는 지금 OK 꼴(session·token·udpPort·name[64]·videoCodec) 끝에 **maxFps u8 · audioCodec u8 · maxSize u16 · viewers u8** 을 더하고,
0 이 아니면 그 뒤에 **features u8** 을 붙인다(bit0: RESYNC 를 받는다, 아래 "다시 맞추기". 옛 앱은 viewers 까지만 읽는다. 나머지 비트는 설정 꼬리를 보낸 시청자에게만).
maxFps·maxSize 는 지금 서버 값, audioCodec 은 이 시청자가 실제로 받는 꼴(인코더를 못 만들면 — 이 빌드에 없음·초기화 실패 — 바란 꼴 대신 1 raw), viewers 는 자기를 넣은 수. 앱은 이 값으로 자기 설정 표시를 맞춘다.

### 설정 꼬리 (0.3.0~)

상수는 `constants.json` 의 `settings`, 바이트 보기는 `vectors.json` 의 `settings` 와 `web_vectors.json` 의 `w_hello_settings`·`w_ok_settings` 다. 모두 없어도 되는 것이다: 꼬리를 보내지 않는
시청자는 0.2.1 과 똑같은 바이트를 받고, 옛 중계기는 꼬리를 무시한다(그 OK 에는 bit1 이 없어 시청자가 안다). **예약한 칸과 비트는 0 으로 보내고, 받는 쪽은 무시한다.**

flags **bit7**(`HELLO_FLAG` = 128)이 선 HELLO attach 는 24바이트(`HELLO_ATTACH_SETTINGS`)다. 위 16바이트 뒤에:

| 자리 | 칸 | 뜻 |
|---|---|---|
| 16 | bitrate_kbps u32 | 바라는 영상 비트레이트. 0 은 중계기 기본값(`VIDEO_BIT_RATE_KBPS`, 8000). 2000~25000 밖이면 거절하지 않고 **가까운 끝 값으로 바꾼다**. 쓴 값은 OK 로 알리고, 지금 값과 견줄 때도 그 값으로 한다. 중계기 로그: `bitrate clamp id=… prefix=… want_kbps=N used_kbps=N` |
| 20 | 예약 u8 | 0 |
| 21 | codecs u8 | 시청자가 풀 수 있는 코덱: bit0 H.264(꼭, 없으면 ERR `bad_settings`), bit1 H.265 |
| 22 | codec_pref u8 | 0 자동, 1 H.264, 2 H.265. 모르는 값은 자동 |
| 23 | caps u8 | bit4(`CAP_OWN_IF_ALONE` = 16): 내 설정은 나 혼자일 때만 쓴다(아래) |

bit7 이 섰는데 24바이트보다 짧으면 ERR `short attach hello`. 24바이트 뒤의 것은 무시한다.

그런 시청자의 attach OK 는 features u8 뒤에 비트 차례로 이어진다:

| features 비트 | 바이트 | 뜻 |
|---|---|---|
| bit1(`OK_BITRATE`) | bitrate_kbps u32 · cap_supported u8 · n u8 · 인코더 이름(n 바이트) | 떠 있는 서버의 명령에 든 비트레이트(0 은 없다). cap_supported 0 은 이 인코더가 비트레이트를 무시한다는 뜻. n = 0 은 기기의 기본 인코더 |
| bit3(`OK_CODEC`) | codec_pref u8 · avail u8 · why u8 | 지금 코덱 선호. 이 중계기가 낼 수 있는 코덱(codecs 와 같은 비트). 지금 코덱을 고른 까닭: 0 자동, 1 사용자가 고름, 2 대신 고름(바란 것을 쓸 수 없다). 모르는 why 는 0 |
| bit5(`OK_PICK`) | pick u8 | caps bit4 를 보낸 시청자에게만: 0 own, 1 follow, 2 recent_change, 3 apply. 모르는 값은 follow |

bit1 과 bit3 은 늘 함께 온다. bit2·4·6·7 은 예약이고 보내지 않는다. 받는 쪽은 모르는 비트의 길이를 알 수 없으므로 거기서 읽기를 그친다. 잘렸거나 읽지 못한 칸은 없는 것으로 본다.

**코덱 고르기.** 시청자는 모두 한 스트림을 받는다. 그래서 중계기는 아래가 모두 맞을 때만 H.265 를 쓰고, 아니면 H.264 를 쓴다:

- 기기의 목록(`scrcpy` `list_encoders`)에 `(hw)` 로 적힌 H.265 인코더가 있거나, `VIDEO_ENCODER_H265` 로 이름을 정했다. 이름을 정하지 않았으면 Redroid 의 인코더가 있는 기기, 목록을 묻지 않거나(`VIDEO_ENCODER` 를 정함)
  한 번도 읽지 못한 기기는 H.264 그대로다. 이것과 `VIDEO_CODEC=h264` 가 `avail` 을 정한다.
- 붙은 시청자가 모두 codecs bit1 을 보냈다. 웹과 앱은 H.265 를 하드웨어로 풀 수 있을 때만 세운다. 꼬리가 없는 시청자는 H.264 만 받는 것으로 본다.
- codec_pref 가 1 이 아니고, H.265 가 실패한 적이 없다(아래).

고르는 때는 서버를 띄울 때, 인코더 목록을 읽은 뒤다. 떠 있는 H.265 를 풀지 못하는 시청자가 붙으면 H.264 로 다시 띄운다(`shared restart why=codec`). 다른 시청자는 디코더를 새로 만들어야 하므로
`settings_changed` 로 닫혀 되붙는다. 그 시청자가 나가도 바꾸지 않는다: 모두 나가 서버가 내려간 뒤 새로 뜨거나, 누가 설정을 바꿔 다시 띄울 때만 다시 고른다. `capture_reset`·`exit` 뒤에는 코덱이 그대로다.

H.265 서버가 5초(인코더 목록을 읽는 데 오래 걸렸으면 그만큼 줄여 짧으면 2초) 안에 뜨지 못하면 같은 띄우기 안에서 H.264 로 띄우고 시청자는 닫지 않는다. 띄우는 도중 adb 연결이 끊긴 것은 실패로
세지 않고, 같은 코덱으로 한 번 더 해 본다(`shared start_retry why=adb_lost`). 떠 있다가 실패하면(`ERROR: Capture/encoding error`, adb 연결은 살아 있는데 서버가 끝남, 키 간격의 두 배(적어도 5초, 그리고 60fps 로 그만큼의 프레임. 간격을 프레임 수로
세는 인코더가 많다) 동안 키프레임 없이 프레임만 옴) 시청자를 모두 `settings_changed` 로 닫고 H.264 로 띄운다. 그 뒤로는 서버가 내려갈 때까지 H.264 이고, 10분 안에 2번 실패하면 중계기를 다시 띄울 때까지 H.264 다.
풀 수 있다고 했는데 풀지 못한 시청자는 bit1 없이 되붙는다(웹: 탭을 닫을 때까지, 앱: 앱을 다시 켤 때까지).
로그 줄: `codec_switch from=h265 to=h264 why=start_fail|encoder_error|exit|no_key … fails=N off=true|false`, `shared codec_changed codec=… kicked=N`.

**누구의 설정을 쓰나.** 먼저 맞는 줄을 쓴다:

| 때 | pick | 결과 |
|---|---|---|
| bit3(사용자가 설정을 바꿨다) | apply | 그 시청자의 값 |
| 떠 있는 서버가 없다 | own | 그 시청자의 값 |
| caps bit4 가 없거나 다른 기기가 보고 있다 | follow | 지금 값 |
| 혼자지만, 다른 기기를 닫은 바꾸기 뒤 15초(`CHANGE_GUARD_MS`) 안이다 | recent_change | 지금 값 |
| 혼자다 | own | 그 시청자의 값 |

- "다른 기기" 에는 같은 기기의 옛 세션(접두가 같고 둘 다 앱이거나 둘 다 웹)을 넣지 않는다. 곧 닫힐 것이다.
- 15초는 두 기기가 번갈아 서버를 다시 띄우지 않게 한다: 바꾸기로 닫힌 기기는 곧 되붙는데, 그때 잠깐 혼자일 수 있다.
- 시청자의 값을 쓰는데 지금과 다르면 서버를 다시 띄우고 나머지는 `settings_changed` 로 닫는다. 다시 띄우지 않는 때: 비트레이트만 다른데 인코더가 그것을 무시할 때, 코덱 선호만 다르고
  코덱은 그대로일 때. 새 값은 적어 두고 다음에 띄울 때 쓴다.
- 꼬리가 없는 시청자는 fps 와 크기만 말한다. 그것을 바꾸면 지금 비트레이트와 코덱 선호는 그대로 두고, 서버를 띄우면 기본값을 쓴다.
- 시청자 쪽(웹·앱, 공용 표 `own_vectors.json`): 사용자가 고른 값은 기기에 기억하고, 사용자가 고를 때만 바꾼다. 사용자가 연 연결은 기억한 값을, 저절로 되붙기는 마지막 OK 의 값을 보낸다.
  그래서 따르던 시청자가 연결이 끊겼다는 까닭만으로 서버를 다시 띄우지 않는다. bitrate_kbps 0 과 codec_pref 0("자동")은 선호가 없다는 뜻이다: 비트레이트나 코덱만 다른 것은 다른 기기를 따르는 것으로
  보이지 않는다. 화면에는 "자동" 과 "H.264" 만 둔다. "자동" 이 될 때마다 이미 H.265 를 쓰기 때문이다.

### 소리 인코더 (relay/internal/audioenc)

쓰는 꼴마다 인코더 하나를 두고 그 꼴을 고른 시청자 모두에게 같은 패킷을 나눈다. 그 꼴의 마지막 시청자가 나가면 인코더를 멈춘다(다시 붙으면 새로 만든다).
나오는 패킷은 scrcpy 서버가 그 코덱으로 내는 꼴과 같다: 소리 스트림의 첫 u32 = 코덱 id, 다음 **설정 패킷 하나**(scrcpy 머리 config 비트, pts 0),
그 뒤 프레임마다 패킷 하나(머리 12B: pts µs · 크기). 늦게 붙는 시청자도 코덱 → 설정 패킷을 먼저 받는다(Hub 기억).

| 꼴 | 코덱 id | 설정 패킷(데이터) | 프레임 | 라이브러리 |
|---|---|---|---|---|
| flac (2) | `0x666c6163` `fLaC` | **42B** = `66 4c 61 43` · `80 00 00 22`(STREAMINFO, 마지막 블록 비트) · STREAMINFO 34B: `04 00 04 00`(블록 1024/1024) · `00 00 00 00 00 00`(프레임 크기 모름) · `0b b8 02 f0 00 00 00 00`(48000Hz·2채널·16비트·길이 모름) · MD5 0×16 | 1024 샘플(21.33ms), 압축 단계 0, 고정 블록 | xiph libFLAC(cgo, 정적) |
| opus (3) | `0x6f707573` `opus` | **19B** OpusHead(RFC 7845): `"OpusHead"` · `01` · `02` · pre-skip `78 00`(120 샘플 LE) · `80 bb 00 00`(48000 LE) · 이득 `00 00` · 배치 `00` | 480 샘플(10ms), RESTRICTED_LOWDELAY, 128kbps(VBR) | xiph libopus + hraban/opus(cgo, 정적) |

- FLAC 설정 패킷은 MediaCodec `csd-0`·WebCodecs `description` 에 그대로 넣는 꼴이다. **scrcpy 서버 자신은 다르다**: scrcpy 5.0.1 jar 의
  `Streamer.fixFlacConfigPacket` 은 `fLaC`·블록 머리를 떼고 STREAMINFO 34B 만 보낸다(FFmpeg 의 extradata 꼴, jar 바이트코드로 확인).
  중계기는 그 34B 앞에 `fLaC 80 00 00 22` 를 붙인 42B 를 보낸다. 받는 쪽은 42B 를 그대로 쓰면 된다(34B 가 오면 앞에 8B 를 붙이면 같다).
- Opus 설정 패킷은 scrcpy 와 같다(`fixOpusConfigPacket` 이 Android 인코더 출력 `AOPUSHDR`·길이를 떼고 남기는 OpusHead). 앱은 10~11번 바이트(pre-skip 120)로
  csd-1(코덱 지연 2.5ms)을, 80ms 로 csd-2 를 만든다. 풀면 처음 120 샘플을 버려야 입력과 줄이 맞는다(시험으로 확인: 가장 잘 맞는 늦음 120, SNR 33dB).
- pts: 인코더는 raw 패킷의 pts 에서 **샘플 수로 이어 센다**(10ms 프레임은 정확히 10000µs 씩). raw pts 가 그렇게 센 값과 50ms 넘게 어긋나면(소리 끊김·서버를
  다시 띄움) 그 raw pts 로 다시 센다. Opus 는 그때 10ms 가 못 된 남은 샘플을 버린다. 서버를 다시 띄워도 인코더·설정 패킷은 그대로라 받는 쪽 디코더는 이어 푼다
  (코덱 u32 만 한 번 더 온다 — tcp-relay 는 같은 코덱이면 넘긴다).
- FLAC 늦음: libFLAC 은 블록 + 1 샘플이 모여야 그 블록을 내놓는다(스트림 끝을 알아보려는 OVERREAD). 그대로면 프레임마다 21.33ms 늦어, 처음에 0 샘플 하나를
  먼저 넣는다. 그래서 raw 패킷 하나가 오면 곧바로 프레임 하나(앞 패킷의 마지막 샘플 + 이번 패킷의 1023 샘플)가 나오고, 첫 프레임은 0 샘플로 시작하며,
  프레임 pts 는 그 첫 샘플의 것(raw pts − 20µs)이다. 받는 쪽에서 달라지는 것은 없다(한 샘플 늦음).
- Opus 늦음: raw 21.33ms 를 10ms 로 다시 자르며 남는 샘플(0~470)을 기다리는 늦음(평균 약 5ms) + 프레임 10ms + lookahead 2.5ms.
- 인코더는 Hub 의 소리 읽기를 막지 않는다: raw 패킷을 인코더 고루틴 앞 64칸(1.4초)에 넣고, 넘치면 그 raw 패킷을 버린다(로그 `<꼴>_enc drop first=1`).
- 로그: 만들 때 `flac_enc block=1024 level=0 lib="libFLAC 1.4.3"`, `opus_enc kbps=128 frame_ms=10 app=restricted_lowdelay pre_skip=120 lib="libopus 1.6.1"`,
  멈출 때 `<꼴>_enc stop blocks=N enc_ms=N out_bytes=N drop_n=N`, 못 만들면 `<꼴>_enc start_fail err="…" (viewer gets raw)`.
- 빌드: cgo 가 꺼졌거나 `noaudioenc` 태그면 인코더가 없다(flac·opus 를 바란 시청자는 raw, OK 의 audioCodec 1). 맥에서 중계기를 띄울 때 C 라이브러리 없이 쓰는 길이다.

### Hub (중계기가 갖는 것)

| 무엇 | 규칙 |
|---|---|
| 서버 소유 | 첫 attach 가 오면 띄운다(jar sha256 확인·필요하면 push, 고정 명령: `relay/internal/scrcpy/scrcpy.go` 의 `startTemplate`). 마지막 시청자가 나가면 **60초(`SharedIdle`)** 뒤 끝낸다(그 사이 다시 붙으면 그대로 쓴다). scid 는 `0x7fff<<16 | 무작위` 다(시청자 접두는 0~0x7ffe 라 겹치지 않는다) |
| 서버 출력 | 줄마다 로그로 남긴다. `Video capture reset`·`DisplayMonitor: A -> B`(A≠B)·서버 끝남이면 서버를 다시 띄운다. 시청자 연결은 그대로 두고 새 서버의 패킷(새 세션 메타·설정·키프레임)을 이어서 보낸다 |
| 늦게 붙는 시청자 | 마지막 세션 메타, 마지막 설정 패킷(SPS/PPS), **마지막 키프레임부터 지금까지(GOP, 상한 12MB — 25Mbps × 키 간격 2.5초가 7.8MB 이고, 평균을 넘는 장면의 몫을 더 둔다)** 를 먼저 보낸다. 소리는 코덱과 (그 꼴에 있으면) 설정 패킷만 먼저 보낸다 |
| 시청자별 대기열 | 시청자마다 따로 보낸다(전송·pace·NACK·FEC). 대기열의 실시간 패킷이 **2초 또는 4MB** 를 넘으면(붙을 때 먼저 넣은 GOP 는 셈에 넣지 않는다) 그 시청자만 다음 키프레임까지 영상을 건너뛰고(`skip_to_key_n`, bit6 시청자는 대신 GOP 를 다시 받을 수 있다 — "다시 맞추기"), 소리는 넘친 만큼 버린다. 다른 시청자는 막히지 않는다 |
| 조작 | 모든 시청자의 CTRL 을 조작 소켓 하나에 차례로 넣는다(한 틀이 끝까지 들어간 뒤 다음 틀). 기기→앱 메시지는 버린다(클립보드를 쓰지 않음) |
| 상한 | 시청자 3(대역폭 기준). 넘으면 ERR `too_many_viewers` |
| 같은 접두 | 같은 prefix 의 attach 가 오면 옛 시청자를 닫는다 |

중계기 구현 세부(relay/internal/hub):

- 기억(GOP): 세션 메타가 오면 GOP·영상 설정을 비운다(새 영상). 설정 패킷은 이어 온 것끼리 묶어 마지막 묶음을 둔다. 키프레임(scrcpy key 비트
  또는 IDR NAL 5 — Redroid 는 key 비트를 세우지 않는다)이 오면 GOP 를 그것부터 다시 시작하고, 12MB 를 넘으면 다음 키프레임까지 GOP 를 두지 않는다(`gop_overflow_n` +1).
  소리는 코덱 u32 와 소리 트랙마다 마지막 설정 패킷(raw 엔 없다, flac·opus 는 인코더 헤더)만 둔다. 서버를 다시 띄우면 기억을 모두 비운다.
- 붙을 때: 세션 메타 → 영상 설정 → GOP 를 먼저 넣는다. GOP 가 없으면 그 시청자는 다음 키프레임까지 P 프레임을 받지 않는다(풀 수 없다, 건너뛰기 횟수에는 넣지 않는다).
  소리는 코덱 u32 → 설정 패킷. tcp-relay 소리 연결의 첫 4바이트는 늘 코덱이다. 다시 띄운 서버가 같은 코덱을 다시 보내면 넘기고,
  다른 코덱이면 그 tcp 시청자를 닫는다(ERR `audio_codec_changed`).
- 대기열(시청자마다 영상·소리 따로): 대기열에 든 때부터 2초 또는 4MB 를 넘으면 영상은 세션 메타·설정만 남기고 버린 뒤 다음 키프레임부터(`skip_to_key_n` +1,
  버린 패킷은 `relay_drop_n`), 넘치게 한 것이 키프레임이면 그것부터 바로. 소리는 코덱·설정을 남기고 오래된 프레임부터 버린다.
- 다시 띄우기: 옛 서버의 adb 를 닫고 끝낸(`shared server_kill`) 다음 새 scid 로 띄운다(서버가 둘이 되지 않게). 1분에 5번을 넘으면 그만두고
  시청자를 모두 닫는다(ERR `shared_restart_loop`, 로그 `shared stop why=restart_loop`). 띄우기에 실패하면 붙어 있던 시청자를 닫는다(ERR `shared_start_failed`),
  붙으려던 시청자는 ERR `shared_start: <까닭>`(기기가 답하지 않으면 `shared_start: adb_unreachable: …`, 답은 하지만 중계기의 키를 허용하지 않았으면 `shared_start: adb_unauthorized: …`,
  중계기가 자기 키 파일을 읽지 못하면 `shared_start: adb_key: …`. 경로와 까닭은 중계기 로그 `adb key read_fail err=` 에만 남긴다).
- 느린 기기(0.3.2 부터): 시청자는 서버가 뜨기를 앱 11초, 웹 17초까지 기다린다(앱·웹이 답을 기다리는 12초·20초보다 조금 짧다). 넘으면 ERR `shared_start_failed: starting` 을 보내고
  띄우기는 계속한다. 받은 쪽은 스스로 다시 붙어 같은 띄우기를 이어서 기다린다. 앞부분이 옛 코드인 것은 0.3.1 까지의 웹이 그 코드에서만 스스로 다시 붙기 때문이다.
  로그 줄: `hub join_wait_over viewer=<세션 id> prefix=… wait_ms=… state=starting`.
- 끝내기: adbd 에 새 연결을 짧게 열어 `shell:` 로 고정 명령 하나 `n=$(pgrep -f '[s]cid=<scid>' | wc -l); pkill -f '[s]cid=<scid>'; echo n=$n exit=$?` 를 돌린다
  (바뀌는 값은 16진 8자리로 검사한 scid 뿐). 3초(`KillTimeout`) 안에 끝나고, SIGTERM 때는 Shutdown 이 그만큼 기다린다.
- 영상 인코더: 서버를 처음 띄우기 전에 기기에 한 번 묻는다(`list_encoders=true cleanup=false`. `cleanup=false` 가 없으면 서버가 자기 jar 를 지운다). 목록에
  `OMX.redroid.h264.encoder` 가 있으면 명령에 `video_encoder=OMX.redroid.h264.encoder` 를 넣고 `video_codec_options` 는 넣지 않는다. 없으면 `video_encoder` 를 빼고
  `video_codec_options=i-frame-interval:float=2.5` 를 넣는다. `VIDEO_ENCODER`·`VIDEO_KEY_INTERVAL_S` 가 이것보다 앞선다. 띄우기에
  실패하면 다시 묻는다. 목록이 8초 안에 오지 않거나 H.264 인코더가 하나도 없으면 아래에서 먼저 맞는 것을 쓴다(0.3.1 부터. 0.3.0 은 늘 Redroid 의 이름을 썼다): 이 기기의 지난 목록에서 고른 것,
  기기가 adb 연결 답(CNXN)에 밝힌 `ro.product.name` 이나 `ro.product.device` 가 `redroid` 로 시작하거나 (0.3.2 부터) `getprop ro.hardware` 가 `redroid` 면 Redroid 의 이름, 위와 같은 기기의 기본 H.264 인코더.
  8초는 모두 합친 시간이다(0.3.2 부터): `getprop` 없이 앞의 둘로 정해지면 목록을 3초만 기다리고, 아니면 목록 7초와 `getprop` 1초까지. 그 뒤로도 1분까지 더 읽는다. 늦게 온 목록은 떠 있는 서버를 건드리지 않고 다음에 띄울 때 쓴다.
  늦게라도 오지 않으면 다음에 띄울 때 다시 묻는다. 목록 없이 띄우다 실패하면, 목록을 읽을 때까지 지난 목록에서 고른 것과 Redroid 의 이름을 다시 쓰지 않는다. 로그 줄: `encoder list late ms=… ok=true|false use=next_start`, `encoder pick name=<이름>|default source=list|late|seen|product|hardware|unread ms=… h264="<이름>:<hw|sw|hybrid> …" h265="…"`.
  H.265 면 명령에 `video_encoder=<이름> video_codec=h265` 를 넣는다.
- 로그 줄(더함): `shared start scid=7fffXXXX fps=60 audio_codec=raw max_size=0 ms=… jar_pushed=true|false name="…" why=first|settings|own|codec|capture_reset|exit encoder=<이름>|default bitrate_kbps=N cap=true|false codec=h264|h265 codec_why=0|1|2`,
  `shared restart why=capture_reset|exit scid=<옛 scid> viewers=N line="…"|code=N|err="…"`, `shared restart why=settings|own from="fps=60 max_size=0 bitrate_kbps=8000 codec_pref=auto" to="…" kicked=N`(own: 혼자인 시청자가 자기 설정을 가져왔다),
  `hub join_pick viewer=<session id> prefix=… web=true|false why=own|follow|recent_change|apply others=N mine="…" used="…" restart=true|false`(붙을 때마다),
  `shared stop why=idle idle_s=60|shutdown|restart_loop`, `shared server_kill scid=… result=ok|none|fail n=… ms=… err=…`(ok 끝냄, none 맞는 프로세스 없음, fail adb 오류·시간 초과·이상한 출력, n = 끝내기 전 개수),
  `shared out scid=… stream=stdout|stderr line="…"`(서버 출력 줄마다), `shared exit scid=… code=N`, `shared start_fail why=… fps=… err="…"`,
  `hub reject viewer=<session id> prefix=… reason=too_many_viewers viewers=N`.
- `SharedIdle` 은 환경변수 `SHARED_IDLE_S`(기본 60)로 바꿀 수 있다.

### 로그 올리기 (27200 TCP, 한 연결에 요청·답 여러 번)

선택 기능이다: 중계기는 `LOG_UPLOAD=1` 일 때만 받고, 아니면(기본) 첫 LOG_* 틀에 `ERR "log upload disabled"` 를 보내고 닫는다. 앱도 설정에서 켜야 보낸다.
웹 `W_LOG` 는 올리기를 끈 중계기에서 `LOG_INFO size=0` 으로만 답받는다(묶음은 버린다).

중계기가 기기 안 `viewer-logs/<접두>/` 에 파일을 쓴다. 연결을 열고 아래 틀을 차례로 보내며
답을 기다린다. 끝나면 닫는다.

| type | 이름 | 방향 | payload |
|---|---|---|---|
| 0x18 | LOG_STAT | 앱→ | prefix u16 · nameLen u8 · name |
| 0x19 | LOG_INFO | →앱 | size i64(없으면 −1) · dirTotal u64 · serverMs u64(중계기 벽시계 ms) |
| 0x1A | LOG_PUT | 앱→ | prefix u16 · nameLen u8 · name · offset u64 · data(나머지, 512KiB 이하) → `<name>.part` 의 offset 에 쓴다(0 이면 새로). 답 LOG_INFO(size = .part 크기) |
| 0x1B | LOG_COMMIT | 앱→ | prefix u16 · nameLen u8 · name · mode u8 · expect i64. mode 0 바꾸기(`.part` → name), mode 1 이어 붙이기(name 의 지금 크기가 expect 일 때만 `.part` 를 뒤에 붙인다, 아니면 ERR `mismatch <size>`, .part 는 지운다). 답 LOG_INFO(size = name 크기) |
| 0x1C | LOG_MARK | 앱→ | prefix u16 · line(UTF-8, 한 줄, 512B 이하) → marks.log 에 한 줄 덧붙인다. 답 LOG_INFO |

- prefix 는 0x0000~0x7ffe. 폴더는 `viewer-logs/<16진 4자리>/`, 웹은 `viewer-logs/web-<16진 4자리>/` 다.
- name 허용: `active.log.gz`, `meta.txt`, `marks.log`, `[A-Za-z0-9._-]{1,64}\.gz`(닫힌 조각). `/`·`..`·숨은 이름은 안 된다(ERR `bad_name`).
- 상한: 파일 하나 **32MB**, 접두 폴더 합계 **256MB**. 넘으면 ERR `too_big` 를 보내고 중계기 로그에 남긴다.
- 지우기는 없다(올린 것은 지우지 않는다). `.part` 는 COMMIT 이나 다음 PUT offset 0 이 덮는다.
- 시계: LOG_INFO 의 serverMs 와 요청·답 왕복으로 앱이 `Clock` 줄을 남긴다.

중계기 구현 세부(relay/internal/logup):

- 첫 틀이 LOG_* 인 연결은 로그 연결이다. 답을 보낸 뒤 30초 안에 다음 틀이 없으면 닫는다. **오류는 ERR 를 보내고 연결을 닫는다**(TCP 틀 규칙) —
  앱은 새 연결로 STAT 부터 다시 한다. ERR 까닭: `bad_frame`(모르는 꼴·짧음·PUT data 512KiB 넘음·COMMIT mode 2 이상), `bad_prefix`(0x7ffe 넘음),
  `bad_name`, `bad_line`(빈 줄·512B 넘음·UTF-8 아님·CR/LF/NUL), `mismatch <크기>`, `no_part`(COMMIT 할 `.part` 가 없음), `exists`(이미 있는 이름에 크기가 다른 COMMIT mode 0), `too_big`,
  `adb_unreachable`, `adb_fail`(셸·sync 실패).
- name: 위 허용 목록에서 닫힌 조각은 **첫 글자가 영숫자**여야 한다(`.`·`-` 로 시작하면 숨은 이름·셸 옵션이 되어 막는다). `..` 이 든 이름도 막는다.
  STAT·PUT·COMMIT 모두 같은 검사. `.part` 이름을 직접 쓸 수는 없다.
- LOG_STAT: size = name 크기(없으면 −1), dirTotal = 접두 폴더의 모든 파일(`.part` 포함) 합계.
- LOG_PUT: offset 0 이면 `.part` 를 data 로 새로 쓴다. offset 이 `.part` 크기와 같으면 이어 쓰고, 작으면 offset 으로 자른 뒤 이어 쓴다(답을 못 받은 다시 보내기가
  같은 결과). 크면 ERR `mismatch <.part 크기, 없으면 -1>`. 쓴 뒤 크기가 32MB 를 넘거나 폴더 합계가 256MB 를 넘으면 쓰지 않고 `too_big`.
- LOG_COMMIT mode 0: `.part` 를 name 으로 옮긴다. 덮는 것은 `active.log.gz`·`meta.txt` 뿐이고, 그 밖의 이름이 이미 있으면 크기가 같을 때는 다시 보낸 것으로 보고(`.part` 를 지우고 OK), 다르면 ERR `exists`. mode 1: name 이 없으면 크기 0 으로 본다. 크기가 expect 가 아니면 `.part` 를 지우고
  ERR `mismatch <name 크기, 없으면 -1>`, 맞으면 `.part` 를 name 뒤에 붙이고 지운다. 붙인 크기가 32MB 를 넘으면 `too_big`(`.part` 는 둔다).
- LOG_MARK: line + "\n" 을 marks.log 뒤에 붙인다. 답 size = marks.log 크기.
- 방법: 앱이 보낸 바이트(data·line)는 셸 명령에 넣지 않는다. adb `sync:` 로 `<경로>.in`(중계기의 임시 파일)에 올린 뒤 고정 틀
  `cat '<.in>' >> '<대상>' && rm -f '<.in>' && stat -c %s '<대상>'` 으로 붙인다. 그 밖의 틀: `stat -c '%s %n' '<폴더>'/* 2>/dev/null; echo end`(크기 목록),
  `mkdir -p '<폴더>'`, `truncate -s <수> '<.part>'`, `mv '<.part>' '<name>' && stat -c %s '<name>'`, `rm -f '<.part>'`(mismatch 때만).
  틀 안의 값은 검사한 접두·이름으로 만든 경로와 중계기가 센 수뿐이다. 지우는 것은 `.in`·`.part` 뿐, 올린 파일은 지우지 않는다.
- 로그 줄: 연결마다 `logup end from=… ops=N put_bytes=N ms=N err=-|"까닭"`, 상한이면 `logup too_big from=… prefix=… name=… size=… total=… max_file=… max_dir=…`.
- 시험 벡터 `log`(payload): stat·put·commit_append·mark·info.

### 지표 칸 (더하기만)

- HEALTH_OK 에 `viewers=N shared=up|down|starting` 을 더한다.
- STATS(시청자마다 5초)에 `viewers=N skip_to_key_n=N gop_ms=N gop_bytes=N gop_overflow_n=N` 을 더한다. gop_ms 는 이 시청자가 붙을 때 먼저 보낸 GOP 길이,
  gop_bytes 는 지금 기억한 GOP 크기, gop_overflow_n 은 공유 서버가 GOP 를 상한에 걸려 버린 누적 횟수다.
- STATS 끝에 소리 칸: `aud_codec=raw|flac|opus|off aud_enc_us_avg=N aud_enc_us_max=N aud_enc_kbps=N`. 이 시청자가 받는 꼴(소리를 끄면 off),
  지난 STATS 뒤로 raw 블록(21.33ms)마다 부호화에 걸린 시간의 평균·최대(µs, 인코더 하나를 나눠 쓰는 시청자는 같은 값, raw 는 0),
  받은 소리 데이터(scrcpy 머리·UDP 머리 제외)의 kbps(raw 는 1536 안팎).
- STATS 끝에 원격 입력기 칸: `ime_link=up|down ime_ver=N ime_edit_n=N ime_edit_drop_n=N`. 입력기 길, 붙은(마지막으로 본) 입력기 versionCode(모르면 0),
  이 세션이 보낸 IME_EDIT 수와 넘기지 못한 수(누적, 세션 끝 줄의 같은 이름 칸과 같다).
- 중계기의 1분 `stats` 로그 줄에 `viewers=N shared=up|down gop_overflow_n=N` 을 더한다.
  줄 맨 끝에 원격 입력기 칸: ` ime_link=up|down ime_ver=N ime_up_n=N ime_down_n=N ime_reject_n=N ime_edits_n=N`(뒤 넷은 지난 줄 뒤로 센 수: 붙음·끊김·nonce 확인 거절·넘긴 편집).
  소리 인코더가 돌면 꼴마다 ` enc_<flac|opus>_cpu_pct=N.NN enc_<flac|opus>_viewers=N` 을 더 붙인다(부호화에 쓴 시간 / 지난 1분, 코어 하나 기준 %. 없으면 칸도 없다).
- 공유 서버 로그 줄: `shared start scid=… fps=… audio_codec=… ms=…`, `shared restart why=capture_reset|settings|own|codec|exit`, `shared stop why=idle idle_s=60`.
- 세션 줄(세션은 모두 attach): 시작 `session start id=… prefix=… scid=00000000 mode=udp|tcp audio=… from=… attach=1 fps=60 max_size=0 audio_want=raw|flac|opus apply=true|false`
  (설정 꼬리가 있으면 ` want_bitrate_kbps=N want_codecs=N want_codec_pref=N own=true|false` 도, 웹은 맨 뒤에 ` web=1 client="…"`),
  준비 `session id=… ready name="…" codec=… attach=1 fps=60 max_size=0 audio=raw viewers=N gop_ms=N bitrate_kbps=N codec_pref=auto|h264|h265`,
  끝 줄 뒤에 ` attach=1 skip_to_key_n=N drop_n=N gop_ms=N` 을 더한다.
  STATS 의 `relay_drop_n` 은 그 시청자에게서 실제로 버린 패킷 수(영상 건너뛰기 + 소리 넘침)다.
  attach 설정이 허용 목록 밖이면 세션을 만들지 않고 `reject hello from=… prefix=… reason=bad_settings …`, attach 플래그가 없는 HELLO 는 `reject hello from=… prefix=… reason=attach_required`.
  서버를 다시 띄우는 중의 CTRL 은 버린다(조작 소켓 쓰기 오류는 세션마다 첫 번만 `ctrl_drop err="…"`).

#### 중계기 로그

있는 줄의 칸은 끝에만 더하고 차례는 바꾸지 않는다. 자주 나는 사건 줄은 첫 번과 그 뒤 10초에 한 줄로 묶고 사이의 수를 `n=` 에 센다.

- 줄 머리: `2026-12-12T15:36:13.431+00:00 `(날짜·밀리초·시간대). 시간대는 환경 변수 `TZ` 로 정한다
  (compose 기본 `UTC`. scratch 이미지라 바이너리에 time/tzdata 를 넣었다. TZ 가 없으면 `+00:00`). 로그는 컨테이너의 stdout/stderr 로 나간다
  — `docker compose logs relay` 로 본다.
- 1분 `stats` 줄 끝(지난 1분 창): ` src_fps=… src_kbps=… src_gap_n=… src_gap_max_ms=… src_arr_max_ms=… src_big_n=… key_n=… key_int_max_ms=… udp_in_unknown_n=… udp_in_bad_n=… ctrl_drop_n=…`.
  `src_*` 는 공유 서버 영상 원천: `src_gap_n` = pts 틈 100ms 초과 수(웹 Stats `src_gap_n` 과 같은 정의 — 화면이 그대로면 scrcpy 가 100ms 마다 앞 프레임을 다시 낸다),
  `src_gap_max_ms` = pts 틈 최대, `src_arr_max_ms` = 중계기가 adb 에서 읽은 도착 틈 최대(pts 틈은 작은데 이것만 크면 인코더가 아니라 adb·중계기 앞이 늦었다),
  `src_big_n` = 둘 중 하나가 500ms 넘은 수, `key_int_max_ms` = 키프레임 도착 간격 최대. 세션 메타(새 영상·새 서버) 뒤 첫 패킷은 틈으로 세지 않는다.
  `udp_in_unknown_n` = 모르는 세션 id 의 앱 UDP(끝난 세션의 늦은 NACK·PING), `udp_in_bad_n` = 꼴·버전·출발 대역이 틀린 UDP, `ctrl_drop_n` = 공유 서버를 다시 띄우는 중이라 버린 CTRL 틀.
- 1분 `proc` 줄(stats 다음 줄): `proc rss_mb= heap_mb= heap_sys_mb= go_sys_mb= gc_n= gc_pause_ms_max= goroutines= threads= fds= cpu_pct= maj_flt= host_udp_in_err= host_udp_rcvbuf_err= host_udp_sndbuf_err=`.
  rss·threads·cpu·majflt 는 /proc/self, heap·gc·고루틴은 runtime/metrics(세계를 멈추지 않는다). `heap_mb` = 살아 있는 힙 객체, `heap_sys_mb` = 힙에 잡은 것 모두, `go_sys_mb` = Go 런타임이 잡은 것 모두.
  `gc_n`·`gc_pause_ms_max`(히스토그램 칸 위 경계)·`cpu_pct`(코어 하나 기준)·`maj_flt`·`host_udp_*`(/proc/net/snmp Udp InErrors·RcvbufErrors·SndbufErrors — host 망이라 호스트 전체 값)는 지난 줄 뒤로. 없으면 -1.
- 시작 줄 `udp rcvbuf_kb=… sndbuf_kb=… want_rcv_kb=1024 want_snd_kb=4096 set_err=-|"…"`(앱 UDP 27200 의 실제 소켓 버퍼, 호스트 rmem_max·wmem_max 로 깎인다).
- 세션 1분 줄(세션마다, 5초 STATS 와 따로 돈다): `session id=… stats mode=tcp|udp|ws|wt secs=… kbps=… pkts=… nack_n=… resent_n=… nack_miss_n=… age_max_ms=… unsent_max=… pace_wait_ms=…
  udp_send_err_n=… udp_stray_n=… ctrl_n=… rtt_n=… rtt_min_ms=… rtt_avg_ms=… rtt_max_ms=…`(rtt_*: 앱이 UDP 로 알린 왕복. TCP·브라우저·0.2.x 앱은 `rtt_n=0` 과 `-`), attach 면 뒤에 ` drop_n=… skip_to_key_n=… q_v_max_kb=… q_a_max_kb=… viewers=… src_fps=… …(위 src_* 와 같은 칸, 이 시청자가 받는 동안)`.
  모두 지난 줄 뒤로의 델타·최대다(STATS 의 `relay_nack_n`·`relay_resent_n` 은 누적이니 헷갈리지 말 것). `q_*_max_kb` = 시청자 대기열(실시간 패킷)이 가장 컸을 때.
  `pace_wait_ms` = 앱 UDP 속도 맞추기(PACE_MBPS)로 잔 시간 합. `mode` 는 웹이면 지금 미디어 길(ws·wt).
- 끝 줄: `age_max_ms`·`unsent_max` 는 **세션 전체 최대**다. UDP 길도 나이를 잰다(adb 에서 읽은 때부터 샤드를 다 보낸 때까지).
  끝에 ` prefix=… ctrl_err=-|"…" idle_ms=… last_ctrl_ms=… last_udp_ms=… ctrl_n=… nack_miss_n=… nack_bad_n=… pace_wait_ms=… udp_send_err_n=… udp_stray_n=… udp_hello_bad_n=… udp_addr_change_n=… ime_edit_n=… ime_edit_drop_n=… rtt_n=… rtt_min_ms=… rtt_avg_ms=… rtt_max_ms=…`,
  attach 면 그 뒤에 ` src_fps=… …`(붙은 동안 전체). `reason=app_closed` 는 그대로이고 실제 까닭은 `ctrl_err`(조작 길 읽기 오류: `"EOF"`, `"…connection reset by peer"`,
  웹이면 WS close code 가 든 글). `idle_ms`·`last_ctrl_ms`·`last_udp_ms` = 끝날 때 마지막으로 무엇이든·조작 길 틀(PING 포함)·앱 UDP 를 받은 뒤 ms(-1 = 받은 적 없음). `ctrl_n` 은 CTRL 틀만 센다.
- 앱 UDP 사건 줄: `session id=… udp send_err to=… err="…" n=… total=…`(WriteToUDP 오류), `udp addr_change from=… to=… gap_ms=… n=…`(새 주소의 U_HELLO — 망 바뀜, gap_ms = 옛 주소에서 마지막으로 받은 뒤),
  `udp hello_reject from=… reason=token|short n=…`(토큰 값은 남기지 않는다), `udp stray from=… cur=… type=… n=…`(기억한 주소가 아닌 곳의 U_PING·NACK — U_HELLO 없이 주소가 바뀜),
  `udp read_err err="…" n=…`(세션 밖). `nack_miss_n` = NACK 한 프레임이 다시 보내기 기억(1초·256 프레임)에서 이미 빠졌다.
- 시청자 대기열 넘침: `session id=… viewer_overflow kind=video|audio q_kb=… q_age_ms=… n=… drop_n=… skip_to_key_n=…`(시청자·대기열마다 첫 번과 10초에 한 줄,
  q_kb·q_age_ms 는 넘친 그때의 실시간 바이트·가장 오래된 패킷 나이, drop_n·skip_to_key_n 은 누적). 인코더 앞 넘침은 첫 줄(`<c>_enc drop first=1 queue=64`) 뒤로 `<c>_enc drop n=<누적> in_10s=… queue=64`.
- 공유 서버: `shared first_key scid=… ms=…`(띄우기 시작부터 첫 키프레임까지, 서버마다 한 번), `shared src_gap scid=… arr_ms=… pts_ms=… after=key|p key=true|false`
  (pts 또는 도착 틈 500ms 초과, 1분에 5줄까지 — 나머지는 stats `src_big_n`), `shared stop …`·`shared restart …` 끝에 ` up_s=… frames=… key_n=… src_gap_n=… src_gap_max_ms=… src_arr_max_ms=…`(그 서버 수명),
  소리 코덱 첫 4바이트를 못 읽으면 `shared audio scid=… err="…"`.
- 입구: `reject tcp from=… reason=first_frame err="…"|unknown_type type=N n=…`(첫 틀 10초 시한·틀 반쪽 끊김), 한 바이트도 없이 닫힌 연결(앱의 닿기·길 데우기
  확인)은 거절이 아니라 `probe tcp from=… n=…`(분당 한 줄). 신호로 끝나면 마지막 줄은 `stopped why=signal sig="terminated" sessions= adb_streams= goroutines=`(err 칸 없음,
  그 밖의 끝은 그대로 `stopped err=…`), `reject attach from=… session=<id> stream=N reason=no_session|bad_token n=…`
  (세션이 닫힌 뒤 온 ATTACH), `reject attach from=… reason=bad_frame err=…`, `session id=… attach_drop stream=N why=dup|bad_stream from=…`, HEALTH 의 adb 상태가 바뀔 때 `adb state from=ok to=unreachable|unauthorized|key_error`.

### 화면 키보드 (Redroid 의 AOSP LatinIME 켜기·끄기)

기본은 끔, 문제가 생기면 사용자가 앱·웹에서 손으로 켠다. 앱 키보드(INJECT_TEXT·SET_CLIPBOARD)로 칠 때 Redroid 안의
AOSP 키보드가 앱 입력칸에서 함께 떠 화면을 가리기 때문이다. 조작 길 틀이라 앱(TCP)과 웹(`/ws`)이 같다.

- **IME_SET (0x16, 시청자→중계기)**: payload 1바이트(0 끔, 1 켬). attach 세션이 OK·W_OK 를 받은 뒤에만 받는다. 그 밖(ready 전·길이·값이 틀림)은
  버리고 `session id=… ime_set_drop len= attach= ready=` 를 남긴다.
- **IME_STATE (0x17, 중계기→시청자)**: UTF-8 한 줄 `state=on|off|unknown want=on|off by=default|app:<접두4>|web:<접두4> err=-|adb_fail|timeout`.
  - state: 실제 상태. `ime list -s` 에 `com.android.inputmethod.latin/.LatinIME` 줄이 있으면 on. 아직 못 봤거나 adb 가 실패하면 unknown.
  - want: 중계기가 지키는 상태(기본 off). by: want 를 마지막으로 바꾼 쪽(접두는 16진 4자리, 앱·웹 접두는 따로 센다). err: 마지막 일의 오류.
  - 보내는 때: attach OK·W_OK 바로 다음에 그 시청자에게 한 번(지금 기억한 값), want 를 맞추거나 바꾼 일이 끝날 때마다 ready 된 attach 시청자 모두에게.
  - 받는 시청자: 앱은 **HELLO bit4** 가 선 것만 받고, 없으면 이 틀을 보내지 않는다
    (그 앱의 IME_SET 도 버린다). 웹은 WS 메시지 하나가 틀 하나라 늘 받는다.
  - 칸 차례는 위 순서로 고정이다. 앞으로 칸을 끝에 더할 수 있으니 받는 쪽은 모르는 칸을 넘긴다.
  - 받는 쪽은 IME_STATE 를 받기 전(접속 전)에는 바꿀 수 없다고 알린다. 단추는 **want** 를 보인다(state 를 보이면 켜기가 실패했을 때 단추는 꺼짐·want 는 켬이라
    다시 눌러도 켬만 보내 되돌릴 수 없다). state 가 want 와 다르거나 unknown·err 가 있으면 그것을 따로 알린다. 누르면 IME_SET 을 보내고 "바꾸는 중" 으로 두었다가
    다음 IME_STATE 로 맞춘다.
  - IME_SET 하나마다 IME_STATE 가 꼭 한 번 온다: 값이 같아도(보기만 하고 알린다), adb 실패(`err=adb_fail`)·시간 초과(`err=timeout`)여도.
    일 하나(보기 → 바꾸기 → 다시 보기)는 10초 안에 끝난다(셸 한 번 5초, 연결 포함). 앞 일이 돌고 있으면 차례를 기다리므로 받는 쪽 시간 제한은 넉넉히(예 25초).
- **맞추기**: 공유 서버가 뜰 때마다(`shared start` 의 why 무엇이든) `ime list -s` 로 보고 want 와 다르면 맞춘다. Redroid 를 다시 띄워 LatinIME 이 되살아나도
  다음 공유 서버 시작 때 다시 꺼진다.
- **뜻과 앞으로**: 사용자에게 보이는 뜻은 "Redroid 화면 키보드 보이기" 켬/끔이다. 끔일 때 다른 입력기(RemoteIme)를 켜 둘 자리는 중계기 `ime.go` 의 끔 명령 한 곳이다. 그때도 규약·파일 값(on|off)은 그대로 둔다.
- **명령**(고정 글, 바뀌는 값 없음, adb `shell:` 짧은 연결, 5초): 보기 `ime list -s`, 켬 `ime enable com.android.inputmethod.latin/.LatinIME && ime set com.android.inputmethod.latin/.LatinIME`,
  끔 `ime disable com.android.inputmethod.latin/.LatinIME`. 일은 한 번에 하나씩, 바꾼 뒤 다시 본다.
- **기억**: want 는 `STATE_DIR/ime`(이미지의 볼륨 `/state`)에 `on by=app:1234` 꼴로 둔다. 없거나 틀리면 off. STATE_DIR 이 비면 기억하지 않는다.
- 클라이언트는 모르는 type 을 버리므로, 이 기능을 쓰지 않는 클라이언트도 그대로 돈다.
- 웹: 설정 칸 "화면 키보드 켜기" 줄(PC·폰 같음), 스위치는 want. W_OK 뒤 IME_STATE 전·끊긴 뒤에는 막고, 누르면 다음 IME_STATE 까지 막는다(25초 넘으면 "답하지 않아요").
  웹 로그 `Ui ime_set want= was_want= state=`, `Ime state= want= by= err=`, `Ime no_answer ms=`.
- 로그: `ime start want= by= state_dir=`, `ime sync why=first|settings|own|codec|capture_reset|exit want= was= now= result=ok|fail ms= err=`,
  `ime set want= by= was= now= result= ms= err=`, `ime save_fail|load_fail err=`.

### 원격 입력기 (Redroid 전용 입력기 RemoteIme)

왜: Unity(2022.3) 앱의 입력칸은 새 창(EditText, `STATE_ALWAYS_VISIBLE`)인데, 켜진 입력기가
없으면 1.6초 뒤 닫힌다. 그래서 Redroid 안에 우리 입력기 `io.github.tunameatball.scrcpyrelay.ime/.RemoteIme`(android/ime, 권한 0개)를 두고, 클라이언트 키보드의 글을
그 입력기가 지금 입력칸에 넣는다. 기능 차례(아래에서 번호로 가리킨다): ⓪뼈대·① commit → ② 포커스 알림 → ③ 조합 → ④ 굳히기.

```
[앱 KeyboardDock] ┐                         ┌─ CTRL ─► scrcpy 조작 소켓(터치·뒤로·홈)
[웹 keyboard]     ├─ IME_EDIT(0x1D) ─► 중계기 ┤
                  └◄─ IME_INFO(0x1E) ─       └─ adb OPEN localabstract:rv-ime ◄─► RemoteIme → InputConnection → 앱 EditText
```

- **IME_INFO (0x1E, 중계기→시청자)**: UTF-8 한 줄. down 이면 `ime=down`, up 이면 `ime=up focus=0|1 show=0|1 kind=<종류> action=<n> sid=<n> ime_top=<n> disp_h=<n> comp=0|1`
  (② 포커스 알림, 칸 차례 고정, 뒤에 칸이 더해질 수 있으니 모르는 칸은 넘긴다). attach OK·W_OK 바로 뒤 한 번, up·down 이나 포커스 칸이 바뀔 때마다.
  앱은 HELLO **bit5** 가 선 것만 받는다(웹은 늘). 중계기는 세션마다 차례대로 보내고 보낼 때 마지막 값을 읽는다(중간 값은 건너뛸 수 있어도 마지막은 늘 맞다).
  - focus: 지금 입력칸이 있다(입력기 `onStartInput` 의 inputType ≠ TYPE_NULL). show: 입력기 창이 보인다(`onStartInputView`~`onFinishInputView`).
    **focus=1 show=1 = 앱이 키보드를 원한다**(클라이언트 키보드를 연다). 하나라도 0 이 되면 닫을 준비(앱은 300ms 뒤, 그 사이 다시 1·1 이면 그대로).
  - kind: none|text|multiline|number|decimal|phone|datetime|password|email|uri(입력칸 inputType 에서). password 면 클라이언트는 미리보기를 가리고 글자 수도 로그에 남기지 않는다.
  - comp: 1 이면 입력기가 ③ COMPOSE·FINISH 를 받는다(password 칸은 0). 없거나 0 이면 클라이언트는 조합을 보내지 않는다.
  - action: 입력칸의 EditorInfo IME 동작 번호(채팅 칸 = 보통 6 DONE). sid: 입력칸이 바뀔 때마다 1씩 오른다(입력기 프로세스가 새로 뜨면 다시 0부터).
  - 걸리는 때: 앱 입력창이 뜬 뒤 시스템이 입력기를 묶고 보이기까지 1초가 안 되게 걸리고, 그 뒤 입력기 → 중계기 → 클라이언트는 기다림 없이 바로 간다.
- **IME_EDIT (0x1D, 시청자→중계기)**: `op u8 · sid u32 · …`. 중계기는 그대로 RemoteIme 로 넘긴다(입력기가 down 이면 버리고 세션마다 첫 번만
  `ime_edit_drop why=…`). 바이트 예시는 [ime_vectors.json](ime_vectors.json)(앱·입력기·웹 시험이 함께 본다). ①·② 의 입력기는 sid 를 보지 않는다(늘 지금 칸에 넣는다).
  클라이언트는 마지막으로 받은 sid 를 넣어도 되고 0 이어도 된다. 낡은 sid 를 버리는 규칙은 ③ 의 COMPOSE 에만 둔다(로그 `stale_n`).

| op | 이름 | 꼴 | 입력기 동작 |
|---|---|---|---|
| 1 | COMMIT | u32 len · UTF-8 | `commitText(t, 1)` |
| 2 | COMPOSE | u32 len · UTF-8 | `setComposingText(t, 1)`(빈 글 = 조합 지우기). **sid 가 지금 칸과 다르면** 버리고 `finishComposingText`(로그 `compose_stale … stale_n`), password 칸이면 버린다 |
| 3 | FINISH | – | `finishComposingText` |
| 9 | HIDE | – | 입력기가 보이면 `requestHideSelf(0)`. 클라이언트가 사용자 뜻으로 키보드를 닫았을 때(닫기 단추·폰 키보드 내리기) 보낸다: 실제 폰에서 키보드를 내린 것처럼 앱 입력창도 닫히거나(show=0) 다시 누르면 새 show 가 온다. 앱이 먼저 닫은 때·화면을 떠날 때는 보내지 않는다 |
| 4 | DELETE | u16 before · u16 after | 지우기 키(KEYCODE_DEL)를 before 번, 앞지우기(FORWARD_DEL)를 after 번 — 선택 영역도 입력칸이 알아서 지운다 |
| 5 | KEY | u16 keycode · u32 meta | 누름·뗌 한 쌍(방향키·Tab·Home/End·PgUp/Dn) |
| 6 | ACTION | – | Enter: 한 줄 칸이고 동작이 있으면 `performEditorAction`(채팅 칸 = DONE), 아니면 Enter 키(LatinIME 과 같은 규칙) |
| 7 | SELECT_ALL | – | `performContextMenuAction(selectAll)` |
| 8 | PASTE | u32 len · UTF-8 | COMMIT 과 같다(시스템 클립보드를 거치지 않아 '붙여넣음' 토스트가 없다) |

- **클라이언트**: IME_INFO 가 up 이면 키보드 칸의 글은 30ms 모아 COMMIT 하나로(클립보드·120ms 간격 없음, 4000 코드 포인트씩), 지우기·Enter·방향키는
  DELETE·ACTION·KEY 로(누름 하나), 조작 연결의 같은 차례로 보낸다. down 이거나 보내다 끊기면 예전 길(INJECT_TEXT·SET_CLIPBOARD·키코드).
- **웹(PC)**: IME_INFO up 이면 클립보드로 가던 글(ASCII 아닌 글·OS IME 확정 글)은 COMMIT(30ms 모음, 4000 코드 포인트씩), 붙여넣기는 PASTE.
  글자 키·숫자·문장부호·Enter·지우기·방향키는 ① 에서는 그대로 키코드·INJECT_TEXT(포커스를 몰라 앱 단축키를 지킨다, ② 에서 focus=1 일 때만 입력기로).
  COMMIT·PASTE 바로 뒤 키코드는 60ms 뒤(길이 달라 앞지르지 않게, ① 동안의 임시책). 웹 로그 `Ime remote up|down`, `Input text via=commit|paste chars= edits=`.
- **웹(폰)**: focus=1 show=1 이면 숨은 입력칸에 초점을 주어 폰의 키보드를 열고, 쓰기가 끝나면(어느 하나가 0 이 되고 300ms 뒤) 초점을 놓는다. 키보드 종류와 엔터 모양은 `kind`·`action` 을 따르고, 비밀번호 칸이면 추천을 끈다.
  폰 키보드는 키 코드를 거의 주지 않으므로 글은 조합·`input` 사건에서(COMPOSE·COMMIT), 지우기·엔터는 `inputType` 에서(DELETE·ACTION) 읽는다. 지울 것이 늘 있게 숨은 칸에 폭 없는 빈칸 하나를 둔다.
  입력칸이 닫히고 1.5초 안에 키보드가 털어내는 조합은 버린다. 사건 차례와 기대 바이트는 [phone_kbd_vectors.json](phone_kbd_vectors.json).
  키보드가 떠 있는 동안 세로에서는 영상을 그 위로 줄이고, 가로에서는 크기를 두고 `ime_top/disp_h`(앱 입력창이 바로 위에 붙는 선)가 키보드 위에 오게 민다.
  VirtualKeyboard API 가 없거나(iOS Safari 등) 700ms 안에 키보드 높이가 오지 않으면 "키보드 열기" 단추를 보인다. 웹은 HIDE 를 보내지 않는다.
- **중계기 ↔ 입력기**(내부): 틀 `type u8 · len u32 · payload`. 입력기→ HELLO(0x01 `v=2 app=… vc=<versionCode>`, 0.2.0 까지는 `v=1 app=…`)·STATE(0x02 한 줄 `why= sid= focus= show= kind= action= input_type=`,
  글·힌트 없음, 끝에 누계 `edits_n= drop_no_ic_n= commit_fail_n= stale_n= bad_n= ver=<versionCode>`, why=connect 면 `create_at=<ms>`,
  버림·실패 때 5초에 한 번 `why=edit_drop`)·PONG(0x12), 중계기→ EDIT(0x10, IME_EDIT payload 그대로)·PING(0x11, 5초, 15초 답 없으면 끊음). 중계기는 시청자가 없어도 붙어 있고, 끊기면
  0.5초 → 10초로 늘려 가며 다시 붙는다(입력기가 없으면 까닭이 바뀔 때만 `ime_link absent err=…`). 입력기는 상대 uid 가 0·2000 이 아니면 끊는다(`peer_reject`).
- **nonce 핸드셰이크**(0.2.1~): abstract 소켓 이름 `rv-ime` 는 기기 안의 아무 앱이나 먼저 열 수 있어, 중계기는 붙은 것이 우리 입력기인지 확인한다. HELLO 를 받은 뒤:
  1. 중계기가 새 nonce(32바이트 난수)를 셸 한 번으로 보낸다: `am broadcast -n io.github.tunameatball.scrcpyrelay.ime/.NonceReceiver --es n <16진 64자> >/dev/null 2>&1; settings get secure default_input_method`.
     받는 쪽은 manifest 에서 `android:permission="android.permission.INJECT_EVENTS"`(플랫폼 서명 권한, shell·root 만 가짐)로 막고, 컴포넌트를 콕 집어 보내므로 다른 앱은 이 값을 보낼 수도 볼 수도 없다.
     (Redroid adb shell 은 uid 2000 이라 이 앱만의 서명 권한을 갖지 못해 플랫폼 권한을 쓴다.) 출력(고른 입력기)이 `io.github.tunameatball.scrcpyrelay.ime/.RemoteIme` 가 아니면 거절한다.
  2. 중계기 → AUTH(0x13, 도전값 16바이트). 입력기 → AUTH_MAC(0x03): `HMAC-SHA256(key=nonce, "rv-ime-auth-v1" ‖ 도전값)` 32바이트.
     nonce 가 없거나 30초가 지났으면 빈 답(중계기는 셸 명령이 끝나면 바로 도전값을 보내고, 그 셸에 5초를 준다. 나머지는 느린 기기의 여유다). nonce 는 한 번 쓰면 지운다. 예시 값은 [ime_vectors.json](ime_vectors.json) 의 `auth`(입력기와 중계기 시험이 함께 본다).
  3. 중계기는 3초(소켓을 여는 상한과 같다) 안에 맞는 답이 와야 up 으로 둔다(그 사이 온 STATE 는 up 뒤 첫 상태로 쓴다). 아니면 끊고 다시 붙기 고리로 간다(0.5 → 10초).
     로그 `ime_link reject why=<까닭> hello="…" reject_n=N next_s=…`(까닭이 바뀔 때만 한 줄. 핸드셰이크를 모르는 입력기면 hello 뒤에 올리라는 `hint="old input method: …"` 가 붙는다). 까닭: `no_mac`(답이 없거나 빈 답: 0.2.0 까지의 입력기, 또는 nonce 를 못 받음),
     `mac_bad`(틀린 답: 다른 앱이 이름을 차지함), `not_default`(고른 입력기가 다름), `nonce_fail`(셸 실패), `write_fail`, `rand_fail`. nonce 와 답은 로그에 남기지 않는다.
     입력기 로그 `nonce_set|nonce_bad`, `auth answer|no_nonce`.
  - **판이 섞일 때**: 새 입력기는 옛 중계기와도 된다(AUTH 가 오지 않고, 없어도 편집을 받는다). 옛 입력기(0.2.0 까지)는 새 중계기가 `no_mac` 으로 거절한다: 클라이언트는 `ime=down` 을 받고
    입력기를 올릴 때까지 예전 길(INJECT_TEXT, SET_CLIPBOARD, 키코드)을 쓴다. 그래서 새 입력기를 먼저 깔고 중계기를 올린다. 클라이언트는 바꿀 것이 없다(IME_INFO·IME_EDIT 는 그대로).
- **입력기 화면**: 아래 얇은 띠 하나(24dp, "폰 키보드로 입력하는 중"). 높이 0 인 입력기는 시스템이 안 보이는 키보드로 보아 Unity 입력창이 닫힌다.
  띠 밖 터치는 앱으로 간다. `onEvaluateInputViewShown`=늘 참(하드웨어 키보드가 있어도), 전체 화면 모드 없음.
- **화면 키보드 단추와 합침**: 끔 = LatinIME 끄고 RemoteIme 가 깔려 있으면 켜고 고름(`ime disable LatinIME; ime enable RemoteIme && ime set RemoteIme`),
  켬 = LatinIME 고름(그동안 원격 입력기 길은 down → 예전 길). IME_STATE 끝 칸 `remote=selected|available|absent|unknown`. 보기 명령은
  `ime list -a -s; echo ---; ime list -s; echo ---; settings get secure default_input_method`.
- **보안**: 입력기는 권한 0개(INTERNET 없음), abstract 소켓만, uid 0·2000 만. 글은 중계기·입력기·앱 어디에도 로그로 남기지 않는다(op·글자 수·kind 만,
  password 칸이면 글자 수도). 중계기 HEALTH_OK 끝에 `ime_link=up|down ime_ver=<versionCode, 모르면 0>`. 중계기 로그 `ime_link up hello=…`·`ime_link state …`·`ime_link down why= secs= edits=`.
  `ime_link state <받은 STATE 그대로(k=v 영숫자만)>` 는 포커스 칸이 바뀔 때 늘, why=connect 이고 `create_at` 이 앞과 다를 때(입력기 프로세스가 새로 뜸) 늘,
  그 밖에 why=edit_drop·why=connect 이거나 문제 누계 칸(`drop_no_ic_n commit_fail_n stale_n bad_n`, 보통 입력 수 edits_n 은 빼고)이 지난 줄 뒤로 바뀌면 링크마다 5초에 한 줄까지 남긴다. IME_INFO 는 그대로 포커스 칸만.

### 다시 맞추기 (resync, GOP 다시 보내기)

Redroid 인코더(`OMX.redroid.h264.encoder`)는 키프레임 요청을 무시하고 150 프레임(60fps 2.5초)마다만 키를 낸다. 세션 중간에 시청자의 디코드 줄이 끊기면
(앱이 다 못 채운 UDP 프레임을 버림, 시청자 대기열 넘침, 웹 미디어 길 다시 붙기·WT→WS) 다음 키까지 최대 2.5초 마지막 화면에 멈췄다. 다시 맞추기는 Hub 의 GOP 기억
(마지막 키프레임부터 지금까지, 붙을 때 먼저 넣는 그것)을 그 시청자 영상 대기열에 다시 넣는 것이다. 상수는 `constants.json` 의 `resync`,
판단·그리기 시험 표는 `resync_vectors.json`(중계기 Go·앱 Kotlin·웹 TS 가 같은 표를 돌린다).

- **알림(하위 호환).** 시청자: HELLO attach flags **bit6**(`resync.HELLO_FLAG`=64) = "따라잡기 그리기 규칙(아래)을 지킨다". 중계기는 bit6 시청자에게만
  스스로(대기열 넘침) 다시 맞춘다. 중계기: attach OK 끝(viewers 뒤)에 **features u8**, bit0(`resync.OK_FEATURE`=1) = RESYNC 를 받는다. 옛 앱은
  viewers 까지만 읽어 이 바이트를 모른다. 새 앱은 bit0 이 선 중계기에만 RESYNC 를 보낸다(옛 중계기는 모르는 틀을 버리지만 보내지 않는다).
  웹은 W_HELLO `resync: true`·W_OK `features`(아래 "웹").
- **RESYNC 틀**(TCP 0x1F, 시청자→중계기, `resync.T_RESYNC`=31): payload why u8 — 1 `udp_loss`(받지 못한 프레임을 버리고 키를 기다리기 시작),
  2 `decoder`(디코더를 새로 만들어 키부터 넣어야 한다), 3 `reattach`(미디어 길을 다시 붙였다), 0·그 밖 `other`. 답 틀은 없다(따라잡기는 영상으로 온다).
- **중계기가 하는 일.** RESYNC 를 받거나(모든 시청자), bit6 시청자의 영상 대기열이 넘치면 아래 판단을 한다. 보내기면 그 시청자의 대기열에서 메타·설정을
  뺀 영상을 비우고 [영상 설정 · GOP] 를 넣는다(붙을 때와 같은 "먼저 넣은 것", 넘침 셈 밖). 기다리기면 지금처럼(UDP 앱은 키를 기다리고, 넘침은
  다음 키까지 건너뛴다). 다시 맞춘 GOP 를 다 보내기 전이거나 앞 다시 맞추기 뒤 300ms 안이면 `busy` 로 기다린다.
- **판단(보낼까 기다릴까).** 따라잡기가 다음 키보다 먼저 끝날 때만 보낸다.
  ```
  no_gop      : GOP 기억이 없다(새 영상 직후·GOP 가 12MB 를 넘어 버림)
  busy        : 위
  too_big     : 멈춘 화면이 아니고 gop_bytes > MAX_BYTES(12MB = GOP 상한이라 실제로는 no_gop 이 먼저다)
  remain      = key_interval_ms − gop_age_ms   (key_interval_ms: 지켜본 키 간격, 모르면 2500)
  still       : 멈춘 화면 → send (est_ms = gop_bytes·8000 / cap_bps)
  key_late    : 넘침이 아니고 gop_age_ms > max(key_interval_ms, 2500) + MARGIN_MS → 남은 때를 모른다: no_headroom 만 보고 send
  key_soon    : 위가 아니고 remain ≤ MARGIN_MS(150)
  src_bps     = gop_bytes·8000 / max(gop_age_ms, 100)          원천 속도
  cap_bps     = 이 시청자가 앞서 먼저 넣은 것(GOP)을 비운 속도(잰 값), 모르면 2·src_bps. UDP 는 보내기 속도 상한(PACE_MBPS)과 작은 쪽
  no_headroom : cap_bps ≤ src_bps
  catchup_ms  = gop_bytes·8000 / (cap_bps − src_bps)           실시간을 보내면서 GOP 를 더 보내는 데 걸리는 시간
  key_sooner  : catchup_ms + MARGIN_MS > remain
  그 밖       : send (est_ms = catchup_ms)
  ```
  근거: 기다리면 remain 뒤에 화면이 돌아온다. 보내면 catchup_ms 뒤다. 남는 대역(cap − src)이 GOP 를 remain 안에 못 나르면 기다리는 쪽이 빠르고,
  억지로 보내면 실시간 프레임까지 밀린다. 잰 값이 없을 때 cap = 2·src 이면 GOP 앞 절반(age ≤ (key_interval−150)/2 ≈ 1.2초)에서만 보낸다.
  몰아 보내기는 영상 길로만 간다: UDP 는 영상만 보내기 속도(pacer)를 거치고 소리·조작은 따로라 막히지 않는다. TCP 는 영상·소리·조작 연결이 따로다.
- **멈춘 화면.** 화면이 바뀌지 않으면 안드로이드는 앞 프레임을 100ms 마다 열 번만 인코더에 다시 넣고 그친다. 프레임이 없으면 키도 없으므로 다음 키까지
  남은 때를 세는 것이 뜻이 없다: 미디어 길을 막 다시 붙인 시청자가 끊기기 전 그림에서 끝없이 기다리게 된다. GOP 의 끝에서 세 번째 프레임이 200ms 넘게
  지났으면(15fps 아래, 되풀이도 들어간다) 멈춘 것으로 보고 GOP 를 바로 보낸다. 기다리기로 정한 시청자는 키가 올 때까지 100ms 마다 다시 보므로 정한 뒤에
  멈춘 화면도 된다(넘침으로 건너뛰던 bit6 시청자도 같다). 30·60fps 로 움직이는 동안의 판단은 그대로다.
- **따라잡기 그리기 규칙(시청자).** 디코더 출력마다:
  1. 따라잡기 목표가 있고 `pts < 목표` → 디코드만, 그리지 않는다(`catchup`).
  2. 아니고 `pts ≤ 마지막으로 그린 pts` → 그리지 않는다(`old`, 다시 맞춘 GOP 의 앞부분이 이미 그린 화면보다 이르다).
  3. 그 밖 그린다(`render`). 목표가 있었으면 여기서 따라잡기 끝(`resync_ms` = RESYNC 를 보낸 때부터).
  목표는 RESYNC 를 보낼 때 그때까지 받은(디코드 못 한 것 포함) 가장 늦은 pts. 세션 메타(새 영상)가 오면 둘 다 비운다. 목표에 5초 안에 닿지 못하면 버린다.
  scrcpy 영상에는 B 프레임이 없어 pts 는 디코드 차례대로 는다.
- **로그.** 중계기 `session id=… resync why=request:<why>|overflow decision=send|wait reason=… gop_ms= gop_kb= est_ms= cap_kbps= src_kbps=`(시청자마다
  10초에 몇 줄로 묶음, n=), 세션 끝·1분 줄 `resync_n= resync_wait_n= resync_kb=`. 앱 `Video resync why= ms= catchup_n= old_n= result=done|timeout`,
  Stats `resync_n=`. 앱의 멈춤이 UDP 손실로 얼었다 키로 풀린 것이면 `src` 가 아니라 `Stall kind=loss` 로 세고, 끝 줄에 `stall_loss_n= stall_loss_ms=`.
- **웹.** W_HELLO 에 `"resync": true`(앱 HELLO bit6 과 같은 뜻 — 옛 중계기는 모르는 칸을 버린다), W_OK 에 `"features": <u8>`(bit0 이면 RESYNC 를 받는다,
  없으면 0). 웹은 RESYNC 를 조작 길(`/ws`)의 TCP 틀(0x1F)로 보낸다: 디코더 오류·decode 예외 뒤 why=2 `decoder`, WT 에서 다 받지 못한 프레임을 버려
  얼기 시작하면 why=1 `udp_loss`(앱처럼 멈춤 하나에 한 번, 까닭이 무엇이든 앞 요청 뒤 500ms 안이면 보내지 않는다). 목표는 조립기가 머리를 본 가장 늦은
  pts(언 동안 버린 것 포함)이고, 세션 머리가 오면 비운다(새 영상은 pts 가 처음부터 다시 갈 수 있다). 미디어 길을 다시 붙이면(끊김·WT→WS)
  중계기가 스스로 다시 맞추므로(`request:reattach`, `resync: true` 를 보낸 웹에게만) 웹은 새 길의 첫 세션 머리가 올 때 목표만 세운다.
  그 세션 머리는 같은 영상의 되풀이로 보고(크기가 같으면) 그리기 규칙을 비우지 않는다.
  받침: `old` 가 90 프레임(1.5초) 넘게 이어지면 새 영상으로 보고 비운다(`Video resync_old_reset n=`). 로그 `Video resync why=reattach|decoder|udp_loss ms=
  catchup_n= old_n= result=done|timeout|new_video`, 키 기다림 `Video key_wait why= ms= key_ms= dropped=`, Stats `resync_n=`.
- **끄기.** 중계기 `RESYNC=off`: features bit0 을 알리지 않고 RESYNC 틀을 버리며, bit6 시청자도 옛 시청자처럼 넘침 때 다음 키까지 건너뛴다.
  시작할 때 listen 줄에 `resync=on|off`.

### 늦게 붙기 따라잡기 (0.2.1~)

시청자가 붙으면 중계기는 마지막 키프레임부터의 GOP(최대 키 간격만큼 지난 장면, Redroid 60fps 에서 2.5초)를 실시간보다 빠르게 먼저 보낸다. 다 그리면 빨리감기처럼 보이므로 시청자는
그리지 않고 디코드만 한다. 앱(`stats/GopCatchup.kt`)과 웹(`web/src/catchup.ts`)이 같은 규칙을 따른다. 규약 바이트는 그대로다. 위 "다시 맞추기" 의 그리기 규칙과는
따로다: 거기서는 닿아야 할 pts(끊기기 전에 받은 가장 새 것)를 시청자가 알지만, 여기서는 아직 받은 것이 없고 GOP 가 얼마나 긴지도 듣지 못해 받는 빠르기를 봐야 한다.

- **값.** `FAST_WIN_MS` 400 · `FAST_RATIO` 1.2 · `CLOSE_US` 34000 · `MAX_SKIP_MS` 5000 · `IDLE_MS` 80([catchup_vectors.json](catchup_vectors.json) 의 `consts`).
  - FAST_RATIO: 실시간 영상은 시계의 1.0배로 온다. 1.2 는 망의 흔들림을 봐준 값이고, 이보다 느리게 오는 GOP 는 그려도 빨라 보이지 않는다.
  - FAST_WIN_MS: 몰려 오는 프레임을 고르게 볼 만큼 길다(60fps 에서 24장). GOP 를 다 받은 뒤 첫 화면을 더 두는 시간도 대략 이만큼이라 더 늘리지 않는다.
  - CLOSE_US: 60fps 두 프레임, 알아차리기 어려운 늦음이다. MAX_SKIP_MS: 다시 맞추기의 따라잡기와 같은 상한. 따라잡지 못하는 망에서는 멈춘 그림보다 움직이는 영상이 낫다.
  - IDLE_MS: 30fps 프레임 간격의 두 배(67ms)보다 길어 보통의 프레임 사이는 쉼으로 보지 않고, 인코더가 멈춘 화면을 다시 보내는 100ms 보다 짧다.
- **규칙.** 디코더에 넣는 프레임마다 `onInput(pts, now)`, 디코더 출력마다 `draw(pts, now)`. 세션 메타(새 영상)가 오면 처음부터 다시 한다.
  1. 첫 출력(GOP 의 키프레임)은 그린다. 첫 화면을 늦추지 않는다.
  2. GOP 를 아직 받는 중이거나, 출력이 가장 새 입력보다 CLOSE_US 넘게 뒤면 디코드만 하고 그리지 않는다(`skip_n`). "받는 중" 은 최근 FAST_WIN_MS 안에
     받은 입력의 pts 가 시계보다 FAST_RATIO 배 넘게 빨리 는 것이다. 창이 FAST_WIN_MS 의 절반보다 짧아도 받는 중으로 본다.
  3. 둘 다 아니게 된 첫 출력부터 그린다(`why=done`). 첫 출력에서 MAX_SKIP_MS 가 지나면 그만 거르고 그린다(`why=timeout`).
  4. 거른 출력은 마지막 하나를 붙들어 두고, 새 출력이 오면 바꾼다. 따라잡기가 끝나기 전에 입력도 출력도 IDLE_MS 동안 없으면 붙든 것을 그린다(`idle(now)`, 20ms 쯤마다 부른다).
     멈춘 화면은 더 보내는 것이 없어(인코더는 마지막 프레임을 몇 번만 되풀이한다) 2·3 만으로는 지난 키프레임이 화면에 남는다. 따라잡기는 끝내지 않는다:
     GOP 중간에 망이 멈춘 것일 수 있고, 나머지가 빨리감기로 보이면 안 된다. 그렇게 멈추면 GOP 중간 장면이 하나 보일 수 있다.
     세션 메타, 디코더 다시 만들기, 닫기에서는 붙든 것을 그리지 않고 놓는다.
- **멈춤.** 첫 화면을 일부러 두는 동안은 그리기 틈이나 멈춤으로 세지 않는다.
- **시험 값.** `cases[]` 마다 `events` 를 차례로 넣는다: `[op, t_ms, pts_us]`, op 0 = `onInput(pts, t_ms)`(t_ms 가 0 보다 작으면 받은 때 없음, 빠르기에 쓰지 않음), op 1 = `draw(pts, t_ms)`, op 2 = `idle(t_ms)`.
  `expect.draws` 는 op 1·op 2 마다 한 글자, 그렸으면 1 이다. `why`·`skip_n`(규칙 4 로 그린 것은 뺀다)·`result`(따라잡는 중이면 null)도 견준다.
- **로그.** 앱·웹 `Decoder catchup ms= frames= span_ms= backlog_max_ms= skip_n= why=done|timeout`.

## 웹 (WebSocket)

브라우저는 TLS 를 끝내는 리버스 프록시(예: Caddy, `https://relay.example.com`)를 거쳐 중계기의 WebSocket 둘에 붙는다. 브라우저는 늘 **attach 시청자**다(공유 서버에
붙는다). 상수는 `protocol/constants.json` 의 `tcp`(W_*·EVENT)·`attach_stream`·`web_channel`, 예시 바이트는
`protocol/web_vectors.json` 이다(웹·중계기 시험이 함께 본다).

| 길 | 쓰는 곳 | 메시지 |
|---|---|---|
| `wss://…/ws` | 조작(메인 스레드) | **WS 바이너리 메시지 하나 = TCP 틀 하나**(`type u8 · len u32 · payload`, 앱의 조작 연결과 같은 틀). 텍스트 메시지는 쓰지 않는다 |
| `wss://…/ws/media` | 미디어(워커) | 첫 메시지는 ATTACH 틀(stream = 2 `WEB_MEDIA`). 그 뒤 중계기→브라우저 메시지 하나 = `채널 u8` + 내용 |

두 길 모두 `WEB_ORIGINS` 에 적은 Origin(예: `https://relay.example.com`, 개발용으로 `WEB_DEV_ORIGINS` 도)만 받는다(다르면 HTTP 403, 교차 사이트 WebSocket 막기). 출발 주소는 `ALLOW_CIDR` 로 거른다(리버스 프록시 뒤에서는 프록시의 주소, `X-Forwarded-For` 는 믿지 않는다).
HTTP 입구는 중계기의 `HTTP_LISTEN`(기본 `0.0.0.0:27280`, 리버스 프록시만 부른다)이고 같은 곳에서 정적 파일(go:embed)과 `GET /api/health`
(`ime_link`·`ime_ver` 를 뺀 HEALTH_OK 와 같은 값의 JSON: `proto adb sessions adb_streams goroutines viewers shared`)도 낸다. 모든 답에 CSP·COOP·COEP·CORP 등 보안 헤더를 건다.
웹 접두는 앱 접두와 따로 센다: 웹 탭이 같은 수의 폰 앱 세션을 닫지 않는다(같은 접두 웹 탭끼리만 바꿔치기).

### 조작 길(`/ws`) 틀

| type | 이름 | 방향 | payload |
|---|---|---|---|
| 0x07 | W_HELLO | 브라우저→ | UTF-8 JSON. 첫 메시지여야 한다(아래) |
| 0x08 | W_OK | →브라우저 | UTF-8 JSON(아래) |
| 0x03 | ERR | →브라우저 | 까닭 코드(앱과 같은 코드, `constants.json` `err`). 그 뒤 닫는다. 화면 문구는 브라우저가 코드로 고른다 |
| 0x10 | CTRL | 브라우저→ | scrcpy 조작 메시지 바이트(앱과 같다: 터치 32B, 키 14B, 뒤로 2B …). 기기 메시지는 브라우저로 보내지 않는다. 웹 PC 키보드는 type 0 키(글자·공백·이름 있는 키, Shift 메타), type 1 INJECT_TEXT(ASCII 인쇄 글자만, 300B 까지), type 9 SET_CLIPBOARD(sequence 0, paste 1 — 한글·이모지·전각·악센트 등 INJECT_TEXT 가 못 넣는 글, IME 확정 글, 붙여넣기)를 쓴다. 중계기는 바이트를 그대로 넘긴다 |
| 0x11 · 0x12 | PING · PONG | 브라우저→ · →브라우저 | t u64(브라우저 시각 ms). 1초마다. 15초 조용하면 닫는다 |
| 0x13 | STATS | →브라우저 | `k=v …` 한 줄(5초마다, attach 시청자 STATS 와 같은 칸) |
| 0x14 | W_LOG | 브라우저→ | gzip 멤버 하나(로그 줄 묶음, 30초마다·끊을 때, 512KiB 이하). 중계기는 풀어서(2MiB·2000줄까지) 읽는다. **올리기 꺼짐(기본)**: `Session`·`Stats` 줄만 자기 로그에 `session id=… web <줄>` 로 남기고 LOG_INFO size=0 으로 답한다(브라우저는 그 묶음을 버린다). **올리기 켬(중계기 `LOG_UPLOAD=1`)**: 묶음 그대로 `viewer-logs/web-<접두 4자리>/active.log.gz` 끝에 붙이고(이어 붙인 gzip 도 gzip) LOG_INFO(size = active 크기·dirTotal·serverMs)로 답한다. 실패·대기열 넘침이면 LOG_INFO size=-1(브라우저는 그 묶음을 다음에 다시 보낸다). active 가 4MiB 를 넘으면 `seg-NNNNNN-<UTC yyyymmdd-hhmmss>.log.gz` 로 옮긴다(NNNNNN = 있는 조각 번호 가운데 가장 큰 것 + 1, 그 이름이 있으면 옮기지 않음 — 덮어쓰지 않는다). 옮기기가 실패해도 이어 붙이기가 됐으면 성공으로 답하고 다음 붙이기 때 다시 옮긴다(같은 묶음이 두 번 붙지 않게). 올린 것은 지우지 않는다. 상한은 로그 틀과 같은 파일 32MB·폴더 256MB 에 더해 web-* 폴더 모두 합 512MB(웹 접두는 브라우저 저장소를 지우면 새로 생긴다). 세션이 닫힐 때 대기열에 남은 묶음은 답 없이 마저 올린다(끊기 직전 묶음). 중계기 자기 로그에는 `Session`·`Stats` 줄만 남긴다 |
| 0x15 | EVENT | →브라우저 | **예약(보내지 않음, 쓸 일이 생기면 그때 정의)** — 중계기는 지금 보내지 않는다. 웹에 받기 코드만 남아 있다(UTF-8 JSON `{"event": "...", ...}`, `restart`·`viewers` 를 알아듣는다) |

W_HELLO:

```json
{"ver":1, "prefix":9201, "maxFps":60, "maxSize":0, "audio":"raw", "apply":false, "want":"ws", "maxDatagram":0, "client":"web/0.1 Chrome/143 Android"}
```

- `prefix`: 브라우저마다 처음 한 번 무작위 15비트(0~0x7ffe)를 `localStorage` 에 둔다. 같은 접두가 붙으면 옛 시청자를 닫는다(앱과 같은 규칙, 옛 쪽 ERR `replaced`).
- `maxFps`·`maxSize`·`apply`: HELLO attach 의 서버 설정·bit3 과 같다(허용 목록 `constants.json` `shared.MAX_FPS`·`MAX_SIZE`, 밖이면 ERR `bad_settings`).
- `audio`: 이 시청자가 받을 소리 `"raw"|"flac"|"opus"|"off"`(attach 의 audioCodec 바이트·bit0 과 같다). 서버를 다시 띄우지 않는다.
- `want`: `"ws"` 또는 `"wt"`(브라우저에 WebTransport 가 있으면). wt 면 중계기가 WT 입구를 켜 두었을 때 W_OK 에 `wt` 칸을 준다.
  `maxDatagram` 은 쓰지 않는다(0). 데이터그램 크기는 중계기가 WT 연결에서 스스로 맞춘다(아래 "WebTransport 미디어 길").
- `resync`(없어도 됨): `true` = 이 화면은 따라잡기 그리기 규칙을 지킨다(HELLO attach bit6 과 같다, 위 "다시 맞추기").
- `bitrateKbps`·`codecs`·`codecPref`·`ownIfAlone`(없어도 됨): 설정 꼬리. 뜻은 앱과 같다(0 = 중계기 기본 비트레이트, 코덱 비트, 0~2, true/false).
  `bitrateKbps` 가 있어야 중계기가 나머지 셋도 본다. 나머지의 기본은 H.264 만·자동·false. 꼴이 틀리면 ERR `bad_settings`.
- 모르는 칸은 무시한다(앞으로 더할 수 있게). 칸이 빠졌거나 꼴이 틀리면 ERR `bad_settings`.

W_OK:

```json
{"session":305419845, "token":3735928559, "name":"redroid14_x86_64", "codec":1748121140, "maxFps":60, "maxSize":0, "audio":"raw", "viewers":2, "shardSize":0, "features":1}
```

- `session`·`token`: 미디어 길 ATTACH 에 쓴다(u32, 10진수). `codec`: 영상 코덱 id(`constants.json` `scrcpy_codec`, H264 또는 H265).
- `maxFps`·`maxSize`: 지금 서버 값. `audio`: 실제로 받을 소리(`"raw"|"flac"|"opus"`, 인코더를 못 만들면 `"raw"`, 소리를 끄면 `"off"`). `viewers`: 자기를 넣은 수. `shardSize`: 0(쓰지 않음).
- `wt`(want `"wt"` 이고 WT 입구가 켜졌을 때만): `{"url":"https://relay.example.com:27201/wt", "hash":"<base64 SHA-256>", "token":"<32 hex>"}`.
  `url` 의 이름은 `/ws` 의 Origin 이름, 포트는 WT 입구. `hash` 는 WT 인증서 DER 의 SHA-256(브라우저 `serverCertificateHashes`). `token` 은 이 세션에 한 번만, 10초 안에 쓴다.
- `features`: bit0 = RESYNC 를 받는다(중계기가 `RESYNC=off` 면 0). 옛 중계기는 보내지 않는다(없음 = 0). 나머지 비트는 attach OK 와 같다.
- `bitrateKbps` 를 보낸 W_HELLO 에만: `"bitrateKbps":8000, "capSupported":false, "encoder":"OMX.redroid.h264.encoder", "codecPref":0, "codecAvail":1, "codecWhy":0`(`encoder` 가 `""` 면 기기의
  기본), `ownIfAlone` 도 보냈으면 `"pick":"own"|"follow"|"recent_change"|"apply"`.

### 미디어 길(`/ws/media`)

1. 브라우저가 ATTACH 틀을 보낸다: `type 0x04 · len 9 · session u32 · token u32 · stream u8 = 2`. 틀리면 ERR 틀(`no such session`)을 보내고 닫는다.
2. 그 뒤 중계기→브라우저 WS 바이너리 메시지 하나는 다음 중 하나다(영상·소리를 한 길에 섞는다. 대기열·건너뛰기는 attach 시청자와 같다):

| 채널 u8 | 뒤 내용 | 뜻 |
|---|---|---|
| 0 `VIDEO` | scrcpy 12B 머리 + 데이터 | 영상 패킷(세션 메타는 머리만: 세션 비트·폭·높이). 붙을 때 메타 → 설정 → GOP 가 먼저 온다 |
| 1 `AUDIO` | scrcpy 12B 머리 + 데이터 | 소리 패킷(꼴은 마지막 `AUDIO_CODEC`) |
| 2 `AUDIO_CODEC` | codec u32 | 소리 꼴(`scrcpy_codec` RAW·FLAC·OPUS). 첫 소리 앞에 한 번, 꼴이 바뀌면 다시. 0 이면 소리 꺼짐 |

- 12B 머리는 scrcpy 와 같다: `pts_and_flags u64`(bit63 세션 메타, bit62 설정, bit61 키) · `size u32`(세션 메타면 높이). Redroid 는 키 비트를 세우지 않으니
  브라우저는 IDR(NAL 5)로 키프레임을 판단한다(중계기와 같은 규칙).
- ATTACH 뒤 브라우저→중계기 메시지는 없다(오면 닫는다). 조작은 조작 길로만.
- 미디어 길이 닫혀도 조작 길은 산다(브라우저가 10초 안에 다시 ATTACH 할 수 있다). 다시 붙으면 중계기는 마지막 세션 메타·영상 설정을 먼저 다시 보내고
  영상은 다음 키프레임부터 보낸다(그 사이 P 프레임은 풀 수 없다. `resync: true` 를 보낸 화면은 중계기가 보내기로 판단하면 대신 GOP 를 다시 받는다 — "다시 맞추기"), 소리는 꼴(채널 2)을 다시 보낸다. W_OK 뒤나 끊긴 뒤 10초 안에 붙지 않으면
  세션을 닫는다(끝 줄 reason `video_ws: media attach timeout`). 조작 길이 닫히면 세션이 끝나 미디어 길도 닫힌다.
- 중계기 로그: `session id=… media_lost err="…"`, `session id=… media_reattach n=<몇 번째> gap_ms=<끊긴 시간>`.

### WebTransport 미디어 길(`/wt`)

`/ws/media` 대신 쓸 수 있는 미디어 길. 꼴과 받기 규칙은 앱 UDP("UDP" 절: VIDEO·AUDIO·AUDIO_PIECE·NACK·U_PING, "앱의 받기 규칙")와 같고, UDP 패킷 하나 = WT 데이터그램 하나다.
조작·로그는 지금처럼 `/ws` 다.

1. 브라우저는 W_OK `wt` 로 `new WebTransport(url + "?s=<session>&t=<token>", {serverCertificateHashes:[{algorithm:"sha-256", value:hash}]})` 를 연다.
   중계기는 출발 주소(`ALLOW_CIDR`, QUIC 전에 거른다) · Origin(웹 출처) · token(한 번만·10초·그 세션) 을 보고, 틀리면 403·401·404(세션 없음)·503(동시 WT 8개 넘음).
2. 열리면 브라우저는 `U_HELLO`(type 0x20, token = W_OK `token` u32) 데이터그램을 보낸다. 중계기는 `U_HELLO_ACK` 로 답한다(위로 가는 길 확인). 중계기는 열린 때부터 보낸다(Hub 가 메타·설정·GOP 를 먼저).
3. 영상은 VIDEO 샤드(RS 패리티), 소리는 AUDIO·AUDIO_PIECE. 앱 UDP 와 다른 것:
   - 샤드·조각 크기 상한은 1200 에서 시작해, QUIC 이 데이터그램이 크다고 하면(quic-go `DatagramTooLargeError`) 그 상한 − 32 로 줄인다(바로 그 프레임부터, 600 아래면 오류).
     블록 셈(data = ⌈블록/상한⌉, parity = max(1, ⌈data×0.2⌉))은 1200 자리에 상한을 넣은 것과 같다(proto `ShardFrameMax`·`PieceAudioMax`). 예: 로컬에서 1215B.
   - 혼잡 문턱: 키프레임·설정이 아닌 영상 프레임 보내기가 속도 몫(바이트 ÷ `PACE_MBPS`)보다 50ms 넘게 걸리면 남은 샤드를 버린다(`wt_late_drop_n`). 브라우저는 NACK·키프레임 기다리기로 처리한다.
   - raw 소리도 AUDIO_PIECE 의 seq 하나로 센다(웹 세션은 꼴이 하나).
4. 브라우저 → 중계기 데이터그램은 U_HELLO·U_PING(→ U_PONG)·NACK 뿐이다. 초당 400개, 600B 를 넘거나 세션 번호가 틀리면 버린다(`wt_in_drop_n`). NACK 다시 보내기 규칙은 앱 UDP 와 같다(1초·256 프레임, 샤드마다 두 번).
5. 내려가기: 브라우저는 WT(데이터그램 있는 것)가 없거나, 3초 안에 열리지 않거나(`wt_timeout`), 연 뒤 3초 안에 데이터그램이 오지 않거나(`wt_no_data`),
   보던 중 닫히거나(`wt_closed`), 보던 중 3초 동안 아무 데이터그램도 없거나(`wt_silent`: 브라우저는 1초마다 U_PING, 중계기는 U_PONG),
   최근 5초 가운데 3초 넘게 영상이 멈추면(`wt_poor`) `/ws/media` 로 ATTACH 한다. 열지 못한 것·`wt_poor` 는 30분 기억해 그동안 want "ws"(주소 `?wt=on` 이면 무시).
   Safari 는 `datagrams.writable` 대신 `createWritable()` 이라 있는 것을 쓴다.
   중계기는 `/ws/media` 가 붙으면 곧바로 그 세션의 WT 를 QUIC 연결째 닫고(`wt close why=ws_attach` — UDP 길이 죽어 데이터그램 줄에서 기다리는 보내기를 풀려고)
   WS 로 바꾼다. 다시 붙기와 같이 메타·설정을 먼저, 영상은 다음 키프레임부터(또는 GOP 를 다시, "다시 맞추기").
   WT 가 닫히면 `media_lost path=wt` 뒤 10초 안에 `/ws/media` 를 기다린다. WT 는 그 세션의 처음 붙기로만 받는다(WS 뒤 WT 는 없음).
- 인증서: 중계기가 시작할 때 메모리에서 만든 ECDSA P-256 자체 서명(13일, 남은 기간 6일 아래면 새로). 디스크·로그에 남기지 않는다. 해시는 W_OK 로만 준다
  (리버스 프록시의 진짜 TLS 위라 자체 서명이라도 중간자 위험이 늘지 않는다).
- CSP `connect-src` 에 `https://<웹 출처 이름>:<WT 포트>` 를 더한다.
- 중계기 설정 `WT_LISTEN`(기본 `0.0.0.0:27201`, `off` 면 끔: W_OK 에 `wt` 가 없어 모든 브라우저가 `/ws/media`). WT 는 리버스 프록시를 거치지 않는다: 브라우저가 페이지 출처에 적힌 호스트의 UDP 27201 에 바로 붙으므로,
  그 이름이 중계기 호스트로 풀리고, 포트가 같은 번호로 열려 있고, 브라우저 주소가 `ALLOW_CIDR` 에 있어야 한다. 아니면 브라우저는 `/ws/media` 로 내려간다. 방화벽으로 27201/udp 를 LAN 이나 VPN 대역에만 연다.
- 중계기 로그: `wt open from=…`, `wt hello ms=…`, `wt shard_max=… max_datagram=…`, `wt end secs=… pkts=… shard_max=… nack_n=… resent_n=… late_drop_n=… in_drop_n=…`,
  `reject wt from=… reason=origin|bad_query|no_session|token|cap|upgrade`, `wt cert new not_after=…`. STATS 는 `relay_mode=wt` 와 끝에 `wt_shard= wt_late_drop_n= wt_in_drop_n=`.

### 지표(웹)

STATS 칸은 attach 시청자와 같다. 웹 쪽 `Stats` 줄은 앱 칸 이름을 쓰고(`transport=ws|wt`, wt 면 끝에 앱 udp 칸
`udp_loss_pct fec_recovered_n nack_n nack_recovered_n frame_drop_incomplete_n frozen_loss_ms reorder_n late_shard_n shard_gap_max_ms aud_udp_lost_n aud_udp_recovered_n aud_udp_lost_whole_n aud_udp_lost_partial_n`,
웹 로그 `Media wt_ready ms= max_datagram=`·`wt_up ms=`·`wt_fallback why=wt_timeout|wt_no_data|wt_closed|wt_failed|wt_error`·`wt_summary …`, `Session transport=ws why=…`. 주소 `?wt=off` 면 want ws), 웹에만 있는 칸은 `client dec_hw dec_queue_max dec_n dec_q0_n dec_q0_avg_ms dec_q0_p95_ms canvas_drop_n aud_pts_fill_ms aud_pts_jump_n aud_gain aud_out_latency_ms aud_base_latency_ms aud_ctx aud_burst_frames aud_hold_min_ms aud_codec`
(`aud_pts_fill_ms` = 잃은 소리 자리에 채운 조용함, `aud_pts_jump_n` = 200ms 넘거나 거꾸로 뛴 pts 에 닻을 둔 수, 웹 로그 `Audio pts_jump n= gap_ms= level_ms= fill_ms=`).
채우기는 WT 조립기가 '앞 패킷을 잃음' 을 알린 패킷에서만 한다(그 밖 10ms 넘는 뜀은 닻).

웹 로그 꼴(앱 로그 규칙에 맞춤): 줄 머리는 `2026-01-02T15:04:05.000+00:00 <태그> …`(날짜·시간대). 올리는 묶음의 첫 줄은
`Log batch seq= lines= drop_n= tab= session=`(seq 는 탭마다 1부터 — 겹침·빠짐을 가른다). 첫 LOG_INFO 와 10분마다
`Clock offset_ms= relay_rtt_ms= remote_ms=`(serverMs − 보낸 때의 중간). 페이지마다 `Page start <client> prefix= build=<커밋7>.<src 해시8> tab= epoch_ms=`,
`Page env screen= dpr= win= cores= mem_gb= gpu= ua_full= coi= wt= adec= cstream=`. 연결마다 `Config why=connect fps= audio= sound= audio_gain= info= mode_pref= mode= hq= ime_compose= wt_fail_age_s= query=`,
바뀔 때 `Config <이름>= from=`. 세션마다 끝에 `Session end reason=user|lost:<왜>|error:<코드>|hidden|other_tab|tab_close|setting_<왜> session= length_ms= frames= transport= retry_n=`
와 `Session summary … fps_avg= fps_min= recv_avg= stall_render_n/ms= stall_net_n= stall_src_n= render_gap_max_ms= drops= bytes= fps_setting=`(탭 닫기는 pagehide 에서 localStorage 에 두고 다음 방문에 보낸다).
끊김은 `Ctrl closed code= reason= clean= alive_ms= last_pong_ms=`, `Media lost code= reason= clean= alive_ms=`, WT 는 `wt_closed close_code= reason=` 또는 `err= source= stream_code=`,
다시 이어지면 `Session restored outage_ms= tries= why_first= transport=`, `media want=ws why=no_webtransport|no_datagrams|query_off|wt_fail_memory age_s=|relay_no_wt`.
오류는 `Page js_error|unhandled_rejection msg= src=<파일:줄:칸>`·`Worker …`(같은 글 1분 3번까지). Stats 영상 줄에 `main_long_ms_max= main_long_ms_sum= main_lag_max_ms= worker_lag_max_ms=`,
wt 면 브라우저 getStats 칸 `wt_rtt_ms= wt_rtt_var_ms= wt_min_rtt_ms= wt_pkt_lost_n= wt_dgram_in_drop_n= wt_dgram_out_lost_n= wt_dgram_out_expired_n= wt_bytes_in=`(5초 창 차, 모르면 `-`).
선명하게 키우기(PC 모습만): 상태가 바뀔 때 `Video hq on scale= box=<영상 칸의 창 픽셀> video=<프레임 크기>` 또는 `Video hq idle why=setting|phone|scale|loading|auto_off scale= box= video=`
(`scale` = 칸이 프레임보다 크지 않다), 이 페이지에서 저절로 끌 때 `Video hq auto_off why=gpu_slow|cpu_slow|load|init|error|context_lost err=`. Stats 영상 줄에 `hq=on|off|-`(폰 모습은 `-`)와,
켠 동안 `hq_n= hq_ms_avg= hq_ms_max= hq_behind_n=`(그린 수, 그리기 호출 시간, 다음 프레임까지 GPU 일이 안 끝난 수).
앱 입력칸: 한 번 쓴 뒤 글 없는 사건 수 한 줄 `Ime phone_input|pc_input sid= ms= keydown_n= key229_n= comp_n= compend_n= beforeinput_n= input_n= sent_n= stale_drop_n= dup_delete_n= active=`, 폰이면
`refocus_n= kb_open= kb_h=` 도(비밀번호 칸을 거쳤으면 남기지 않는다. `Input text` 줄도 비밀번호 칸에서는 남기지 않는다). 폰 키보드: `Ime phone_kbd show via=focus|button why= active=`, `phone_kbd open|closed h= via=vk|vv|mode`,
`phone_kbd hide why=`, `phone_kbd button why=no_vk|no_show|closed_by_user win_h= vv_h= active=`, `phone_kbd refocus from= n=`.
1분마다 `Perf js_heap_mb= js_heap_limit_mb= log_queue_n= log_drop_n=`, 5분마다 `Perf ua_mem_mb= took_ms=`(격리된 페이지의 measureUserAgentSpecificMemory).
`aud_gain` = 소리 크기의 곱하는 값(소수 셋째 자리, 100%→1.000, 70%→0.251, 0%→0.000, 소리 끄기와는 따로, 앱과 같은 눈금). 설정은 0~100%(5 단위), 곱하는 값은 0% 무음, 그 밖 10^(40×(p/100−1)/20). 바뀔 때 로그 `Audio gain pct=<p> db=<dB|mute> from=sheet`.
소리 칸은 앱 `AudioPlayer.STATS_FIELDS` 와 같은 이름·차례다(`aud_trk_q_ms` = 워클릿 출력 고리, `aud_play_lat_ms` = 출력 고리 + outputLatency, `aud_play_lat_max_ms` 는 `-`).
세션 끝에 `Audio summary …` 한 줄(앱 summary 의 소리 칸 + `aud_track_underrun_n aud_hold_ms aud_ring_drop_ms aud_pts_fill_ms aud_pts_jump_n`)
웹은 소리 받기 코드를 따로 받는다. 그것이 오기 전에 온 소리는 줄에 둔다(꼴·설정은 늘, 패킷은 100ms 까지). 기다린 세션에는 `Audio chunk ms= queued_n= drop_n= fail_n=` 한 줄이 남는다.
받기에 실패하면 2초마다 모두 5번 해 보고(`Audio chunk_fail n= retry=0|1`), 그래도 안 되면 그 세션은 소리 없이 이어진다.
중계기 세션 줄은 attach 세션 줄에 ` web=1 client="…"` 를 더한다.

## UDP

공통 머리 8바이트: `ver u8(=1) | type u8 | flags u16 | session u32`. 그 뒤는 종류마다.

| type | 이름 | 방향 | 뒤 |
|---|---|---|---|
| 0x20 | U_HELLO | 앱→중계기 | token u32 |
| 0x26 | U_HELLO_ACK | 중계기→앱 | 없음 |
| 0x21 | VIDEO | 중계기→앱 | 아래 |
| 0x22 | AUDIO | 중계기→앱 | 아래 |
| 0x23 | NACK | 앱→중계기 | frame u32 · block u8 · n u8 · shard u16 × n (n=0 이면 그 블록의 데이터 샤드 모두) |
| 0x24 | U_PING | 앱→중계기 | t u64. 1초마다(NAT·조용함 판단). 중계기는 뒤에 더 붙은 것까지 U_PONG(0x25) 으로 그대로 돌려준다. 0.3.0 부터 앱은 마지막으로 잰 왕복을 뒤에 싣는다: rtt_t u64 · rtt_ms u16(모두 26바이트, 아래 "왕복 알리기") |
| 0x27 | AUDIO_PIECE | 중계기→앱 | 아래. 소리 코덱이 raw 일 때, 그리고 flac·opus 프레임이 1100B 를 넘을 때 |

**왕복 알리기.** rtt_t 는 돌아온 U_PING 의 t(0 은 아직 잰 것이 없음, 그때 rtt_ms 도 0), rtt_ms 는 그 U_PONG 이 올 때까지 걸린 시간이고 65535 에서 멈춘다. U_PONG 이 오지 않는 동안 앱은 마지막 값을 다시 싣고,
중계기는 같은 rtt_t 를 한 번만 센다. 중계기는 로그에 적기만 하고(세션 줄의 `rtt_*`) 보내는 방법을 바꾸지 않는다. U_PING 에는 영상 대기열을 거치지 않고 바로 답하므로, 이 값은 중계기가 아니라 네트워크의
지연을 보여 준다. 더 짧은 패킷(0.2.x 앱)은 전처럼 읽고, 옛 중계기는 긴 것도 그대로 돌려준다. 브라우저는 싣지 않는다(중계기가 QUIC 의 왕복을 안다). 시험 값: `vectors.json` `uping`.

flags: bit0 키프레임(IDR NAL, H.265 면 IRAP NAL 이 있음, 중계기가 본다), bit1 설정 패킷(SPS·PPS), bit2 다시 보낸 것(NACK 응답).

### VIDEO (머리 32바이트 + 샤드)

```
0  ver u8 | 1 type u8 | 2 flags u16 | 4 session u32
8  frame u32            프레임 순번(세션 안에서 1부터, 빈틈 없이)
12 block u8 | 13 blocks u8
14 shard u8 | 15 data u8 | 16 parity u8 | 17 rsv u8
18 shardSize u16        이 블록의 샤드 크기(마지막 데이터 샤드는 0 으로 채움)
20 frameLen u32         scrcpy 패킷 데이터 길이(12바이트 머리 제외). 세션 메타 패킷이면 height
24 head u64             scrcpy 머리의 첫 8바이트 그대로(pts·config·key·session 비트)
32 shard bytes[shardSize]
```

- 프레임 데이터를 블록으로 나눈다: 블록 하나는 데이터 샤드 200개(1200B × 200 = 240000B)까지, 마지막 블록이 나머지.
- 블록마다 shardSize = ⌈블록 길이 / data⌉(1200 이하), data = ⌈블록 길이 / 1200⌉.
- 패리티 = max(1, ⌈data × 0.2⌉). 리드-솔로몬 GF(2^8), 다항식 0x11D, Backblaze 행렬(방데르몽드 × 위 data 행 역행렬, klauspost/reedsolomon 기본과 같다).
- 세션 메타 패킷(scrcpy session 비트)과 길이 0 패킷은 data=0·parity=0·샤드 없이 머리만 3번 보낸다(앱은 frame 번호로 하나만 쓴다).
- 설정 패킷(SPS·PPS)은 중계기가 마지막 것을 기억해 두었다가 키프레임 앞에 새 frame 번호로 다시 보낸다(Redroid 는 키프레임에 SPS·PPS 를 넣어 보내므로 보통은 덤).
- 보내기 속도: 샤드를 `PACE_MBPS`(기본 40Mbps, 버스트 16KiB)로 고르게 내보낸다. 키프레임 130KB 가 한 번에 쏟아지지 않게.
- 다시 보내기: 중계기는 최근 1초·256 프레임의 샤드를 기억한다. NACK 를 받으면 그 샤드를 flags bit2 를 세워 다시 보낸다. 같은 샤드는 두 번까지.

### AUDIO (머리 36바이트 + 데이터)

```
0  ver u8 | 1 type u8 | 2 flags u16 | 4 session u32
8  seq u32              소리 패킷 순번(1부터)
12 codec u32            소리 스트림의 첫 u32(코덱 id, 또는 0=꺼짐·1=오류) — 패킷마다 실어 앞이 빠져도 안다
16 head u64             이번 프레임의 scrcpy 머리 첫 8바이트
24 len u16 | 26 prevLen u16
28 prevHead u64         직전 프레임 머리(prevLen 이 0 이면 0)
36 data[len] · prevData[prevLen]
```

- 직전 프레임을 함께 실어 한 개짜리 손실은 다음 패킷이 메운다. 설정 패킷(flac·opus 설정 패킷)은 처음 3번(0·50·200ms, 같은 seq) 따로 보낸다.
- AAC(코덱 0x00616163)는 지금 중계기가 만들지 않는다. `constants.json` 에는 시험 벡터 `audio` 를 위해 남겨 둔다.
- flac·opus(attach, 중계기 인코더): 프레임(데이터)이 **1100B(`sizes.UDP_AUDIO_MAX`) 이하면 AUDIO**, 넘으면 AUDIO_PIECE(아래, raw 와 같은 조각·패리티 규칙)다.
  **두 꼴이 seq 하나를 함께 센다**(설정 패킷도 그 seq 하나를 쓴다): 받는 쪽은 AUDIO 와 AUDIO_PIECE 를 seq 차례로 섞어 한 스트림으로 푼다.
  AUDIO 의 prev 는 바로 앞 seq 프레임이 AUDIO 로 갔고, 둘을 실어도 패킷이 1232B(VIDEO 패킷 상한 32+1200)를 넘지 않을 때만 싣는다(넘으면 IP 조각이 난다).
  아니면 prevLen 0. Opus 128kbps 10ms 프레임은 160B 안팎이라 늘 AUDIO + prev, FLAC 은 소리가 있으면 2~4KB 라 AUDIO_PIECE, 무음·작은 소리면 AUDIO 다.
- **설정 패킷의 seq**: 설정은 스트림 중간에도 올 수 있다(공유 서버 다시 띄움 등). 설정은 seq 하나를 쓰고(다시 보낸 둘은 같은 seq),
  보내는 쪽은 설정 바로 다음 AUDIO 에 설정 앞 프레임을 prev 로 싣지 않는다. 받는 쪽은 설정 seq 를 빠짐으로 세지 않고 그 seq 까지 받은 것으로 친다
  (그 앞 빈틈만 잃음). 시험: 중계기 `TestUDPAudioNoPrevAcrossConfig`, 앱
  `midStreamConfigSeqIsNotLossNorDuplicate`. 웹도 같은 규칙을 따른다(`web/src/wt/assembler.ts`).

### AUDIO_PIECE (머리 32바이트 + 조각)

소리 코덱이 raw(`0x00726177`, scrcpy `audio_codec=raw`: 48kHz 스테레오 s16le, 공유 서버는 1024 샘플 = 21.33ms = 4096B, 약 1.5Mbps)면 AUDIO 대신 이것을 쓴다.
flac·opus 는 1100B 를 넘는 프레임만 이것으로 보낸다(위 AUDIO 절, seq 는 AUDIO 와 함께 센다. codec 칸은 그 꼴의 id).
AUDIO 에 직전 프레임까지 실으면 7.7KB 라 WireGuard(MTU 1420)에서 IP 조각 6개로 나뉘고, 조각 하나만 잃어도 패킷 전체를 잃는다.

```
0  ver u8 | 1 type u8(0x27) | 2 flags u16 | 4 session u32
8  seq u32              소리 프레임 순번(1부터)
12 codec u32            소리 스트림의 첫 u32(raw) — 조각마다 실어 앞이 빠져도 안다
16 head u64             scrcpy 머리의 첫 8바이트
24 frameLen u32         프레임 데이터 길이
28 piece u8 | 29 data u8 | 30 parity u8 | 31 rsv u8
32 piece bytes          조각 크기 = 패킷 길이 − 32
```

- 프레임 하나 = 블록 하나: data = ⌈frameLen / 1200⌉, 조각 크기 = ⌈frameLen / data⌉(마지막 데이터 조각은 0 으로 채움), parity = max(1, ⌈data × 0.2⌉).
  RS 는 VIDEO 와 같다(GF(2^8), 0x11D, Backblaze 행렬). 3840B → 데이터 4(960B) + 패리티 1, 패킷 992B 다섯.
- 덧붙는 양(20ms 마다): 패리티 960B + 머리 32B × 5 = 1120B(+29%), UDP·IP 28B × 5 = 140B 따로. 합쳐 약 2.0Mbps(앱 층).
- 중계기는 조각을 순서대로 바로 보낸다(속도 맞추기 없음, 20ms 마다 5KB). 다시 보내기(NACK)는 없다.
- 앱: 아무 조각이나 data 개가 모이면 곧바로 되살려 tcp 길과 같은 scrcpy 소리 패킷(머리 + 데이터)으로 낸다. 조각 하나 손실은 기다림 없이
  메운다(aud_udp_recovered_n). 한 프레임에서 둘 이상 잃으면 그 20ms 는 건너뛴다: 뒤 프레임이 완성될 때 잃음(aud_udp_lost_n)으로 세고,
  그 뒤에 온 조각은 늦음으로 고친다. 앞 프레임을 기다리느라 뒤 소리를 붙잡지 않는다.
- 왜 NACK 가 없나: LTE 왕복(50~80ms)이 소리 목표 버퍼(셀룰러 시작 70ms)와 비슷해, 다시 보낸 것이 재생 때에 늦기 쉽고, 기다리는 동안
  뒤 프레임을 붙잡으면 underrun 이 난다. LTE 손실은 대개 몰려 오는데(핸드오버·감쇠) 그때는 NACK 도 패리티도 못 메운다. 따로 떨어진
  한 개짜리 손실만 패리티로 즉시 메운다.
- tcp-relay 는 바이트 흐름이라 raw 도 바뀌는 것이 없다(중계기는 소리 스트림을 그대로 복사한다).

### 앱의 받기 규칙

- 블록마다 데이터 샤드 data 개가 모이면(패리티 포함 아무 것이나) 곧바로 복원한다. 데이터 샤드가 빠진 채 복원했으면 fec_recovered.
- 프레임은 순서대로 디코더에 넣는다. 미완성 프레임은 **잃었다는 증거**가 있을 때만 NACK 한다: 뒤 프레임이 오기 시작했거나 같은 블록에서
  샤드 번호를 건너뛰었으면 그때부터 10ms(순서 바뀜 여유) 뒤 한 번, 뒤 프레임이 완성되면 곧바로. 모두가 늦게 오는 지연 급등에는 NACK 하지 않고 기다린다
  (시험에서 30ms 시계로 NACK 하니 손실 0 인데 NACK 155·다시 보냄 271). 아직 모자라면 60ms 뒤 한 번 더(다시 보낸 것도 잃을 수 있다 — 손실 5% 에서 한 프레임이 그래서 1.5초 얼었다),
  첫 NACK 뒤 150ms 안에 못 채우면 버리고, 증거가 없어도 처음 본 뒤 1초면 버린다.
  NACK 로 온 샤드로 완성되면 nack_recovered. 한 샤드도 안 온 프레임은 번호 빈틈으로 알아 통째로 NACK.
- 프레임을 버린 뒤에는 다음 키프레임까지 비-키프레임을 디코더에 넣지 않는다(마지막 정상 화면 유지, frozen_ms 에 원인과 함께 센다). 중계기가 RESYNC 를 받으면 받는 쪽은 처음 버릴 때 GOP 를 다시 달라고 한다(why=1 `udp_loss`, 500ms 에 한 번까지, "다시 맞추기"). 오류 은닉은 쓰지 않는다.
- 소리는 seq 로 중복을 버리고, 빠진 직전 프레임은 다음 패킷의 prev 로 채운다. 늦은 소리는 기존 지터 버퍼 규칙대로.
