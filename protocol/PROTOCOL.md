English | [한국어](PROTOCOL.ko.md)

# Relay protocol (v1)

The agreement between the app (phone) or browser and the relay (`scrcpy-relay`). Addresses below are examples (192.0.2.10 for documentation, VPN range 10.0.0.0/24). The app code (`android/app/…/relay/`), the web client (`web/src/proto.ts`) and the relay (`relay/`) follow this document.
Byte layouts are checked by the tests of both sides with the test vectors in [vectors.json](vectors.json) (written by `go test ./internal/proto -run Vectors -update` in `relay/`).
All integers are big-endian (same as scrcpy).

> The source of truth for constants (frame types, flags, codec ids, limits, reason codes) is [constants.json](constants.json). The relay, app and web tests each check that they match those values.
> Example bytes: [vectors.json](vectors.json) (written by the relay, read by the app), [web_vectors.json](web_vectors.json) (web), [audio_pieces.bin](audio_pieces.bin) (audio pieces).

## Who does what

```
relay ──adb(same host)──────▶ Redroid adbd: check jar (push if needed) · run one shared scrcpy server (tunnel_forward=true)
relay ──adb──────────────────▶ localabstract:scrcpy_<scid>  opened in the order video → (audio) → control
app ──TCP 192.0.2.10:27200───▶ relay: HELLO (attach), control, notifications (one per session)
browser ──HTTPS reverse proxy─▶ relay: /ws control, /ws/media media
browser ──UDP 27201 (direct)───▶ relay: /wt media (WebTransport, not through the proxy)
relay ──▶ app  video/audio:  tcp-relay: separate TCP connections (ATTACH),  udp: UDP 27200
```

- **The relay starts one shared scrcpy server, and every client attaches to it** (see "Shared server · attach" below). The app and the browser
  never start a server and do not use adb. The jar (`scrcpy-server-v5.0.1`, sha256 `764eb6f7…bc536`)
  is put into the relay binary (go:embed). When starting, if the `sha256sum` of Redroid `/data/local/tmp/scrcpy-server-v5.jar` differs
  or the file is missing, it is uploaded with adb `sync:` SEND. The server is started with adb `shell,v2,raw:` so that stdout, stderr and the exit code are read separately.
  The relay also kills that server (see "Hub" below).
- The relay uses CNXN, OPEN, WRTE, OKAY and CLSE. If the device asks for adb authentication (`ro.adb.secure=1`), it also uses AUTH: it signs the 20-byte token with its RSA-2048 key (`STATE_DIR/adbkey`, mode 0600, made the first time a device asks), and
  if the key is not known, a separate connection sends the public key so that the device shows its "Allow USB debugging" prompt, and waits 60 seconds. The prompt is requested once per relay process and after that only when a viewer tries to attach, at least 30 seconds apart.
  With `ro.adb.secure=0` (Redroid) no AUTH arrives, no key is made and the bytes are the same as before. TLS (the wireless debugging port) is not supported. Logs: `adb auth ask addr= key=new|saved|memory fingerprint= wait_s=`,
  `adb auth allowed|allowed_once|not_allowed addr= ms=` (a device does not report a refusal, so "refused" and "not answered yet" look the same), `adb key save_fail|mode=`. The key itself is never logged; the fingerprint is the MD5 of the public key, as the prompt shows it. The services it opens are
  `localabstract:scrcpy_<scid>`, `localabstract:rv-ime` (RemoteIme), `shell:` (killing servers, on-screen keyboard commands), `shell,v2,raw:` (jar check, starting the server, log files) and `sync:` (uploading the jar and logs);
  every shell command is built from fixed templates inside the relay (the only varying values are a checked scid, allowlisted settings, the log prefix, names and numbers).
- Incoming connections are accepted only from `ALLOW_CIDR` (no default: if it is empty, everything is refused and only HEALTH from loopback is answered).

## TCP frames

The first message of a TCP connection and every message of the control connection are wrapped in a frame: `type u8 | len u32 | payload[len]`. payload is at most 1MiB.

| type | name | direction | payload |
|---|---|---|---|
| 0x01 | HELLO | app→relay | `"SRLY"` · ver u8(=1) · scid u32(=0) · prefix u16 · flags u8 · maxFps u8 · audioCodec u8 · maxSize u16 (see "HELLO attach" below). flags bit2 attach is required: a HELLO without it is answered with ERR `attach required` and closed |
| 0x02 | OK | relay→app | session u32 · token u32 · udpPort u16 · name[64](NUL padded) · videoCodec u32 |
| 0x03 | ERR | relay→app | reason (UTF-8). The connection is closed after it |
| 0x04 | ATTACH | app→relay (new connection) | session u32 · token u32 · stream u8(0 video, 1 audio) |
| 0x05 | HEALTH | anyone→relay | none. The reply is HEALTH_OK |
| 0x06 | HEALTH_OK | relay→ | `proto=1 adb=ok\|unreachable\|unauthorized\|key_error sessions=N adb_streams=N goroutines=N viewers=N shared=up\|down\|starting ime_link=up\|down ime_ver=N` (the relay status line on the app's first screen looks at proto and adb) |
| 0x07 · 0x08 | W_HELLO · W_OK | web | JSON greeting and reply of the web control path (see "Web" below) |
| 0x10 | CTRL | both | bytes of the scrcpy control socket as is (app→device: control messages, device→app: device messages) |
| 0x11 | PING | app→relay | t u64 (app time in ms). Every second. If nothing arrives for 15 seconds (`IDLE_S`), the relay closes the session |
| 0x12 | PONG | relay→app | the t of the PING as is |
| 0x13 | STATS | relay→app | one `k=v …` line (every 5 seconds). Appended after the app's Stats line |
| 0x14 · 0x15 | W_LOG · EVENT | web | web log batch, relay notification (reserved, see "Web" below) |
| 0x16 | IME_SET | viewer→relay | 1 byte: 0 off, 1 on. Redroid on-screen keyboard (see "On-screen keyboard" below, same for app and web) |
| 0x17 | IME_STATE | relay→viewer | one line `state=on\|off\|unknown want=on\|off by=… err=… remote=…` (see "On-screen keyboard" below) |
| 0x1D | IME_EDIT | viewer→relay | remote input method edit op (see "Remote input method" below) |
| 0x1E | IME_INFO | relay→viewer | one line `ime=up\|down` (see "Remote input method" below) |
| 0x1F | RESYNC | viewer→relay | why u8: ask the relay to resend the GOP (see "Resync" below). Only to a relay whose attach OK has features bit0 |
| 0x18~0x1C | LOG_* | app→relay | log upload (see "Log upload" below) |

Order:
1. The app opens the control connection and sends HELLO with flags bit2 attach (it does not use adb and does not start a server).
2. The relay attaches the session to the Hub. If no shared server is running, it starts one and opens video, (audio) and control over adb (if the server is not listening yet, it retries every 100ms
   for up to 15 seconds, or until the server process ends); from video it reads the dummy byte, the device name 64B and the codec u32. The name and codec are returned in OK. If an old session with the same device prefix exists, it is closed first. On failure, ERR.
3. tcp-relay: the app opens two new TCP connections (if audio) and sends ATTACH. The relay writes the stream in the scrcpy layout to that connection
   (for video the packets after the codec, starting with session meta, config and GOP; for audio starting from the codec u32). All use TCP_NODELAY; video uses TCP_NOTSENT_LOWAT 32KiB.
   The backlog (unsent bytes, time a frame stayed in the relay) is reported in STATS. When a viewer's queue overflows, only that viewer skips video until the next key frame (see "Hub" below), unless resync resends the GOP (see "Resync" below).
4. udp: the app sends U_HELLO from its own UDP socket to the relay UDP port every 200ms. The relay sends U_HELLO_ACK and video and audio to that source address.
   If the app receives no UDP at all within 3 seconds, it falls back to tcp-relay.
5. When the control connection closes, the relay closes the session and detaches the viewer from the Hub. The shared server keeps running for the other viewers (when it is killed: see "Hub" below).

## Shared server · attach

**There is always exactly one scrcpy server inside Redroid.** The relay starts and kills that server,
and distributes video and audio to all attached viewers (app and web). The app does not use adb and connects only to the relay (udp or tcp-relay, no direct connection).

```
Redroid ─ 1 scrcpy server (scid 0x7fffXXXX) ─adb→ relay Hub ─┬→ viewer (app udp / tcp-relay)
                                                             └→ viewer (web ws / wt)
```

### HELLO attach

HELLO flags **bit2 = attach** is required: the viewer attaches to the Hub (a HELLO without it gets ERR `attach required` and is closed). 4 bytes are appended to the end of the payload:

| offset | field | meaning |
|---|---|---|
| 0 | `"SRLY"` · ver u8(=1) · scid u32(=0) · prefix u16 · flags u8 | the current layout. flags: bit0 receive audio, bit1 udp, **bit2 attach**, **bit3 apply settings**, **bit4 receive IME_STATE** (see "On-screen keyboard" below), **bit5 remote input method path** (see "Remote input method" below), **bit6 follows the catch-up drawing rule** (see "Resync" below), **bit7 the 8-byte settings tail follows** (see "Settings tail" below) |
| 12 | maxFps u8 | 30 or 60 (server setting) |
| 13 | audioCodec u8 | **the audio format this viewer will receive** (not a server setting): 1 raw, 2 flac, 3 opus. 0 is treated as raw. 4 or higher is ERR `bad_settings` |
| 14 | maxSize u16 | 0 = original size (for web; the app: 0) · 1280 · 960 (server setting) |

- The server settings are maxFps and maxSize, plus the bit rate and codec preference of the settings tail. If there is no server, it is started with these values (outside the allowlist: ERR `bad_settings`).
- If a server exists, they are ignored. But if **bit3** is set and a value differs, the server is restarted with the new values (a viewer with `own_if_alone` can also do this without bit3, see "Whose settings are used"). Other viewers then have their connections closed (ERR `settings_changed`) and reattach by themselves.
  This is the path the app's quality change uses. Other viewers are not shown a notification; only a log line is written. **The audio format never restarts the server, regardless of bit3.**
- Audio: the shared server always captures audio as **raw** (`audio_codec=raw`, no audio_bit_rate, 48kHz stereo s16le, 1024 samples per packet = 21.33ms
  = 4096B). Each viewer picks the format it receives with audioCodec. The relay either passes raw on as is, or converts it with one encoder (per format) shared by all viewers that picked that format
  (see "Audio encoders" below). The server is not restarted because of the audio format.
  bit0 means "whether to send audio to this viewer" (if it is off, no encoder is created). The tcp-relay audio connection is the codec u32 (`raw` · `fLaC` · `opus`) followed by the packets as is (scrcpy layout);
  udp is as in the UDP section below (raw as AUDIO_PIECE, flac and opus as AUDIO or AUDIO_PIECE depending on the frame size).

attach OK appends **maxFps u8 · audioCodec u8 · maxSize u16 · viewers u8** to the end of the current OK layout (session · token · udpPort · name[64] · videoCodec),
followed by **features u8** when it is not 0 (bit0: RESYNC is accepted, see "Resync" below; old apps read only up to viewers; the other bits are only for viewers that sent the settings tail).
maxFps and maxSize are the current server values, audioCodec is the format this viewer actually receives (if the encoder cannot be created — not in this build, or init failure — 1 raw instead of the requested format), viewers is the count including itself. The app aligns its settings display with these values.

### Settings tail (0.3.0~)

Constants are `settings` in `constants.json`, example bytes `settings` in `vectors.json` and `w_hello_settings`/`w_ok_settings` in `web_vectors.json`. Everything here is optional:
a viewer that does not send the tail gets exactly the bytes of 0.2.1, and an older relay ignores the tail (its OK has no bit1, so the viewer knows). **Reserved fields and bits are
sent as 0 and ignored by the receiver.**

HELLO attach with flags **bit7** (`HELLO_FLAG` = 128) is 24 bytes (`HELLO_ATTACH_SETTINGS`): the 16 bytes above, then

| offset | field | meaning |
|---|---|---|
| 16 | bitrate_kbps u32 | wanted video bit rate; 0 = the relay's default (`VIDEO_BIT_RATE_KBPS`, 8000). Outside 2000~25000 it is **moved to the nearest limit**, not refused; OK tells the value used, and that value is the one compared with the running one. Relay log: `bitrate clamp id=… prefix=… want_kbps=N used_kbps=N` |
| 20 | reserved u8 | 0 |
| 21 | codecs u8 | codecs the viewer can decode: bit0 H.264 (required, otherwise ERR `bad_settings`), bit1 H.265 |
| 22 | codec_pref u8 | 0 automatic, 1 H.264, 2 H.265; unknown = automatic |
| 23 | caps u8 | bit4 (`CAP_OWN_IF_ALONE` = 16): use my settings only when I am alone (below) |

With bit7 set and fewer than 24 bytes, ERR `short attach hello`. Bytes after the 24th are ignored.

attach OK to such a viewer continues after features u8, in bit order:

| features bit | bytes | meaning |
|---|---|---|
| bit1 (`OK_BITRATE`) | bitrate_kbps u32 · cap_supported u8 · n u8 · encoder name (n bytes) | the bit rate in the running server's command (never 0). cap_supported 0 = this encoder ignores the bit rate. n = 0 = the device's default encoder |
| bit3 (`OK_CODEC`) | codec_pref u8 · avail u8 · why u8 | the current preference; codecs this relay can produce (same bits as codecs); why the current codec was chosen: 0 automatic, 1 the user's choice, 2 fallback (what was wanted cannot be used). Unknown why = 0 |
| bit5 (`OK_PICK`) | pick u8 | only for viewers with caps bit4: 0 own, 1 follow, 2 recent_change, 3 apply; unknown = follow |

bit1 and bit3 always come together. bits 2, 4, 6 and 7 are reserved and not sent. A receiver that meets an unknown bit cannot know the length of its bytes, so it stops reading there;
fields that are cut off or were not reached count as absent.

**Choosing the codec.** All viewers receive one stream, so the relay uses H.265 only when all of these hold, and H.264 otherwise:

- The device lists an H.265 encoder as `(hw)` (`scrcpy` `list_encoders`), or `VIDEO_ENCODER_H265` names one. Without that name, a device with Redroid's encoder stays on H.264, and so does one whose list is not
  asked for (`VIDEO_ENCODER` set) or has never been read. This, and `VIDEO_CODEC=h264`, decide `avail`.
- Every attached viewer has codecs bit1. The web and the app set it only if they can decode H.265 in hardware. Viewers without the tail count as H.264 only.
- codec_pref is not 1, and H.265 has not failed (below).

The choice is made when a server starts, after the encoder list is read. A viewer that cannot decode the running H.265 makes the relay restart with H.264 (`shared restart why=codec`); the others
are closed with `settings_changed` and reattach, since they need a new decoder. When that viewer leaves nothing changes: the codec is chosen again only when the server starts anew after everyone
has left, or restarts because someone changed a setting. After `capture_reset` or `exit` the codec stays the same.

If the H.265 server does not start within 5 seconds (less, down to 2, if reading the encoder list took long), the relay starts H.264 in the same attempt and no viewer is closed. If the adb connection is lost
while it starts, that is not a failure: the relay tries once more with the same codec (`shared start_retry why=adb_lost`). If a running one fails (`ERROR: Capture/encoding error`, the server ends while the adb connection is still up, or frames without a
key frame for twice the key interval, at least 5 seconds and that many frames at 60 fps, since many encoders count the interval in frames), all viewers are closed with `settings_changed` and H.264 starts. H.264 then stays until the server stops; after 2 failures within 10 minutes
it stays until the relay restarts. A viewer that said it can decode H.265 but fails reattaches without bit1 (web: until the tab is closed, app: until the app is restarted).
Log lines: `codec_switch from=h265 to=h264 why=start_fail|encoder_error|exit|no_key … fails=N off=true|false`, `shared codec_changed codec=… kicked=N`.

**Whose settings are used.** The first rule that applies:

| situation | pick | result |
|---|---|---|
| bit3 (the user changed a setting) | apply | the viewer's values |
| no server is running | own | the viewer's values |
| no caps bit4, or another device is watching | follow | the running values |
| alone, but within 15 seconds (`CHANGE_GUARD_MS`) of a change that closed another device | recent_change | the running values |
| alone | own | the viewer's values |

- "Another device" does not include older sessions of the same device (same prefix and both apps or both browsers), which are about to be closed.
- The 15 seconds keep two devices from restarting the server in turn: a device closed by the change reattaches soon, and may briefly be alone.
- If the viewer's values are used and differ, the server is restarted and the others are closed with `settings_changed`. Not restarted: when only the bit rate differs and the
  encoder ignores it, or when only the codec preference differs and the codec stays the same. The new value is remembered for the next start.
- Viewers without the tail say only fps and size. When they change those, the running bit rate and codec preference stay; when they start the server, the defaults are used.
- Viewer side (web and app; shared cases in `own_vectors.json`): what the user picked is remembered on the device and changes only when the user picks something. A connection the user
  opens sends the remembered values; an automatic reconnect sends the values of the last OK, so a viewer that was following does not restart the server just because its connection
  dropped. bitrate_kbps 0 and codec_pref 0 ("Auto") mean no preference: a different bit rate or codec alone is not
  shown as following another device. The clients offer "Auto" and "H.264" only, because "Auto" already uses H.265 whenever it can.

### Audio encoders (relay/internal/audioenc)

There is one encoder per format in use, and the same packets are shared with all viewers that picked that format. When the last viewer of that format leaves, the encoder stops (it is created again on reattach).
The output packets have the same layout the scrcpy server produces for that codec: the first u32 of the audio stream = codec id, then **one config packet** (scrcpy header config bit, pts 0),
then one packet per frame (header 12B: pts µs · size). Late-joining viewers also receive codec → config packet first (Hub cache).

| format | codec id | config packet (data) | frame | library |
|---|---|---|---|---|
| flac (2) | `0x666c6163` `fLaC` | **42B** = `66 4c 61 43` · `80 00 00 22`(STREAMINFO, last-block bit) · STREAMINFO 34B: `04 00 04 00`(block 1024/1024) · `00 00 00 00 00 00`(frame size unknown) · `0b b8 02 f0 00 00 00 00`(48000Hz · 2 channels · 16 bits · length unknown) · MD5 0×16 | 1024 samples (21.33ms), compression level 0, fixed block | xiph libFLAC (cgo, static) |
| opus (3) | `0x6f707573` `opus` | **19B** OpusHead (RFC 7845): `"OpusHead"` · `01` · `02` · pre-skip `78 00`(120 samples LE) · `80 bb 00 00`(48000 LE) · gain `00 00` · mapping `00` | 480 samples (10ms), RESTRICTED_LOWDELAY, 128kbps (VBR) | xiph libopus + hraban/opus (cgo, static) |

- The FLAC config packet is in the layout that goes as is into MediaCodec `csd-0` or WebCodecs `description`. **The scrcpy server itself differs**: in the scrcpy 5.0.1 jar,
  `Streamer.fixFlacConfigPacket` strips `fLaC` and the block header and sends only STREAMINFO 34B (FFmpeg's extradata layout, verified from the jar bytecode).
  The relay sends 42B, prepending `fLaC 80 00 00 22` to those 34B. A receiver can use the 42B as is (if 34B arrive, prepending the 8B gives the same result).
- The Opus config packet is the same as scrcpy's (the OpusHead left after `fixOpusConfigPacket` strips `AOPUSHDR` and the length from the Android encoder output). The app builds csd-1 (codec delay 2.5ms)
  from bytes 10~11 (pre-skip 120), and csd-2 from 80ms. When decoding, the first 120 samples must be discarded to line up with the input (verified by test: best-matching delay 120, SNR 33dB).
- pts: the encoder **counts on by number of samples** from the pts of the raw packets (10ms frames are exactly 10000µs apart). If the raw pts deviates from the counted value by more than 50ms (audio dropout, server
  restart), it counts again from that raw pts. Opus then discards the leftover samples that do not make up 10ms. Even when the server is restarted, the encoder and config packet stay the same, so the receiver's decoder keeps decoding
  (only the codec u32 arrives once more — tcp-relay skips it if it is the same codec).
- FLAC delay: libFLAC only outputs a block once block + 1 samples have gathered (OVERREAD, to detect the end of the stream). Left as is, every frame would be 21.33ms late, so one zero sample is
  fed in first. As a result, as soon as one raw packet arrives, one frame comes out (the last sample of the previous packet + 1023 samples of this packet); the first frame starts with the zero sample,
  and the frame pts is that of its first sample (raw pts − 20µs). Nothing changes on the receiving side (one sample of delay).
- Opus delay: the delay of waiting for leftover samples (0~470) while re-cutting raw 21.33ms into 10ms (about 5ms on average) + frame 10ms + lookahead 2.5ms.
- The encoder does not block the Hub's audio reading: raw packets are put into a 64-slot (1.4 s) queue in front of the encoder goroutine, and on overflow that raw packet is dropped (log `<format>_enc drop first=1`).
- Logs: on creation `flac_enc block=1024 level=0 lib="libFLAC 1.4.3"`, `opus_enc kbps=128 frame_ms=10 app=restricted_lowdelay pre_skip=120 lib="libopus 1.6.1"`,
  on stop `<format>_enc stop blocks=N enc_ms=N out_bytes=N drop_n=N`, on failure to create `<format>_enc start_fail err="…" (viewer gets raw)`.
- Build: if cgo is off or with the `noaudioenc` tag, there are no encoders (viewers that asked for flac or opus get raw, audioCodec 1 in OK). This is how the relay is run on a Mac without the C libraries.

### Hub (what the relay owns)

| what | rule |
|---|---|
| Server ownership | Started when the first attach arrives (jar sha256 check and push if needed, fixed command: `startTemplate` in `relay/internal/scrcpy/scrcpy.go`). When the last viewer leaves, it is killed after **60 seconds (`SharedIdle`)** (if someone reattaches in between, it keeps being used). scid is `0x7fff<<16 | random` (viewer prefixes are 0~0x7ffe, so they never match it) |
| Server output | Every line is logged. On `Video capture reset`, `DisplayMonitor: A -> B`(A≠B) or server exit, the server is restarted. Viewer connections are kept, and the packets of the new server (new session meta, config, key frame) are sent on in the same stream |
| Late-joining viewers | Sent first: the last session meta, the last config packet (SPS/PPS), **everything from the last key frame until now (GOP, cap 12MB — 25Mbps × key interval 2.5 s is 7.8MB, with room for scenes above the average)**. For audio only the codec and (if that format has one) the config packet are sent first |
| Per-viewer queues | Each viewer is sent to separately (transport, pace, NACK, FEC). When a queue's live packets exceed **2 seconds or 4MB** (the GOP put in first on attach is not counted), only that viewer skips video until the next key frame (`skip_to_key_n`; a bit6 viewer may get the GOP again instead, see "Resync"), and for audio the overflow is dropped. Other viewers are not blocked |
| Control | CTRL from all viewers is put in turn into the one control socket (the next frame only after a frame has gone in completely). Device→app messages are discarded (the clipboard is not used) |
| Limit | 3 viewers (based on bandwidth). Beyond that, ERR `too_many_viewers` |
| Same prefix | When an attach with the same prefix arrives, the old viewer is closed |

Relay implementation details (relay/internal/hub):

- Cache (GOP): when a session meta arrives, the GOP and the video config are cleared (new video). Consecutive config packets are grouped and the last group is kept. When a key frame (scrcpy key bit
  or IDR NAL 5 — Redroid does not set the key bit) arrives, the GOP starts over from it; if it exceeds 12MB, no GOP is kept until the next key frame (`gop_overflow_n` +1).
  For audio only the codec u32 and the last config packet per audio track (none for raw; for flac and opus the encoder header) are kept. When the server is restarted, the whole cache is cleared.
- On attach: session meta → video config → GOP are put in first. If there is no GOP, that viewer receives no P frames until the next key frame (they cannot be decoded; not counted as skips).
  For audio: codec u32 → config packet. The first 4 bytes of a tcp-relay audio connection are always the codec. If a restarted server sends the same codec again, it is skipped;
  if it is a different codec, that tcp viewer is closed (ERR `audio_codec_changed`).
- Queues (per viewer, video and audio separately): when something exceeds 2 seconds since it entered the queue, or 4MB, video drops everything except session meta and config and resumes from the next key frame (`skip_to_key_n` +1,
  dropped packets in `relay_drop_n`); if the packet that caused the overflow is a key frame, it resumes from that one right away. Audio keeps codec and config and drops the oldest frames first.
- Restart: close the adb of the old server and kill it (`shared server_kill`), then start with a new scid (so there are never two servers). More than 5 times in 1 minute: give up and
  close all viewers (ERR `shared_restart_loop`, log `shared stop why=restart_loop`). If starting fails, attached viewers are closed (ERR `shared_start_failed`),
  and viewers that were trying to attach get ERR `shared_start: <reason>` (`shared_start: adb_unreachable: …` if the device does not answer, `shared_start: adb_unauthorized: …` if it answers but has not allowed the relay's key,
  `shared_start: adb_key: …` if the relay cannot read its own key file; the path and the reason are only in the relay log, `adb key read_fail err=`).
- Slow devices (since 0.3.2): a viewer waits for the server to start for 11 seconds (app) or 17 seconds (web), a little less than the client waits for an answer (12 and 20). After that it gets ERR `shared_start_failed: starting`
  while the start goes on; the client attaches again by itself and waits for the same start. The first part of the code is the old one because web clients up to 0.3.1 reconnect by themselves only for that one.
  Log line: `hub join_wait_over viewer=<session id> prefix=… wait_ms=… state=starting`.
- Killing: a short new adb connection runs one fixed `shell:` command, `n=$(pgrep -f '[s]cid=<scid>' | wc -l); pkill -f '[s]cid=<scid>'; echo n=$n exit=$?`
  (the only varying value is the scid, checked as 8 hex digits). It finishes within 3 seconds (`KillTimeout`), and on SIGTERM Shutdown waits that long.
- Video encoder: before the first server start the relay asks the device once (`list_encoders=true cleanup=false`; without `cleanup=false` the server deletes its own jar). With
  `OMX.redroid.h264.encoder` in the list the command has `video_encoder=OMX.redroid.h264.encoder` and no `video_codec_options`. Otherwise it has no `video_encoder` and has
  `video_codec_options=i-frame-interval:float=2.5`. `VIDEO_ENCODER` and `VIDEO_KEY_INTERVAL_S` override this. The relay asks
  again after a failed start. If the list does not arrive within 8 seconds or has no H.264 encoder, the relay uses the first of these that applies (since 0.3.1; 0.3.0 always used Redroid's name): what it chose from this device's last list;
  Redroid's name, if `ro.product.name` or `ro.product.device` in the device's adb connect message (CNXN) starts with `redroid`, or (since 0.3.2) if `getprop ro.hardware` is `redroid`; the device's default H.264 encoder as above.
  The 8 seconds are the total (since 0.3.2): 3 seconds for the list if the first two rules already give an answer without `getprop`, otherwise 7 for the list and up to 1 for `getprop`. It keeps reading for up to one more minute; a list that arrives late does not touch the running server and is used at the next start.
  Without a late list it asks again at the next start. If a start without a list fails, the last list's choice and Redroid's name are not used again until a list is read. Log lines: `encoder list late ms=… ok=true|false use=next_start`, `encoder pick name=<name>|default source=list|late|seen|product|hardware|unread ms=… h264="<name>:<hw|sw|hybrid> …" h265="…"`.
  For H.265 the command has `video_encoder=<name> video_codec=h265`.
- Log lines (added): `shared start scid=7fffXXXX fps=60 audio_codec=raw max_size=0 ms=… jar_pushed=true|false name="…" why=first|settings|own|codec|capture_reset|exit encoder=<name>|default bitrate_kbps=N cap=true|false codec=h264|h265 codec_why=0|1|2`,
  `shared restart why=capture_reset|exit scid=<old scid> viewers=N line="…"|code=N|err="…"`, `shared restart why=settings|own from="fps=60 max_size=0 bitrate_kbps=8000 codec_pref=auto" to="…" kicked=N` (own: a viewer that was alone brought its own settings),
  `hub join_pick viewer=<session id> prefix=… web=true|false why=own|follow|recent_change|apply others=N mine="…" used="…" restart=true|false` (each attach),
  `shared stop why=idle idle_s=60|shutdown|restart_loop`, `shared server_kill scid=… result=ok|none|fail n=… ms=… err=…` (ok: killed; none: no matching process; fail: adb error, timeout or unexpected output; n = count before the kill),
  `shared out scid=… stream=stdout|stderr line="…"` (for every server output line), `shared exit scid=… code=N`, `shared start_fail why=… fps=… err="…"`,
  `hub reject viewer=<session id> prefix=… reason=too_many_viewers viewers=N`.
- `SharedIdle` can be changed with the environment variable `SHARED_IDLE_S` (default 60).

### Log upload (27200 TCP, several requests and replies per connection)

Optional feature: the relay accepts it only when `LOG_UPLOAD=1`; otherwise (default) it sends `ERR "log upload disabled"` on the first LOG_* frame and closes. The app also only sends when it is enabled in its settings.
Web `W_LOG` only gets a `LOG_INFO size=0` reply from a relay with upload turned off (the batch is discarded).

The relay writes the files into `viewer-logs/<prefix>/` inside the device. Open a connection, send the frames below in turn and
wait for each reply. Close when done.

| type | name | direction | payload |
|---|---|---|---|
| 0x18 | LOG_STAT | app→ | prefix u16 · nameLen u8 · name |
| 0x19 | LOG_INFO | →app | size i64 (−1 if missing) · dirTotal u64 · serverMs u64 (relay wall clock ms) |
| 0x1A | LOG_PUT | app→ | prefix u16 · nameLen u8 · name · offset u64 · data (the rest, at most 512KiB) → written at offset in `<name>.part` (new if 0). Reply LOG_INFO (size = .part size) |
| 0x1B | LOG_COMMIT | app→ | prefix u16 · nameLen u8 · name · mode u8 · expect i64. mode 0 replace (`.part` → name), mode 1 append (`.part` is appended only when the current size of name is expect, otherwise ERR `mismatch <size>`, and .part is deleted). Reply LOG_INFO (size = name size) |
| 0x1C | LOG_MARK | app→ | prefix u16 · line (UTF-8, one line, at most 512B) → appends one line to marks.log. Reply LOG_INFO |

- prefix is 0x0000~0x7ffe. The folder is `viewer-logs/<4 hex digits>/`, for web `viewer-logs/web-<4 hex digits>/`.
- Allowed names: `active.log.gz`, `meta.txt`, `marks.log`, `[A-Za-z0-9._-]{1,64}\.gz` (closed segments). `/`, `..` and hidden names are not allowed (ERR `bad_name`).
- Limits: **32MB** per file, **256MB** total per prefix folder. Beyond that, ERR `too_big` is sent and it is written to the relay log.
- There is no deletion (uploaded files are never deleted). `.part` is overwritten by COMMIT or by the next PUT with offset 0.
- Clock: from serverMs in LOG_INFO and the request/reply round trip, the app writes a `Clock` line.

Relay implementation details (relay/internal/logup):

- A connection whose first frame is LOG_* is a log connection. If no next frame arrives within 30 seconds after a reply was sent, it is closed. **On error, ERR is sent and the connection is closed** (TCP frame rule) —
  the app starts again from STAT on a new connection. ERR reasons: `bad_frame` (unknown layout, too short, PUT data over 512KiB, COMMIT mode 2 or higher), `bad_prefix` (over 0x7ffe),
  `bad_name`, `bad_line` (empty line, over 512B, not UTF-8, CR/LF/NUL), `mismatch <size>`, `no_part` (no `.part` to COMMIT), `exists` (COMMIT mode 0 onto an existing name with a different size), `too_big`,
  `adb_unreachable`, `adb_fail` (shell or sync failure).
- name: from the allowlist above, closed segments must **start with an alphanumeric character** (starting with `.` or `-` would make a hidden name or a shell option, so it is blocked). Names containing `..` are also blocked.
  STAT, PUT and COMMIT all do the same check. A `.part` name cannot be written directly.
- LOG_STAT: size = name size (−1 if missing), dirTotal = total of all files in the prefix folder (including `.part`).
- LOG_PUT: if offset is 0, `.part` is written anew with data. If offset equals the `.part` size it is appended; if it is smaller, `.part` is truncated to offset and then appended (so a resend whose reply was lost gives
  the same result). If it is larger, ERR `mismatch <.part size, -1 if missing>`. If after writing the size would exceed 32MB or the folder total would exceed 256MB, nothing is written and `too_big`.
- LOG_COMMIT mode 0: move `.part` to name. Only `active.log.gz` and `meta.txt` are overwritten; for any other existing name, the same size means a resend (`.part` is removed, OK), otherwise ERR `exists`. mode 1: if name does not exist, its size is taken as 0. If the size is not expect, `.part` is deleted and
  ERR `mismatch <name size, -1 if missing>`; if it matches, `.part` is appended to name and deleted. If the size after appending would exceed 32MB, `too_big` (`.part` is kept).
- LOG_MARK: appends line + "\n" to marks.log. Reply size = marks.log size.
- Method: bytes sent by the app (data, line) are never put into shell commands. They are uploaded with adb `sync:` to `<path>.in` (a temporary file of the relay) and then appended with the fixed template
  `cat '<.in>' >> '<target>' && rm -f '<.in>' && stat -c %s '<target>'`. Other templates: `stat -c '%s %n' '<folder>'/* 2>/dev/null; echo end` (list of sizes),
  `mkdir -p '<folder>'`, `truncate -s <number> '<.part>'`, `mv '<.part>' '<name>' && stat -c %s '<name>'`, `rm -f '<.part>'` (only on mismatch).
  The only values in the templates are paths built from the checked prefix and name, and numbers counted by the relay. Only `.in` and `.part` are deleted; uploaded files are never deleted.
- Log lines: per connection `logup end from=… ops=N put_bytes=N ms=N err=-|"reason"`, on a limit `logup too_big from=… prefix=… name=… size=… total=… max_file=… max_dir=…`.
- Test vectors `log` (payload): stat, put, commit_append, mark, info.

### Metric fields (additions only)

- HEALTH_OK gains `viewers=N shared=up|down|starting`.
- STATS (per viewer, every 5 seconds) gains `viewers=N skip_to_key_n=N gop_ms=N gop_bytes=N gop_overflow_n=N`. gop_ms is the length of the GOP sent first when this viewer attached,
  gop_bytes is the size of the GOP cached now, gop_overflow_n is the cumulative number of times the shared server dropped the GOP because it hit the cap.
- Audio fields at the end of STATS: `aud_codec=raw|flac|opus|off aud_enc_us_avg=N aud_enc_us_max=N aud_enc_kbps=N`. The format this viewer receives (off when audio is off),
  the average and maximum time spent encoding per raw block (21.33ms) since the last STATS (µs; viewers sharing one encoder see the same value; 0 for raw),
  and the kbps of the received audio data (excluding scrcpy header and UDP header) (around 1536 for raw).
- Remote input method fields at the end of STATS: `ime_link=up|down ime_ver=N ime_edit_n=N ime_edit_drop_n=N`. The input method path, the versionCode of the attached (last seen) input method (0 if unknown),
  and the number of IME_EDITs this session sent and the number that were not passed on (cumulative, the same as the fields of the same name in the session end line).
- The relay's 1-minute `stats` log line gains `viewers=N shared=up|down gop_overflow_n=N`.
  Remote input method fields at the very end of the line: ` ime_link=up|down ime_ver=N ime_up_n=N ime_down_n=N ime_reject_n=N ime_edits_n=N` (the last four count since the previous line: attached, detached, rejected by the nonce handshake, edits passed on).
  While audio encoders are running, ` enc_<flac|opus>_cpu_pct=N.NN enc_<flac|opus>_viewers=N` is appended per format (time spent encoding / the last 1 minute, in % of one core. If there is none, the field is absent too).
- Shared server log lines: `shared start scid=… fps=… audio_codec=… ms=…`, `shared restart why=capture_reset|settings|own|codec|exit`, `shared stop why=idle idle_s=60`.
- Session lines (every session is attach): start `session start id=… prefix=… scid=00000000 mode=udp|tcp audio=… from=… attach=1 fps=60 max_size=0 audio_want=raw|flac|opus apply=true|false`
  (with a settings tail also ` want_bitrate_kbps=N want_codecs=N want_codec_pref=N own=true|false`; the web adds ` web=1 client="…"` last),
  ready `session id=… ready name="…" codec=… attach=1 fps=60 max_size=0 audio=raw viewers=N gop_ms=N bitrate_kbps=N codec_pref=auto|h264|h265`,
  and ` attach=1 skip_to_key_n=N drop_n=N gop_ms=N` is appended to the end line.
  `relay_drop_n` in STATS is the number of packets actually dropped for that viewer (video skips + audio overflow).
  If the attach settings are outside the allowlist, no session is created and `reject hello from=… prefix=… reason=bad_settings …`; a HELLO without the attach flag logs `reject hello from=… prefix=… reason=attach_required`.
  CTRL received while the shared server is restarting is dropped (control socket write errors are logged only the first time per session, `ctrl_drop err="…"`).

#### Relay logs

Fields are only appended at the end of existing lines; their order does not change. Frequent event lines are folded into the first occurrence plus one line per 10 seconds after it, with the count in between in `n=`.

- Line prefix: `2026-12-12T15:36:13.431+00:00 ` (date, milliseconds, time zone). The time zone comes from the `TZ` environment variable
  (compose default `UTC`; it is a scratch image, so time/tzdata is built into the binary. Without TZ, `+00:00`). Logs go to the container's stdout/stderr
  — view them with `docker compose logs relay`.
- End of the 1-minute `stats` line (the last 1-minute window): ` src_fps=… src_kbps=… src_gap_n=… src_gap_max_ms=… src_arr_max_ms=… src_big_n=… key_n=… key_int_max_ms=… udp_in_unknown_n=… udp_in_bad_n=… ctrl_drop_n=…`.
  `src_*` is the video source of the shared server: `src_gap_n` = number of pts gaps over 100ms (same definition as web Stats `src_gap_n` — when the screen does not change, scrcpy re-emits the previous frame every 100ms),
  `src_gap_max_ms` = largest pts gap, `src_arr_max_ms` = largest arrival gap as read by the relay from adb (if pts gaps are small but only this is large, the delay was not in the encoder but in adb or in front of the relay),
  `src_big_n` = number of times either of the two exceeded 500ms, `key_int_max_ms` = largest key frame arrival interval. The first packet after a session meta (new video, new server) is not counted as a gap.
  `udp_in_unknown_n` = app UDP with an unknown session id (late NACK or PING of an ended session), `udp_in_bad_n` = UDP with a wrong layout, version or source range, `ctrl_drop_n` = CTRL frames dropped because the shared server was restarting.
- 1-minute `proc` line (the line after stats): `proc rss_mb= heap_mb= heap_sys_mb= go_sys_mb= gc_n= gc_pause_ms_max= goroutines= threads= fds= cpu_pct= maj_flt= host_udp_in_err= host_udp_rcvbuf_err= host_udp_sndbuf_err=`.
  rss, threads, cpu and majflt come from /proc/self; heap, gc and goroutines from runtime/metrics (it does not stop the world). `heap_mb` = live heap objects, `heap_sys_mb` = everything reserved for the heap, `go_sys_mb` = everything reserved by the Go runtime.
  `gc_n`, `gc_pause_ms_max` (upper bound of the histogram bucket), `cpu_pct` (relative to one core), `maj_flt` and `host_udp_*` (/proc/net/snmp Udp InErrors, RcvbufErrors, SndbufErrors — host network, so host-wide values) are since the last line. -1 if unavailable.
- Startup line `udp rcvbuf_kb=… sndbuf_kb=… want_rcv_kb=1024 want_snd_kb=4096 set_err=-|"…"` (the actual socket buffers of app UDP 27200, capped by the host's rmem_max and wmem_max).
- Session 1-minute line (per session, runs separately from the 5-second STATS): `session id=… stats mode=tcp|udp|ws|wt secs=… kbps=… pkts=… nack_n=… resent_n=… nack_miss_n=… age_max_ms=… unsent_max=… pace_wait_ms=…
  udp_send_err_n=… udp_stray_n=… ctrl_n=… rtt_n=… rtt_min_ms=… rtt_avg_ms=… rtt_max_ms=…` (rtt_*: reported by the app over UDP; `rtt_n=0` and `-` for TCP, browsers and 0.2.x apps), for attach followed by ` drop_n=… skip_to_key_n=… q_v_max_kb=… q_a_max_kb=… viewers=… src_fps=… …(same fields as src_* above, while this viewer is receiving)`.
  All are deltas or maxima since the last line (do not confuse them with `relay_nack_n` and `relay_resent_n` in STATS, which are cumulative). `q_*_max_kb` = the largest size of the viewer queue (live packets).
  `pace_wait_ms` = total time slept for app UDP pacing (PACE_MBPS). For web, `mode` is the current media path (ws or wt).
- End line: `age_max_ms` and `unsent_max` are the **maximum over the whole session**. The UDP path also measures age (from reading from adb until all shards are sent).
  At the end ` prefix=… ctrl_err=-|"…" idle_ms=… last_ctrl_ms=… last_udp_ms=… ctrl_n=… nack_miss_n=… nack_bad_n=… pace_wait_ms=… udp_send_err_n=… udp_stray_n=… udp_hello_bad_n=… udp_addr_change_n=… ime_edit_n=… ime_edit_drop_n=… rtt_n=… rtt_min_ms=… rtt_avg_ms=… rtt_max_ms=…`,
  for attach followed by ` src_fps=… …` (over the whole time attached). `reason=app_closed` stays as is and the actual reason is `ctrl_err` (read error of the control path: `"EOF"`, `"…connection reset by peer"`,
  for web a text containing the WS close code). `idle_ms`, `last_ctrl_ms`, `last_udp_ms` = ms at the end since anything, a control path frame (including PING), or app UDP was last received (-1 = never received). `ctrl_n` counts only CTRL frames.
- App UDP event lines: `session id=… udp send_err to=… err="…" n=… total=…` (WriteToUDP error), `udp addr_change from=… to=… gap_ms=… n=…` (U_HELLO from a new address — network change; gap_ms = time since the last packet from the old address),
  `udp hello_reject from=… reason=token|short n=…` (the token value is not logged), `udp stray from=… cur=… type=… n=…` (U_PING or NACK from somewhere other than the remembered address — the address changed without U_HELLO),
  `udp read_err err="…" n=…` (outside any session). `nack_miss_n` = the NACKed frame had already left the resend cache (1 second, 256 frames).
- Viewer queue overflow: `session id=… viewer_overflow kind=video|audio q_kb=… q_age_ms=… n=… drop_n=… skip_to_key_n=…` (per viewer and queue, the first time and then one line per 10 seconds;
  q_kb and q_age_ms are the live bytes and the age of the oldest packet at the moment of overflow, drop_n and skip_to_key_n are cumulative). Overflow in front of an encoder: after the first line (`<c>_enc drop first=1 queue=64`), `<c>_enc drop n=<cumulative> in_10s=… queue=64`.
- Shared server: `shared first_key scid=… ms=…` (from the start of launching until the first key frame, once per server), `shared src_gap scid=… arr_ms=… pts_ms=… after=key|p key=true|false`
  (pts or arrival gap over 500ms, up to 5 lines per minute — the rest only in stats `src_big_n`), at the end of `shared stop …` and `shared restart …` ` up_s=… frames=… key_n=… src_gap_n=… src_gap_max_ms=… src_arr_max_ms=…` (over the lifetime of that server),
  and if the first 4 bytes (audio codec) cannot be read, `shared audio scid=… err="…"`.
- Entry: `reject tcp from=… reason=first_frame err="…"|unknown_type type=N n=…` (10-second deadline for the first frame, disconnect in the middle of a frame); a connection closed without a single byte (the app's reachability and path warm-up
  check) is not a rejection but `probe tcp from=… n=…` (one line per minute). When ending by signal the last line is `stopped why=signal sig="terminated" sessions= adb_streams= goroutines=` (no err field;
  other endings stay `stopped err=…`), `reject attach from=… session=<id> stream=N reason=no_session|bad_token n=…`
  (ATTACH arriving after the session closed), `reject attach from=… reason=bad_frame err=…`, `session id=… attach_drop stream=N why=dup|bad_stream from=…`, and when the adb state of HEALTH changes, `adb state from=ok to=unreachable|unauthorized|key_error`.

### On-screen keyboard (turning Redroid's AOSP LatinIME on and off)

Off by default; if a problem comes up, the user turns it on by hand from the app or the web. The reason is that when typing with the app keyboard (INJECT_TEXT, SET_CLIPBOARD), the
AOSP keyboard inside Redroid also pops up in the app's input field and covers the screen. It is a control path frame, so the app (TCP) and the web (`/ws`) behave the same.

- **IME_SET (0x16, viewer→relay)**: payload 1 byte (0 off, 1 on). Accepted only after the attach session has received OK or W_OK. Anything else (before ready, wrong length or value) is
  dropped and `session id=… ime_set_drop len= attach= ready=` is logged.
- **IME_STATE (0x17, relay→viewer)**: one UTF-8 line `state=on|off|unknown want=on|off by=default|app:<prefix4>|web:<prefix4> err=-|adb_fail|timeout`.
  - state: the actual state. on if `ime list -s` contains a `com.android.inputmethod.latin/.LatinIME` line. unknown if it has not been checked yet or adb fails.
  - want: the state the relay maintains (default off). by: the side that last changed want (the prefix as 4 hex digits; app and web prefixes are counted separately). err: the error of the last job.
  - When it is sent: once to that viewer right after attach OK or W_OK (the value remembered now), and to every ready attach viewer whenever a job that enforces or changes want finishes.
  - Receiving viewers: apps only if **HELLO bit4** is set; without it the frame is not sent
    (and the IME_SET of such an app is dropped). The web always receives it, since one WS message is one frame.
  - The field order is fixed as above. Fields may be appended at the end in the future, so receivers skip unknown fields.
  - Before receiving IME_STATE (before connecting), the receiver shows that it cannot be changed. The button shows **want** (if it showed state, when turning on failed the button would be off while want is on,
    so pressing it again would only send on and it could not be reverted). If state differs from want, or is unknown, or there is an err, that is shown separately. On press it sends IME_SET, shows "changing"
    and then aligns with the next IME_STATE.
  - Exactly one IME_STATE arrives for every IME_SET: even when the value is the same (it only checks and reports), and even on adb failure (`err=adb_fail`) or timeout (`err=timeout`).
    One job (check → change → check again) finishes within 10 seconds (5 seconds per shell call, including connecting). If an earlier job is running it waits its turn, so the receiver's timeout should be generous (e.g. 25 seconds).
- **Enforcing**: every time the shared server starts (whatever the why of `shared start`), it checks with `ime list -s` and aligns if it differs from want. Even if LatinIME comes back after Redroid is restarted,
  it is turned off again at the next shared server start.
- **Meaning and the future**: the meaning shown to users is "show Redroid on-screen keyboard" on/off. The one place to keep another input method (RemoteIme) enabled while it is off is the off command in the relay's `ime.go`. Even then the protocol and file values (on|off) stay the same.
- **Commands** (fixed text, no varying values, short adb `shell:` connection, 5 seconds): check `ime list -s`, on `ime enable com.android.inputmethod.latin/.LatinIME && ime set com.android.inputmethod.latin/.LatinIME`,
  off `ime disable com.android.inputmethod.latin/.LatinIME`. One job at a time; it checks again after changing.
- **Persistence**: want is stored in `STATE_DIR/ime` (the image's volume `/state`) in the form `on by=app:1234`. If it is missing or invalid, off. If STATE_DIR is empty, nothing is remembered.
- Clients drop unknown frame types, so a client that does not use this feature keeps working.
- Web: an "On-screen keyboard" row in the settings (same on PC and phone); the switch shows want. It is disabled after W_OK until IME_STATE and after disconnecting, and after a press until the next IME_STATE (after more than 25 seconds, "not responding").
  Web logs `Ui ime_set want= was_want= state=`, `Ime state= want= by= err=`, `Ime no_answer ms=`.
- Logs: `ime start want= by= state_dir=`, `ime sync why=first|settings|own|codec|capture_reset|exit want= was= now= result=ok|fail ms= err=`,
  `ime set want= by= was= now= result= ms= err=`, `ime save_fail|load_fail err=`.

### Remote input method (RemoteIme, an input method just for Redroid)

Why: the input field of Unity (2022.3) apps is a new window (EditText, `STATE_ALWAYS_VISIBLE`), and if no input method is active
it closes after 1.6 seconds. So our own input method `io.github.tunameatball.scrcpyrelay.ime/.RemoteIme` (android/ime, 0 permissions) is placed inside Redroid, and that input method puts the text from the client keyboard
into the current input field. Feature steps (referred to below by number): ⓪ skeleton · ① commit → ② focus notification → ③ composition → ④ hardening.

```
[app KeyboardDock] ┐                          ┌─ CTRL ─► scrcpy control socket (touch · back · home)
[web keyboard]     ├─ IME_EDIT(0x1D) ─► relay ┤
                   └◄─ IME_INFO(0x1E) ─       └─ adb OPEN localabstract:rv-ime ◄─► RemoteIme → InputConnection → app EditText
```

- **IME_INFO (0x1E, relay→viewer)**: one UTF-8 line. If down, `ime=down`; if up, `ime=up focus=0|1 show=0|1 kind=<kind> action=<n> sid=<n> ime_top=<n> disp_h=<n> comp=0|1`
  (② focus notification; the field order is fixed; fields may be appended later, so unknown fields are skipped). Once right after attach OK or W_OK, and every time up/down or a focus field changes.
  Apps receive it only if HELLO **bit5** is set (the web always). The relay sends in order per session and reads the latest value when sending (intermediate values may be skipped, but the last one is always correct).
  - focus: there is a current input field (the inputType of the input method's `onStartInput` ≠ TYPE_NULL). show: the input method window is visible (`onStartInputView`~`onFinishInputView`).
    **focus=1 show=1 = the app wants the keyboard** (open the client keyboard). When either becomes 0, get ready to close (the app after 300ms; if it is back to 1/1 in between, it stays as is).
  - kind: none|text|multiline|number|decimal|phone|datetime|password|email|uri (from the input field's inputType). For password, the client hides the preview and does not even log the character count.
  - comp: if 1, the input method accepts ③ COMPOSE and FINISH (0 for password fields). If it is missing or 0, the client does not send composition.
  - action: the EditorInfo IME action number of the input field (a chat field = usually 6 DONE). sid: goes up by 1 every time the input field changes (starts from 0 again when the input method process restarts).
  - Timing: after the app's input window appears, it takes under a second for the system to bind and show the input method; after that, input method → relay → client goes straight through without waiting.
- **IME_EDIT (0x1D, viewer→relay)**: `op u8 · sid u32 · …`. The relay passes it on as is to RemoteIme (if the input method is down, it is dropped and only the first time per session
  `ime_edit_drop why=…` is logged). Byte examples are in [ime_vectors.json](ime_vectors.json) (shared by the app, input method and web tests). The input method of ① and ② does not look at sid (it always inserts into the current field).
  The client may put in the last sid it received, or 0. The rule to drop stale sids exists only for COMPOSE in ③ (log `stale_n`).

| op | name | layout | input method action |
|---|---|---|---|
| 1 | COMMIT | u32 len · UTF-8 | `commitText(t, 1)` |
| 2 | COMPOSE | u32 len · UTF-8 | `setComposingText(t, 1)` (empty text = clear the composition). **If sid differs from the current field**, it is dropped and `finishComposingText` (log `compose_stale … stale_n`); dropped for password fields |
| 3 | FINISH | – | `finishComposingText` |
| 9 | HIDE | – | If the input method is visible, `requestHideSelf(0)`. Sent when the client closed the keyboard by the user's intent (close button, lowering the phone keyboard): as when the keyboard is lowered on a real phone, the app's input window either closes too (show=0) or a new show arrives when it is tapped again. Not sent when the app closed it first or when leaving the screen |
| 4 | DELETE | u16 before · u16 after | the delete key (KEYCODE_DEL) before times, forward delete (FORWARD_DEL) after times — the input field takes care of deleting a selection too |
| 5 | KEY | u16 keycode · u32 meta | one down/up pair (arrow keys, Tab, Home/End, PgUp/Dn) |
| 6 | ACTION | – | Enter: if it is a single-line field with an action, `performEditorAction` (chat field = DONE), otherwise the Enter key (same rule as LatinIME) |
| 7 | SELECT_ALL | – | `performContextMenuAction(selectAll)` |
| 8 | PASTE | u32 len · UTF-8 | same as COMMIT (it does not go through the system clipboard, so there is no 'pasted' toast) |

- **Client**: when IME_INFO is up, text in the keyboard field is gathered for 30ms into one COMMIT (no clipboard, no 120ms spacing, 4000 code points at a time); delete, Enter and arrow keys
  go as DELETE, ACTION and KEY (one press), sent in the same order on the control connection. When it is down, or if the connection drops while sending, the previous path (INJECT_TEXT, SET_CLIPBOARD, keycodes).
- **Web (PC)**: when IME_INFO is up, text that used to go through the clipboard (non-ASCII text, OS IME committed text) goes as COMMIT (gathered for 30ms, 4000 code points at a time), and paste as PASTE.
  Letter keys, digits, punctuation, Enter, delete and arrow keys stay as keycodes and INJECT_TEXT in ① (focus is unknown, so app shortcuts are preserved; in ② they go to the input method only when focus=1).
  Keycodes right after COMMIT or PASTE are sent 60ms later (so that they do not overtake on a different path; a temporary measure during ①). Web logs `Ime remote up|down`, `Input text via=commit|paste chars= edits=`.
- **Web (phone)**: with focus=1 show=1 the web focuses a hidden text field so that the phone's keyboard opens, and blurs it when typing ends (300ms after either becomes 0). The keyboard type and Enter key follow `kind` and `action`;
  for a password field suggestions are turned off. A phone keyboard gives almost no key codes, so text is read from composition and `input` events (COMPOSE, COMMIT), and delete and Enter from `inputType` (DELETE, ACTION).
  The field always holds one zero-width space so that delete has something to delete. A composition that the keyboard flushes within 1.5 seconds after the field closed is dropped. Event sequences and the expected bytes:
  [phone_kbd_vectors.json](phone_kbd_vectors.json). While the keyboard is up, the video shrinks above it in portrait; in landscape it keeps its size and moves up so that `ime_top/disp_h` (the line on which the app's input window sits) is above the keyboard.
  Without the VirtualKeyboard API (iOS Safari and others), or when no keyboard height arrives within 700ms, an "Open keyboard" button is shown. HIDE is not sent from the web.
- **Relay ↔ input method** (internal): frame `type u8 · len u32 · payload`. Input method→ HELLO (0x01 `v=2 app=… vc=<versionCode>`; up to 0.2.0 `v=1 app=…`) · STATE (0x02, one line `why= sid= focus= show= kind= action= input_type=`,
  no text or hints; cumulative counters at the end `edits_n= drop_no_ic_n= commit_fail_n= stale_n= bad_n= ver=<versionCode>`, `create_at=<ms>` if why=connect,
  and `why=edit_drop` once per 5 seconds on drops or failures) · PONG (0x12); relay→ EDIT (0x10, the IME_EDIT payload as is) · PING (0x11, every 5 seconds, disconnects if there is no reply for 15 seconds). The relay stays connected even when there are no viewers, and when disconnected
  it reconnects with a delay growing from 0.5 seconds → 10 seconds (if the input method is absent, `ime_link absent err=…` only when the reason changes). The input method disconnects if the peer uid is not 0 or 2000 (`peer_reject`).
- **Nonce handshake** (0.2.1~): any app in the device can open the abstract socket name `rv-ime` first, so the relay checks that it is talking to our input method. After HELLO:
  1. The relay sends a new nonce (32 random bytes) with one shell command: `am broadcast -n io.github.tunameatball.scrcpyrelay.ime/.NonceReceiver --es n <64 hex digits> >/dev/null 2>&1; settings get secure default_input_method`.
     The receiver is guarded in the manifest with `android:permission="android.permission.INJECT_EVENTS"` (a platform signature permission that only shell and root hold), and the component is explicit, so other apps can neither send nor see the value.
     (The adb shell of Redroid is uid 2000 and cannot hold a signature permission of this app, hence a platform one.) If the output, the selected input method, is not `io.github.tunameatball.scrcpyrelay.ime/.RemoteIme`, the relay rejects the link.
  2. Relay → AUTH (0x13, a 16-byte challenge). Input method → AUTH_MAC (0x03): the 32 bytes of `HMAC-SHA256(key=nonce, "rv-ime-auth-v1" ‖ challenge)`.
     The answer is empty if there is no nonce or it is older than 30 seconds (the relay sends the challenge right after the shell command, which it gives 5 seconds; the rest is margin for a slow device). A nonce is erased after one use. Example values: `auth` in [ime_vectors.json](ime_vectors.json) (shared by the input method and relay tests).
  3. The relay marks the link up only when the right answer arrives within 3 seconds, the same limit as opening the socket (a STATE that arrives meanwhile becomes the first state after up). Otherwise it disconnects and goes back to the reconnect loop (0.5 → 10 seconds).
     Log `ime_link reject why=<reason> hello="…" reject_n=N next_s=…` (one line only when the reason changes; for an input method without the handshake, `hint="old input method: …"` after hello says to update it). Reasons: `no_mac` (no answer or an empty one: an input method up to 0.2.0, or the nonce did not arrive),
     `mac_bad` (wrong answer: another app holds the name), `not_default` (another input method is selected), `nonce_fail` (the shell command failed), `write_fail`, `rand_fail`. The nonce and the answer are never logged.
     Input method log `nonce_set|nonce_bad`, `auth answer|no_nonce`.
  - **Mixed versions**: a new input method works with an old relay (no AUTH arrives, and it accepts edits without it). An old input method (up to 0.2.0) with a new relay is rejected with `no_mac`: clients get `ime=down` and
    use the previous path (INJECT_TEXT, SET_CLIPBOARD, keycodes) until the input method is updated. So install the new input method first, then update the relay. Clients need no change: IME_INFO and IME_EDIT stay the same.
- **Input method view**: one thin strip at the bottom (24dp, "typing with the phone keyboard"). An input method with height 0 is treated by the system as an invisible keyboard, and the Unity input window closes.
  Touches outside the strip go to the app. `onEvaluateInputViewShown` = always true (even with a hardware keyboard), no fullscreen mode.
- **Merged with the on-screen keyboard button**: off = turn off LatinIME and, if RemoteIme is installed, enable and select it (`ime disable LatinIME; ime enable RemoteIme && ime set RemoteIme`),
  on = select LatinIME (meanwhile the remote input method path is down → the previous path). Last field of IME_STATE `remote=selected|available|absent|unknown`. The check command is
  `ime list -a -s; echo ---; ime list -s; echo ---; settings get secure default_input_method`.
- **Security**: the input method has 0 permissions (no INTERNET), an abstract socket only, uid 0 and 2000 only. Text is never logged anywhere, not in the relay, the input method or the app (only op, character count and kind;
  for password fields not even the character count). At the end of the relay's HEALTH_OK, `ime_link=up|down ime_ver=<versionCode, 0 if unknown>`. Relay logs `ime_link up hello=…`, `ime_link state …`, `ime_link down why= secs= edits=`.
  `ime_link state <the received STATE as is (k=v, alphanumerics only)>` is always logged when a focus field changes, always when why=connect and `create_at` differs from the previous one (the input method process restarted),
  and otherwise, when why=edit_drop or why=connect, or when a problem counter field (`drop_no_ic_n commit_fail_n stale_n bad_n`, excluding edits_n, the normal input count) changed since the last line, up to one line per 5 seconds per link. IME_INFO stays limited to the focus fields.

### Resync (resending the GOP)

Redroid's encoder (`OMX.redroid.h264.encoder`) ignores key frame requests and emits a key frame only every 150 frames (2.5 seconds at 60 fps). When a viewer's decoding
breaks in the middle of a session (the app drops an incomplete UDP frame, a viewer queue overflows, the web media path reattaches or falls back from WT to WS), it used to freeze
on the last picture until the next key frame, up to 2.5 seconds. Resync puts the Hub's GOP cache (from the last key frame up to now, the same thing a viewer gets first when it
attaches) into that viewer's video queue again. Constants are `resync` in `constants.json`; the decision and drawing cases are in `resync_vectors.json` (the Go relay, the Kotlin app
and the TypeScript web client run the same table).

- **Announcement (backward compatible).** Viewer: HELLO attach flags **bit6** (`resync.HELLO_FLAG` = 64) = "I follow the catch-up drawing rule (below)". The relay resyncs on its own
  (queue overflow) only for bit6 viewers. Relay: **features u8** at the end of attach OK (after viewers), bit0 (`resync.OK_FEATURE` = 1) = RESYNC is accepted. Old apps read only up to
  viewers and do not know this byte. New apps send RESYNC only to a relay that set bit0 (an old relay would drop the unknown frame, but it is not sent).
  The web uses W_HELLO `resync: true` and W_OK `features` (see "Web" below).
- **RESYNC frame** (TCP 0x1F, viewer→relay, `resync.T_RESYNC` = 31): payload why u8 — 1 `udp_loss` (dropped a frame it could not complete and started waiting for a key frame),
  2 `decoder` (the decoder was recreated and must start from a key frame), 3 `reattach` (the media path was reattached), 0 or anything else `other`. There is no reply frame (the catch-up arrives as video).
- **What the relay does.** When it receives RESYNC (any viewer), or when a bit6 viewer's video queue overflows, it makes the decision below. On send, it empties that viewer's queue of video
  except session meta and config and puts in [video config · GOP] (the same "put first" items as when attaching, outside the overflow count). On wait, things stay as before (a UDP app
  waits for the key frame; an overflow skips to the next key frame). While the resent GOP has not been fully sent, or within 300 ms of the previous resync, it waits with `busy`.
- **Decision (send or wait).** Send only if the catch-up finishes before the next key frame.
  ```
  no_gop      : there is no GOP cache (right after a new video, or the GOP grew over 12MB and was dropped)
  busy        : see above
  too_big     : not a still screen and gop_bytes > MAX_BYTES (12MB = the GOP cap, so in practice no_gop comes first)
  remain      = key_interval_ms − gop_age_ms   (key_interval_ms: the observed key frame interval, 2500 if unknown)
  still       : the screen is still → send (est_ms = gop_bytes·8000 / cap_bps)
  key_late    : not an overflow and gop_age_ms > max(key_interval_ms, 2500) + MARGIN_MS → the time left is unknown: check only no_headroom, then send
  key_soon    : otherwise, remain ≤ MARGIN_MS (150)
  src_bps     = gop_bytes·8000 / max(gop_age_ms, 100)          source rate
  cap_bps     = the rate at which this viewer drained what was put first earlier (the GOP, measured), 2·src_bps if unknown. For UDP, the smaller of that and the pacing limit (PACE_MBPS)
  no_headroom : cap_bps ≤ src_bps
  catchup_ms  = gop_bytes·8000 / (cap_bps − src_bps)           time to send the GOP on top of the live stream
  key_sooner  : catchup_ms + MARGIN_MS > remain
  otherwise   : send (est_ms = catchup_ms)
  ```
  Why: waiting brings the picture back after remain; sending brings it back after catchup_ms. If the spare bandwidth (cap − src) cannot carry the GOP within remain, waiting is faster,
  and forcing it would delay the live frames too. Without a measured value, cap = 2·src, which sends only in the first half of the GOP (age ≤ (key_interval − 150)/2 ≈ 1.2 seconds).
  The burst goes only through the video path: over UDP only video goes through the pacer, and audio and control are separate, so they are not blocked. Over TCP, video, audio and control are separate connections.
- **Still screen.** When the picture does not change, Android feeds the previous frame to the encoder again only ten times, 100 ms apart, and then stops. No frames means no
  key frame, so counting down to the next one is meaningless: a viewer whose media path had just reattached would wait forever on the picture from before the break. When the
  third newest frame of the GOP is 200 ms old or more (below 15 fps, which includes the repeats), the relay treats the screen as still and sends the GOP at once. A viewer that was
  told to wait is checked again every 100 ms until the key frame arrives, so a screen that stops after the decision is covered too, including a bit6 viewer that is skipping after an
  overflow. Decisions while the screen moves at 30 or 60 fps do not change.
- **Catch-up drawing rule (viewer).** For each decoder output:
  1. If there is a catch-up target and `pts < target` → decode only, do not draw (`catchup`).
  2. Otherwise, if `pts ≤ the last drawn pts` → do not draw (`old`: the start of the resent GOP is earlier than the picture already shown).
  3. Otherwise draw (`render`). If there was a target, the catch-up ends here (`resync_ms` = since RESYNC was sent).
  The target is the latest pts received (including frames that could not be decoded) when RESYNC is sent. Session meta (a new video) clears both. A target not reached within 5 seconds is dropped.
  scrcpy video has no B frames, so pts grows in decoding order.
- **Logs.** Relay `session id=… resync why=request:<why>|overflow decision=send|wait reason=… gop_ms= gop_kb= est_ms= cap_kbps= src_kbps=` (per viewer, grouped to a few lines
  per 10 seconds, n=), and `resync_n= resync_wait_n= resync_kb=` on the session end line and the 1-minute line. App `Video resync why= ms= catchup_n= old_n= result=done|timeout`,
  Stats `resync_n=`. When an app freeze was caused by UDP loss and ended with a key frame, it is counted as `Stall kind=loss` (not `src`), with `stall_loss_n= stall_loss_ms=` on the end line.
- **Web.** W_HELLO has `"resync": true` (same meaning as app HELLO bit6 — an old relay ignores the unknown field), W_OK has `"features": <u8>` (bit0: RESYNC is accepted,
  0 if absent). The web sends RESYNC as a TCP frame (0x1F) on the control path (`/ws`): after a decoder error or decode exception why=2 `decoder`, and when it drops a
  frame it could not complete over WT and freezes, why=1 `udp_loss`: once per freeze like the app, and not within 500 ms of the previous request of any kind. The target is the latest pts
  whose header the assembler has seen, including frames dropped while frozen; session meta clears it (a new video may start its pts over). After the media path is reattached
  (disconnect, WT→WS) the relay resyncs by itself (`request:reattach`, only for a web client that sent `resync: true`), so the web only sets the target when the first session header
  of the new path arrives. That session header is treated as a repeat of the same video (if the size is the same) and does not clear the drawing rule.
  Fallback: if `old` lasts more than 90 frames (1.5 seconds), it is treated as a new video and cleared (`Video resync_old_reset n=`). Logs `Video resync why=reattach|decoder|udp_loss ms=
  catchup_n= old_n= result=done|timeout|new_video`, key frame wait `Video key_wait why= ms= key_ms= dropped=`, Stats `resync_n=`.
- **Off switch.** Relay `RESYNC=off`: features bit0 is not announced, RESYNC frames are dropped, and bit6 viewers skip to the next key frame on overflow like old viewers.
  The listen line at start shows `resync=on|off`.

### Late-join catch-up (0.2.1~)

When a viewer attaches, the relay first sends the GOP from the last key frame (up to one key frame interval old, 2.5 seconds on Redroid at 60 fps), faster than real time. Drawing all of it looks like fast-forward, so the viewer
decodes it without drawing. The app (`stats/GopCatchup.kt`) and the web (`web/src/catchup.ts`) follow the same rule; the bytes on the wire do not change. It is separate from the
resync drawing rule above: there the viewer knows the pts to reach (the newest one it received before the break), here it has received nothing yet and is not told how long the GOP is, so it has to watch the receive rate.

- **Constants.** `FAST_WIN_MS` 400 · `FAST_RATIO` 1.2 · `CLOSE_US` 34000 · `MAX_SKIP_MS` 5000 · `IDLE_MS` 80 (`consts` in [catchup_vectors.json](catchup_vectors.json)).
  - FAST_RATIO: live video arrives at 1.0 times the clock; 1.2 leaves room for network jitter, and a GOP that arrives more slowly than that hardly looks sped up.
  - FAST_WIN_MS: long enough to even out frames that arrive in bunches (24 frames at 60 fps). The first picture can stay up to about this much longer after the GOP has arrived, so it is not longer.
  - CLOSE_US: two frames at 60 fps, too small a delay to notice. MAX_SKIP_MS: the same limit as a resync catch-up; on a link that cannot catch up, moving video is better than a still picture.
  - IDLE_MS: more than two frame intervals at 30 fps (67 ms), so ordinary gaps between frames do not count, and shorter than the 100 ms after which the encoder repeats a still frame.
- **Rule.** `onInput(pts, now)` for each frame given to the decoder, `draw(pts, now)` for each decoder output. Session meta (a new video) starts over.
  1. Draw the first output (the key frame of the GOP), so the first picture is not delayed.
  2. Decode only, do not draw (`skip_n`), while the GOP is still arriving or the output is more than CLOSE_US behind the newest input. "Still arriving" means that the pts of the inputs of
     the last FAST_WIN_MS grew more than FAST_RATIO times as fast as the clock; a window shorter than half of FAST_WIN_MS also counts as arriving.
  3. Draw from the first output for which neither holds (`why=done`). MAX_SKIP_MS after the first output, stop skipping and draw (`why=timeout`).
  4. Keep the last skipped output; a newer output replaces it. When neither an input nor an output has come for IDLE_MS before the catch-up ended, draw the kept one (`idle(now)`, called about every 20 ms).
     A still screen sends nothing more (the encoder repeats the last frame only a few times), so rules 2 and 3 alone would leave the old key frame on the screen. This does not end the catch-up:
     the network may have paused in the middle of the GOP, and the rest must not look like fast-forward. Such a pause can show one picture from the middle of the GOP.
     Session meta, a new decoder and closing release the kept output without drawing it.
- **Stalls.** The time the first picture is held on purpose is not counted as a render gap or stall.
- **Test cases.** For each of `cases[]`, feed `events` in order: `[op, t_ms, pts_us]`, op 0 = `onInput(pts, t_ms)` (t_ms below 0: no arrival time, not used for the speed), op 1 = `draw(pts, t_ms)`, op 2 = `idle(t_ms)`.
  `expect.draws` has one digit per op 1 and op 2, 1 if drawn. Also compare `why`, `skip_n` (without the ones drawn by rule 4) and `result` (null while still catching up).
- **Log.** App and web `Decoder catchup ms= frames= span_ms= backlog_max_ms= skip_n= why=done|timeout`.

## Web (WebSocket)

The browser connects to the relay's two WebSockets through a reverse proxy that terminates TLS (e.g. Caddy, `https://relay.example.com`). The browser is always an **attach viewer** (it attaches to the shared
server). Constants are `tcp` (W_*, EVENT), `attach_stream` and `web_channel` in `protocol/constants.json`; example bytes are in
`protocol/web_vectors.json` (the web and relay tests both read it).

| path | used for | messages |
|---|---|---|
| `wss://…/ws` | control (main thread) | **one WS binary message = one TCP frame** (`type u8 · len u32 · payload`, the same frame as the app's control connection). Text messages are not used |
| `wss://…/ws/media` | media (worker) | The first message is an ATTACH frame (stream = 2 `WEB_MEDIA`). After that, one relay→browser message = `channel u8` + content |

Both paths accept only the Origins listed in `WEB_ORIGINS` (e.g. `https://relay.example.com`; plus `WEB_DEV_ORIGINS` for development) (otherwise HTTP 403, blocking cross-site WebSocket). Source addresses are filtered with `ALLOW_CIDR` (behind a reverse proxy this is the proxy's address; `X-Forwarded-For` is not trusted).
The HTTP entry is the relay's `HTTP_LISTEN` (default `0.0.0.0:27280`, called only by the reverse proxy), and the same place also serves the static files (go:embed) and `GET /api/health`
(JSON with the same values as HEALTH_OK except `ime_link` and `ime_ver`: `proto adb sessions adb_streams goroutines viewers shared`). Every response carries security headers such as CSP, COOP, COEP and CORP.
Web prefixes are counted separately from app prefixes: a web tab does not close a phone app session with the same number (replacement only among web tabs with the same prefix).

### Control path (`/ws`) frames

| type | name | direction | payload |
|---|---|---|---|
| 0x07 | W_HELLO | browser→ | UTF-8 JSON. Must be the first message (below) |
| 0x08 | W_OK | →browser | UTF-8 JSON (below) |
| 0x03 | ERR | →browser | reason code (same codes as the app, `constants.json` `err`). The connection is closed after it. The text shown on screen is chosen by the browser from the code |
| 0x10 | CTRL | browser→ | scrcpy control message bytes (same as the app: touch 32B, key 14B, back 2B …). Device messages are not sent to the browser. The web PC keyboard uses type 0 keys (letters, space, named keys, Shift meta), type 1 INJECT_TEXT (printable ASCII only, up to 300B), and type 9 SET_CLIPBOARD (sequence 0, paste 1 — text INJECT_TEXT cannot insert, such as Hangul, emoji, full-width and accented characters, IME committed text, paste). The relay passes the bytes on as is |
| 0x11 · 0x12 | PING · PONG | browser→ · →browser | t u64 (browser time in ms). Every second. Closed after 15 seconds of silence |
| 0x13 | STATS | →browser | one `k=v …` line (every 5 seconds, same fields as attach viewer STATS) |
| 0x14 | W_LOG | browser→ | one gzip member (a batch of log lines, every 30 seconds and on disconnect, at most 512KiB). The relay decompresses it (up to 2MiB and 2000 lines). **Upload off (default)**: only `Session` and `Stats` lines are written to its own log as `session id=… web <line>` and it replies LOG_INFO size=0 (the browser drops that batch). **Upload on (relay `LOG_UPLOAD=1`)**: appends the batch as is to the end of `viewer-logs/web-<4-digit prefix>/active.log.gz` (concatenated gzip is still gzip) and replies with LOG_INFO (size = active size, dirTotal, serverMs). On failure or queue overflow, LOG_INFO size=-1 (the browser sends that batch again later). When active exceeds 4MiB, it is moved to `seg-NNNNNN-<UTC yyyymmdd-hhmmss>.log.gz` (NNNNNN = the largest existing segment number + 1; if that name exists it is not moved — nothing is overwritten). If the move fails but the append succeeded, it replies with success and tries the move again on the next append (so the same batch is never appended twice). Uploaded files are never deleted. Limits are the same as for log frames, 32MB per file and 256MB per folder, plus 512MB total over all web-* folders (a web prefix is created anew when the browser storage is cleared). Batches left in the queue when the session closes are uploaded without a reply (the batch right before the disconnect). In the relay's own log only `Session` and `Stats` lines are written |
| 0x15 | EVENT | →browser | **Reserved (not sent; to be defined when a use comes up)** — the relay does not send it now. Only receiving code remains in the web (UTF-8 JSON `{"event": "...", ...}`, understands `restart` and `viewers`) |

W_HELLO:

```json
{"ver":1, "prefix":9201, "maxFps":60, "maxSize":0, "audio":"raw", "apply":false, "want":"ws", "maxDatagram":0, "client":"web/0.1 Chrome/143 Android"}
```

- `prefix`: each browser picks a random 15-bit value (0~0x7ffe) once, the first time, and keeps it in `localStorage`. When the same prefix attaches, the old viewer is closed (same rule as the app; the old side gets ERR `replaced`).
- `maxFps`, `maxSize`, `apply`: same as the server settings and bit3 of HELLO attach (allowlist `constants.json` `shared.MAX_FPS` and `MAX_SIZE`; outside it, ERR `bad_settings`).
- `audio`: the audio this viewer will receive, `"raw"|"flac"|"opus"|"off"` (same as the audioCodec byte and bit0 of attach). It does not restart the server.
- `want`: `"ws"` or `"wt"` (if the browser has WebTransport). If wt, and the relay has the WT entry enabled, W_OK gets a `wt` field.
  `maxDatagram` is not used (0). The relay adjusts the datagram size by itself on the WT connection (see "WebTransport media path" below).
- `resync` (optional): `true` = this client follows the catch-up drawing rule (same as HELLO attach bit6, see "Resync" above).
- `bitrateKbps`, `codecs`, `codecPref`, `ownIfAlone` (optional): the settings tail, with the same meaning as the app's (0 = the relay's default bit rate, codec bits, 0~2, true/false).
  `bitrateKbps` must be there for the relay to look at the other three; they default to H.264 only, automatic and false. Wrong types: ERR `bad_settings`.
- Unknown fields are ignored (so that fields can be added later). If a field is missing or has the wrong type, ERR `bad_settings`.

W_OK:

```json
{"session":305419845, "token":3735928559, "name":"redroid14_x86_64", "codec":1748121140, "maxFps":60, "maxSize":0, "audio":"raw", "viewers":2, "shardSize":0, "features":1}
```

- `session`, `token`: used for the ATTACH of the media path (u32, decimal). `codec`: video codec id (`constants.json` `scrcpy_codec`, H264 or H265).
- `maxFps`, `maxSize`: the current server values. `audio`: the audio actually received (`"raw"|"flac"|"opus"`; `"raw"` if the encoder could not be created; `"off"` if audio is off). `viewers`: the count including itself. `shardSize`: 0 (not used).
- `wt` (only when want is `"wt"` and the WT entry is on): `{"url":"https://relay.example.com:27201/wt", "hash":"<base64 SHA-256>", "token":"<32 hex>"}`.
  The host name of `url` is the host name of the `/ws` Origin, the port is the WT entry's. `hash` is the SHA-256 of the WT certificate DER (browser `serverCertificateHashes`). `token` is for this session, single use, within 10 seconds.
- `features`: bit0 = RESYNC is accepted (0 when the relay runs with `RESYNC=off`). Old relays do not send it (absent = 0). The other bits are those of attach OK.
- Only for a W_HELLO with `bitrateKbps`: `"bitrateKbps":8000, "capSupported":false, "encoder":"OMX.redroid.h264.encoder", "codecPref":0, "codecAvail":1, "codecWhy":0` (`encoder` is `""` for the
  device's default), and with `ownIfAlone` also `"pick":"own"|"follow"|"recent_change"|"apply"`.

### Media path (`/ws/media`)

1. The browser sends an ATTACH frame: `type 0x04 · len 9 · session u32 · token u32 · stream u8 = 2`. If it is wrong, an ERR frame (`no such session`) is sent and the connection is closed.
2. After that, each relay→browser WS binary message is one of the following (video and audio are mixed on one path. Queueing and skipping are the same as for attach viewers):

| channel u8 | following content | meaning |
|---|---|---|
| 0 `VIDEO` | scrcpy 12B header + data | video packet (a session meta is header only: session bit, width, height). On attach, meta → config → GOP come first |
| 1 `AUDIO` | scrcpy 12B header + data | audio packet (the format is the last `AUDIO_CODEC`) |
| 2 `AUDIO_CODEC` | codec u32 | audio format (`scrcpy_codec` RAW, FLAC, OPUS). Once before the first audio, and again when the format changes. 0 means audio is off |

- The 12B header is the same as scrcpy's: `pts_and_flags u64` (bit63 session meta, bit62 config, bit61 key) · `size u32` (height for a session meta). Redroid does not set the key bit, so
  the browser recognizes key frames by IDR (NAL 5) (same rule as the relay).
- There are no browser→relay messages after ATTACH (if one arrives, the connection is closed). Control goes only through the control path.
- If the media path closes, the control path stays alive (the browser can ATTACH again within 10 seconds). On reattach, the relay first resends the last session meta and video config,
  sends video from the next key frame (the P frames in between cannot be decoded; a client that sent `resync: true` gets the GOP again instead when the relay decides to send, see "Resync"), and resends the audio format (channel 2). If nothing attaches within 10 seconds after W_OK or after a disconnect,
  the session is closed (end line reason `video_ws: media attach timeout`). When the control path closes, the session ends and the media path is closed too.
- Relay logs: `session id=… media_lost err="…"`, `session id=… media_reattach n=<nth time> gap_ms=<outage duration>`.

### WebTransport media path (`/wt`)

A media path that can be used instead of `/ws/media`. The layout and receive rules are the same as app UDP (the "UDP" section: VIDEO, AUDIO, AUDIO_PIECE, NACK, U_PING, and "App receive rules"), and one UDP packet = one WT datagram.
Control and logs stay on `/ws` as now.

1. Using W_OK `wt`, the browser opens `new WebTransport(url + "?s=<session>&t=<token>", {serverCertificateHashes:[{algorithm:"sha-256", value:hash}]})`.
   The relay checks the source address (`ALLOW_CIDR`, filtered before QUIC), the Origin (web origin) and the token (single use, 10 seconds, that session); if wrong: 403, 401, 404 (no session), 503 (more than 8 concurrent WT).
2. Once it is open, the browser sends a `U_HELLO` datagram (type 0x20, token = W_OK `token` as u32). The relay replies with `U_HELLO_ACK` (confirms the upstream path). The relay starts sending as soon as it is open (the Hub sends meta, config and GOP first).
3. Video as VIDEO shards (RS parity), audio as AUDIO and AUDIO_PIECE. Differences from app UDP:
   - The cap on shard and piece size starts at 1200; if QUIC says a datagram is too large (quic-go `DatagramTooLargeError`), it is reduced to that limit − 32 (starting with that very frame; error if below 600).
     The block arithmetic (data = ⌈block/cap⌉, parity = max(1, ⌈data×0.2⌉)) is the same with the cap in place of 1200 (proto `ShardFrameMax`, `PieceAudioMax`). For example, 1215B on a local network.
   - Congestion threshold: if sending a video frame that is not a key frame or config takes more than 50ms longer than its rate share (bytes ÷ `PACE_MBPS`), the remaining shards are dropped (`wt_late_drop_n`). The browser handles it with NACK and waiting for a key frame.
   - raw audio is also counted with the single AUDIO_PIECE seq (a web session has one format).
4. Browser → relay datagrams are only U_HELLO, U_PING (→ U_PONG) and NACK. 400 per second; datagrams exceeding that or 600B, or with a wrong session number, are dropped (`wt_in_drop_n`). NACK resend rules are the same as app UDP (1 second, 256 frames, twice per shard).
5. Fallback: the browser ATTACHes on `/ws/media` if there is no WT (with datagrams), if it does not open within 3 seconds (`wt_timeout`), if no datagram arrives within 3 seconds after opening (`wt_no_data`),
   if it closes while watching (`wt_closed`), if there is no datagram at all for 3 seconds while watching (`wt_silent`: the browser sends U_PING every second, the relay U_PONG),
   or if video stalls for more than 3 seconds out of the last 5 seconds (`wt_poor`). A failure to open and `wt_poor` are remembered for 30 minutes, during which want is "ws" (ignored if the address has `?wt=on`).
   Safari has `createWritable()` instead of `datagrams.writable`, so whichever exists is used.
   When `/ws/media` attaches, the relay immediately closes that session's WT together with its QUIC connection (`wt close why=ws_attach` — to release sends waiting in the datagram queue when the UDP path is dead)
   and switches to WS. As with a reattach, meta and config first, video from the next key frame (or the GOP again, see "Resync").
   When WT closes, after `media_lost path=wt` it waits 10 seconds for `/ws/media`. WT is accepted only as the first attach of the session (no WT after WS).
- Certificate: an ECDSA P-256 self-signed certificate made in memory when the relay starts (13 days; renewed when less than 6 days remain). It is never written to disk or logs. The hash is given only through W_OK
  (it rides on top of the reverse proxy's real TLS, so even though it is self-signed the man-in-the-middle risk does not increase).
- `https://<web origin host>:<WT port>` is added to CSP `connect-src`.
- Relay setting `WT_LISTEN` (default `0.0.0.0:27201`; `off` disables it: W_OK has no `wt`, so every browser uses `/ws/media`). WT does not go through the reverse proxy: the browser connects directly to UDP 27201 on the host named in the page's origin,
  so that name must resolve to the relay host, the port must be published with the same number and the browser's address must be in `ALLOW_CIDR`; otherwise the browser falls back to `/ws/media`. Open 27201/udp only to your LAN or VPN range with a firewall.
- Relay logs: `wt open from=…`, `wt hello ms=…`, `wt shard_max=… max_datagram=…`, `wt end secs=… pkts=… shard_max=… nack_n=… resent_n=… late_drop_n=… in_drop_n=…`,
  `reject wt from=… reason=origin|bad_query|no_session|token|cap|upgrade`, `wt cert new not_after=…`. STATS has `relay_mode=wt` and at the end `wt_shard= wt_late_drop_n= wt_in_drop_n=`.

### Metrics (web)

STATS fields are the same as for attach viewers. The web side's `Stats` line uses the app's field names (`transport=ws|wt`, and for wt the app udp fields at the end
`udp_loss_pct fec_recovered_n nack_n nack_recovered_n frame_drop_incomplete_n frozen_loss_ms reorder_n late_shard_n shard_gap_max_ms aud_udp_lost_n aud_udp_recovered_n aud_udp_lost_whole_n aud_udp_lost_partial_n`,
web logs `Media wt_ready ms= max_datagram=`, `wt_up ms=`, `wt_fallback why=wt_timeout|wt_no_data|wt_closed|wt_failed|wt_error`, `wt_summary …`, `Session transport=ws why=…`. With address `?wt=off`, want is ws); fields that exist only on the web are `client dec_hw dec_queue_max dec_n dec_q0_n dec_q0_avg_ms dec_q0_p95_ms canvas_drop_n aud_pts_fill_ms aud_pts_jump_n aud_gain aud_out_latency_ms aud_base_latency_ms aud_ctx aud_burst_frames aud_hold_min_ms aud_codec`
(`aud_pts_fill_ms` = silence filled in where audio was lost, `aud_pts_jump_n` = number of times it re-anchored on a pts that jumped by more than 200ms or backwards, web log `Audio pts_jump n= gap_ms= level_ms= fill_ms=`).
Filling is done only on packets for which the WT assembler reported 'previous packet lost' (other jumps over 10ms are re-anchored).

Web log format (aligned with the app log rules): the line prefix is `2026-01-02T15:04:05.000+00:00 <tag> …` (date, time zone). The first line of an uploaded batch is
`Log batch seq= lines= drop_n= tab= session=` (seq starts from 1 per tab — tells overlaps from gaps). On the first LOG_INFO and every 10 minutes
`Clock offset_ms= relay_rtt_ms= remote_ms=` (serverMs − the midpoint of when it was sent). Per page `Page start <client> prefix= build=<commit7>.<src hash8> tab= epoch_ms=`,
`Page env screen= dpr= win= cores= mem_gb= gpu= ua_full= coi= wt= adec= cstream=`. Per connection `Config why=connect fps= audio= sound= audio_gain= info= mode_pref= mode= hq= ime_compose= wt_fail_age_s= query=`,
on change `Config <name>= from=`. At the end of each session `Session end reason=user|lost:<why>|error:<code>|hidden|other_tab|tab_close|setting_<why> session= length_ms= frames= transport= retry_n=`
and `Session summary … fps_avg= fps_min= recv_avg= stall_render_n/ms= stall_net_n= stall_src_n= render_gap_max_ms= drops= bytes= fps_setting=` (for a tab close they are stored in localStorage at pagehide and sent on the next visit).
Disconnects: `Ctrl closed code= reason= clean= alive_ms= last_pong_ms=`, `Media lost code= reason= clean= alive_ms=`, for WT `wt_closed close_code= reason=` or `err= source= stream_code=`;
on reconnect `Session restored outage_ms= tries= why_first= transport=`, `media want=ws why=no_webtransport|no_datagrams|query_off|wt_fail_memory age_s=|relay_no_wt`.
Errors: `Page js_error|unhandled_rejection msg= src=<file:line:col>`, `Worker …` (the same text up to 3 times per minute). The Stats video line has `main_long_ms_max= main_long_ms_sum= main_lag_max_ms= worker_lag_max_ms=`,
and for wt the browser getStats fields `wt_rtt_ms= wt_rtt_var_ms= wt_min_rtt_ms= wt_pkt_lost_n= wt_dgram_in_drop_n= wt_dgram_out_lost_n= wt_dgram_out_expired_n= wt_bytes_in=` (difference over the 5-second window, `-` if unknown).
Sharpening of enlarged video (PC layout only): `Video hq on scale= box=<video area in device pixels> video=<frame size>` or `Video hq idle why=setting|phone|scale|loading|auto_off scale= box= video=` when the
state changes (`scale` = the area is not larger than the frame), `Video hq auto_off why=gpu_slow|cpu_slow|load|init|error|context_lost err=` when it turns itself off for this page. The Stats video line
has `hq=on|off|-` (`-` in the phone layout) and, while on, `hq_n= hq_ms_avg= hq_ms_max= hq_behind_n=` (frames drawn, time of the draw call, frames whose GPU work had not finished by the next frame).
App text field: after each use one line of event counts without text, `Ime phone_input|pc_input sid= ms= keydown_n= key229_n= comp_n= compend_n= beforeinput_n= input_n= sent_n= stale_drop_n= dup_delete_n= active=`, on a phone also
`refocus_n= kb_open= kb_h=` (not written if a password field was involved; `Input text` lines are not written for one either). Phone keyboard: `Ime phone_kbd show via=focus|button why= active=`, `phone_kbd open|closed h= via=vk|vv|mode`,
`phone_kbd hide why=`, `phone_kbd button why=no_vk|no_show|closed_by_user win_h= vv_h= active=`, `phone_kbd refocus from= n=`.
Every minute `Perf js_heap_mb= js_heap_limit_mb= log_queue_n= log_drop_n=`, every 5 minutes `Perf ua_mem_mb= took_ms=` (measureUserAgentSpecificMemory on an isolated page).
`aud_gain` = the multiplier for audio volume (3 decimal places, 100%→1.000, 70%→0.251, 0%→0.000; separate from muting audio; same scale as the app). The setting is 0~100% (in steps of 5); the multiplier is silence at 0%, otherwise 10^(40×(p/100−1)/20). On change, log `Audio gain pct=<p> db=<dB|mute> from=sheet`.
The audio fields have the same names and order as the app's `AudioPlayer.STATS_FIELDS` (`aud_trk_q_ms` = worklet output ring, `aud_play_lat_ms` = output ring + outputLatency, `aud_play_lat_max_ms` is `-`).
At the end of a session one `Audio summary …` line (the audio fields of the app summary + `aud_track_underrun_n aud_hold_ms aud_ring_drop_ms aud_pts_fill_ms aud_pts_jump_n`)
The web fetches its audio receiver as a separate script. Audio that arrives before the script is queued (the format and config always, packets for 100 ms): `Audio chunk ms= queued_n= drop_n= fail_n=`
once per session when it had to wait. A failed fetch is tried again every 2 seconds, 5 times in all (`Audio chunk_fail n= retry=0|1`); after that the session goes on without audio.
The relay's session lines add ` web=1 client="…"` to the attach session lines.

## UDP

Common 8-byte header: `ver u8(=1) | type u8 | flags u16 | session u32`. What follows depends on the type.

| type | name | direction | following |
|---|---|---|---|
| 0x20 | U_HELLO | app→relay | token u32 |
| 0x26 | U_HELLO_ACK | relay→app | none |
| 0x21 | VIDEO | relay→app | below |
| 0x22 | AUDIO | relay→app | below |
| 0x23 | NACK | app→relay | frame u32 · block u8 · n u8 · shard u16 × n (n=0 means all data shards of that block) |
| 0x24 | U_PING | app→relay | t u64. Every second (for NAT and detecting silence). The relay returns it as is with U_PONG (0x25), including anything appended. Since 0.3.0 the app appends the last round trip it measured: rtt_t u64 · rtt_ms u16 (26 bytes in all; see "Reporting the round trip") |
| 0x27 | AUDIO_PIECE | relay→app | below. When the audio codec is raw, and when a flac or opus frame exceeds 1100B |

**Reporting the round trip.** rtt_t is the t of the U_PING that came back (0 = nothing measured yet, rtt_ms is then 0), rtt_ms the time until its U_PONG arrived, at most 65535.
The app repeats the last values while no PONG arrives; the relay counts each rtt_t once. It only writes them to its log (`rtt_*` in the session lines) and does not change how it sends. The relay answers
U_PING at once, not through the video queue, so the value shows the network's delay and not the relay's. Shorter packets (0.2.x apps) are read as before, and older relays return
the longer ones unchanged. Browsers do not send the tail, because the relay knows the round trip of QUIC. Test values: `vectors.json` `uping`.

flags: bit0 key frame (contains an IDR NAL, for H.265 an IRAP NAL; the relay checks), bit1 config packet (SPS, PPS), bit2 resent (NACK response).

### VIDEO (32-byte header + shard)

```
0  ver u8 | 1 type u8 | 2 flags u16 | 4 session u32
8  frame u32            frame sequence number (from 1 within the session, without gaps)
12 block u8 | 13 blocks u8
14 shard u8 | 15 data u8 | 16 parity u8 | 17 rsv u8
18 shardSize u16        shard size of this block (the last data shard is zero-padded)
20 frameLen u32         scrcpy packet data length (excluding the 12-byte header). height for a session meta packet
24 head u64             the first 8 bytes of the scrcpy header as is (pts, config, key, session bits)
32 shard bytes[shardSize]
```

- Frame data is split into blocks: one block is up to 200 data shards (1200B × 200 = 240000B); the last block is the remainder.
- Per block, shardSize = ⌈block length / data⌉ (1200 or less), data = ⌈block length / 1200⌉.
- Parity = max(1, ⌈data × 0.2⌉). Reed-Solomon GF(2^8), polynomial 0x11D, Backblaze matrix (Vandermonde × inverse of the top data rows, same as the klauspost/reedsolomon default).
- Session meta packets (scrcpy session bit) and zero-length packets are sent 3 times as header only, with data=0, parity=0 and no shards (the app uses only one of them, by frame number).
- Config packets (SPS, PPS): the relay remembers the last one and sends it again before key frames with a new frame number (Redroid puts SPS and PPS into key frames, so it is usually redundant).
- Send rate: shards are sent out evenly at `PACE_MBPS` (default 40Mbps, burst 16KiB), so that a 130KB key frame does not pour out all at once.
- Resend: the relay remembers the shards of the last 1 second and 256 frames. On a NACK it sends those shards again with flags bit2 set. The same shard at most twice.

### AUDIO (36-byte header + data)

```
0  ver u8 | 1 type u8 | 2 flags u16 | 4 session u32
8  seq u32              audio packet sequence number (from 1)
12 codec u32            the first u32 of the audio stream (codec id, or 0=off, 1=error) — carried in every packet so it is known even if the start is lost
16 head u64             the first 8 bytes of this frame's scrcpy header
24 len u16 | 26 prevLen u16
28 prevHead u64         header of the previous frame (0 if prevLen is 0)
36 data[len] · prevData[prevLen]
```

- The previous frame is carried along, so a single loss is filled in by the next packet. Config packets (flac and opus config packets) are sent separately the first 3 times (0, 50, 200ms, same seq).
- AAC (codec 0x00616163) is not produced by the current relay; it is kept in `constants.json` for the test vector `audio`.
- flac, opus (attach, relay encoder): if the frame (data) is **1100B (`sizes.UDP_AUDIO_MAX`) or less, AUDIO**, otherwise AUDIO_PIECE (below, same piece and parity rules as raw).
  **The two layouts share one seq counter** (config packets also use that same seq): the receiver merges AUDIO and AUDIO_PIECE in seq order and decodes them as one stream.
  The prev of AUDIO is carried only when the frame with the immediately preceding seq went as AUDIO and carrying both does not make the packet exceed 1232B (VIDEO packet cap 32+1200) (exceeding it causes IP fragmentation).
  Otherwise prevLen 0. Opus 128kbps 10ms frames are around 160B, so always AUDIO + prev; FLAC is 2~4KB when there is sound, so AUDIO_PIECE, and AUDIO when silent or quiet.
- **seq of config packets**: config can also arrive mid-stream (shared server restart, etc.). A config uses one seq (the two resends have the same seq),
  and the sender does not carry the frame before the config as prev in the AUDIO right after the config. The receiver does not count the config seq as missing and treats everything up to that seq as received
  (only the gap before it is lost). Tests: relay `TestUDPAudioNoPrevAcrossConfig`, app
  `midStreamConfigSeqIsNotLossNorDuplicate`. The web client follows the same rule (`web/src/wt/assembler.ts`).

### AUDIO_PIECE (32-byte header + piece)

If the audio codec is raw (`0x00726177`, scrcpy `audio_codec=raw`: 48kHz stereo s16le; for the shared server 1024 samples = 21.33ms = 4096B, about 1.5Mbps), this is used instead of AUDIO.
flac and opus send only frames over 1100B this way (AUDIO section above; seq is counted together with AUDIO. The codec field is that format's id).
Carrying the previous frame in AUDIO as well would make 7.7KB, which over WireGuard (MTU 1420) is split into 6 IP fragments, and losing just one fragment loses the whole packet.

```
0  ver u8 | 1 type u8(0x27) | 2 flags u16 | 4 session u32
8  seq u32              audio frame sequence number (from 1)
12 codec u32            the first u32 of the audio stream (raw) — carried in every piece so it is known even if the start is lost
16 head u64             the first 8 bytes of the scrcpy header
24 frameLen u32         frame data length
28 piece u8 | 29 data u8 | 30 parity u8 | 31 rsv u8
32 piece bytes          piece size = packet length − 32
```

- One frame = one block: data = ⌈frameLen / 1200⌉, piece size = ⌈frameLen / data⌉ (the last data piece is zero-padded), parity = max(1, ⌈data × 0.2⌉).
  RS is the same as for VIDEO (GF(2^8), 0x11D, Backblaze matrix). 3840B → 4 data (960B) + 1 parity, five 992B packets.
- Overhead (every 20ms): parity 960B + header 32B × 5 = 1120B (+29%), plus UDP/IP 28B × 5 = 140B separately. About 2.0Mbps in total (app layer).
- The relay sends the pieces in order right away (no pacing, 5KB every 20ms). There is no resend (NACK).
- App: as soon as any data-count pieces have gathered, it reconstructs and outputs the same scrcpy audio packet (header + data) as the tcp path. A single lost piece is filled in
  without waiting (aud_udp_recovered_n). If two or more are lost in one frame, those 20ms are skipped: counted as lost (aud_udp_lost_n) when a later frame completes,
  and pieces that arrive after that are reclassified as late. Later audio is not held back while waiting for an earlier frame.
- Why there is no NACK: the LTE round trip (50~80ms) is close to the audio target buffer (70ms at start on cellular), so resends tend to arrive too late for playback, and holding back
  later frames while waiting causes underruns. LTE losses usually come in bursts (handover, fading), and then neither NACK nor parity can fill them. Only isolated
  single losses are filled immediately by parity.
- tcp-relay is a byte stream, so nothing changes there for raw either (the relay copies the audio stream as is).

### App receive rules

- Per block, as soon as data-count shards have gathered (any of them, including parity), it reconstructs immediately. If it reconstructed with a data shard missing, fec_recovered.
- Frames are fed to the decoder in order. An incomplete frame is NACKed only when there is **evidence of loss**: if a later frame has started arriving or a shard number was skipped
  in the same block, once 10ms (reordering allowance) after that; immediately when a later frame completes. For latency spikes where everything arrives late, it does not NACK and waits
  (in a test, NACKing on a 30ms timer gave 0 loss but 155 NACKs and 271 resends). If it is still short, once more 60ms later (resends can be lost too — at 5% loss one frame froze for 1.5 seconds because of this);
  if it is not filled within 150ms after the first NACK it is dropped, and even without evidence it is dropped 1 second after it was first seen.
  If it is completed with shards that came through NACK, nack_recovered. A frame of which not a single shard arrived is detected by the gap in numbers and NACKed as a whole.
- After a frame is dropped, non-key frames are not fed to the decoder until the next key frame (the last good picture is kept; counted in frozen_ms together with the cause). If the relay accepts RESYNC, the client asks for the GOP again at the first drop (why=1 `udp_loss`, at most once per 500ms; see "Resync"). Error concealment is not used.
- Audio drops duplicates by seq, and a missing previous frame is filled in from the prev of the next packet. Late audio follows the existing jitter buffer rules.
