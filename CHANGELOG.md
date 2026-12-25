English | [한국어](CHANGELOG.ko.md)

# Changelog

Notable changes to scrcpy-relay. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and the whole repository shares one version number ([Semantic Versioning](https://semver.org/), file `VERSION`).

## [Unreleased]

## [0.3.2] - 2026-12-25

**Updating from 0.3.1:** update the relay, the app and the web client in any order. Updating only the relay already fixes the
first connection; the new app and web client add the message. The input method did not change.

**Not checked yet:** a really slow device and a real Redroid. The relay was tested with a simulated slow device, the web
client with it in a browser. The app's new message has not been seen on a screen yet.

### Fixed

- **Slow devices, first connection**: when the device needed more than 12 seconds to start, the first connection failed, and
  the web client stopped at an error screen. Now the web client is given more time, and a client that still has to stop
  waiting is told that the device is starting. It connects again by itself and waits for the same start (older apps and web clients
  too), and the new app and web client say "The device is slow and still starting" (PROTOCOL "Hub").
- **Relay, slow devices**: the relay now waits up to 15 seconds (was 8) for the server on the device to open. If the server
  ends before that, the relay reports it at once instead of waiting. A device already known to be Redroid gets 3 seconds
  instead of 8 to send its encoder list, because the choice is the same without it.
- **Relay, renamed Redroid images**: a slow Redroid that reports another product name now also gets Redroid's encoder. The
  relay asks for `ro.hardware`, only when the list is late and the product name does not say Redroid.

## [0.3.1] - 2026-12-25

**Updating from 0.3.0:** update the relay and the app in any order. The web client, the input method and the protocol between
them did not change. From an older version, read the notes of the versions in between first.

**Not checked yet:** the encoder fix was tested with a simulated device only, not with a really slow device or a real
Redroid.

### Fixed

- **Relay, slow devices**: if the device did not send its encoder list within 8 seconds, the relay tried to start with
  Redroid's encoder name, so a slow phone or emulator could not start at all. Now the relay uses what it
  chose from this device's last list. If it has not read one yet, it uses Redroid's name only for a device that says it is
  Redroid when it connects, and the default H.264 encoder for any other device. If Redroid's name fails, the next start uses
  the default. A list that arrives up to a minute late is used the next time the server starts; the running video is not
  interrupted. Redroid starts with the same encoder as before, unless its image reports another product name and it is too
  slow to answer: set `VIDEO_ENCODER` then (PROTOCOL "Hub").
- **App, large text**: a long label no longer touches the switch or buttons next to it in the view settings and the
  settings screen ("Show text while typing" in English at font size 1.3).

## [0.3.0] - 2026-12-24

**Updating from 0.2.1:** update the relay, the app and the web client in any order. 0.2.1 and 0.3.0 work together; new settings
stay dimmed until the relay is updated. The input method did not change. From 0.2.0 or earlier, install the new input
method first (see 0.2.1).

**Not checked yet:** a real phone as the device (its hardware encoders and the "Allow USB debugging?" window), and H.265 on
a real phone's decoder. What was checked is listed in README "Limitations".

### Added

- **Relay, H.265**: when the device has a hardware H.265 encoder and every viewer can decode it in hardware, the relay uses
  H.265, which looks better at the same bit rate. Otherwise it stays on H.264, as it does with Redroid unless you set `VIDEO_ENCODER_H265`. A viewer that cannot
  play H.265 (for example a 0.2.x app) switches everyone to H.264, and if H.265 fails the relay goes back to H.264 by itself.
  New variables `VIDEO_CODEC` and `VIDEO_ENCODER_H265` (PROTOCOL "Choosing the codec").
- **App, status notices**: a short note at the top of the video tells you when the video is late (and whether the network is the
  cause), when the app has reconnected, when another device changed the settings, and when the codec changed. You can turn
  them off in the view settings ("Show status notices").
- **App and relay, round trip**: over UDP the app now measures the round trip and tells the relay, which writes it to its log
  (`rtt_*` in the session lines; PROTOCOL "Reporting the round trip"). Older apps and relays keep working.
- **Web and app, H.265**: both can play H.265 where the browser or phone decodes it in hardware. The view settings have a new
  "Video codec" (Auto or H.264).
- **Web and app, bit rate setting**: choose Auto, 4, 8, 15 or 25 Mbps in the view settings. It is dimmed, with the reason, when
  the device's encoder ignores it (Redroid) or the relay is older than 0.3.0.
- **Web and app, settings per device**: each device remembers its own frame rate, bit rate and codec. They are used when it watches
  alone; when others are watching it follows the running settings and says so, without forgetting its own.
- **Relay, video bit rate**: `VIDEO_BIT_RATE_KBPS` sets the bit rate (2000 to 25000, default 8000 as before). Redroid's encoder
  ignores the bit rate, so its server command stays the same as in 0.2.1. With the software
  encoder of an Android 14 emulator the video followed the setting.
- **Protocol, settings tail**: a viewer can now also ask for a bit rate, say which video codecs it can decode, and ask that its
  settings be used only while no other device is watching. The relay answers with the values in use. Older apps, browsers
  and relays keep working: without the tail every byte is the same as in 0.2.1
  (PROTOCOL "Settings tail").
- **Relay, automatic video encoder**: devices other than Redroid no longer need an encoder name. The relay asks the device
  once which encoders it has. With Redroid's encoder the server command is exactly the same as in 0.2.1; without it the
  relay uses the device's default encoder and asks for a key frame every 2.5 seconds. New variables `VIDEO_ENCODER` and
  `VIDEO_KEY_INTERVAL_S` override this. `DEV_VIDEO_ENCODER` still works, and now also gets the 2.5-second interval unless
  `DEV_VIDEO_CODEC_OPTIONS` is set. Checked with an Android 14 emulator.
- **Relay, adb authentication**: the relay can now connect to devices that ask "Allow USB debugging?", not only to Redroid.
  It makes an RSA key in `STATE_DIR` the first time a device asks (mode 0600, never logged). `adb tcpip` is not encrypted:
  use it only on a trusted network or VPN (README "Using a regular Android device"). The web and the app now tell "the
  device hasn't allowed the relay" apart from "the device isn't responding" (HEALTH `adb=unauthorized`, ERR
  `shared_start: adb_unauthorized`), and a key file the relay cannot read has its own message (`adb=key_error`). Nothing changes for Redroid.
- **Web, typing on a phone**: when an app inside the device opens a text field, the phone's own on-screen keyboard opens
  in the browser and text goes into the field, including Hangul while you compose it. The video moves out of the
  keyboard's way. Browsers that open the keyboard only on a tap (iOS Safari and others) show an "Open keyboard" button.
  It needs the input method in the device (`android/ime`). "Show text while composing" is now also in the phone settings.
- **Web, sharper enlarged video (PC layout)**: when the window is larger than the video, the web client scales it with
  WebGL2 and a sharpening pass, so text and edges stay crisp. On by default (Settings → Layout). It stays off when the
  window is not larger than the video, and turns itself off if the computer cannot keep up or has no WebGL2. The script
  (1.2 KB) loads only when it is first needed. The shader is adapted from AMD FidelityFX Super Resolution 1.0 (NOTICE).

### Fixed

- **Web, password fields**: the browser log no longer records how many characters were typed into a password field.
- **Relay, still screen**: a viewer that had to be resynced while the screen was not changing (for example after its
  media path reattached) could stay on the old picture until something moved, because the relay waited for a key frame
  that never came. It now sends the cached GOP at once (PROTOCOL "Resync"). New values in the relay's `resync` log
  line: `reason=still` and `reason=key_late`.
- **Web, packet loss**: over WebTransport the web client froze until the next key frame after losing a frame. It now
  asks the relay for the GOP right away, as the app already did (`Video resync why=udp_loss`).

### Changed

- Web: "Quality" (60 or 30) is now called "Frame rate", as in the app.
- Relay: it now remembers up to 12 MB of video since the last key frame (was 8 MB), and may resend all of it (was 4 MB), to leave
  room for higher bit rates.
- Web: the audio receiver is now a separate script that loads with low priority after the page, so the first
  screen still needs only 48 KB (gzip) of JS with the new features. Audio that arrives before the script is queued. The 50 KB budget
  covers the first-load scripts only; later scripts have their own budget of 16 KB.

## [0.2.1] - 2026-12-22

**Updating:** install the new input method (`android/ime`) first, then update the relay. The new relay rejects an
input method from 0.2.0 or earlier; until it is updated, text falls back to key injection and the clipboard.

### Security

- **Remote input method check**: any app in the device could open the `rv-ime` socket name first and receive the text
  meant for the input method. The relay now sends a one-time nonce through adb shell, checks that our input method is
  the selected one, and sends text only after the right HMAC answer (PROTOCOL "Nonce handshake"). A new input method
  still works with an old relay. Log `ime_link reject why= hello= reject_n= next_s=`, with a
  `hint=` when the input method is too old (README "Troubleshooting").
- Relay image builds with Go 1.27.5 (`golang:1.27.5-alpine`, digest pinned), and `relay/go.mod` moves to
  golang.org/x/net v0.65.0 and golang.org/x/crypto v0.61.0 (golang.org/x/text v0.45.0 follows through `go mod tidy`).
  - Go 1.27.4 and 1.27.5: net/http server crash (CVE-2026-97054), JSON decoding memory (CVE-2026-97050), media type
    and Content-Disposition parsing (CVE-2026-97048, CVE-2026-97049), IDNA CPU (CVE-2026-97044), ReverseProxy trailers
    (CVE-2026-97047), HTTPS proxy HTTP/2 pooling (CVE-2026-97053). The first two and the trailers fix are on paths
    the relay calls.
  - golang.org/x/net: HTTP/2 (CVE-2026-78659, CVE-2026-78660, CVE-2026-78669, CVE-2026-78663, CVE-2026-97032),
    idna (CVE-2026-39821) and html (CVE-2026-78661, CVE-2026-97045).
  - golang.org/x/crypto: ssh (CVE-2026-56854, CVE-2026-78662, CVE-2026-56855). The relay does not use ssh.
  - govulncheck (`-tags noaudioenc`) now reports no vulnerabilities at any level.

### Fixed

- Joining late no longer looks like fast-forward: the app and the browser draw the first key frame, decode the rest of
  the cached GOP without drawing it, and draw again when they reach live (5 s at most, PROTOCOL "Late-join catch-up").
  If the screen is still and nothing more arrives, they draw the newest frame after 80 ms.
  Shared cases in `protocol/catchup_vectors.json`. The `Decoder catchup` log line gains `skip_n= why=`.
- Three relay tests no longer fail now and then on slow machines.

### Changed

- STATS, the relay's 1-minute `stats` line and HEALTH_OK gain remote input method fields (`ime_link= ime_ver=` and
  counters).

## [0.2.0] - 2026-12-14

### Added

- **Resync**: when one viewer's decoding breaks mid-session, the relay puts its cached GOP into that viewer's queue
  again instead of letting it wait for the next key frame (Redroid's encoder ignores key frame requests and emits one
  only every 150 frames, about 2.5 s). Triggers: the app drops a UDP frame it could not complete, a viewer queue
  overflows, the browser reattaches its media path or falls back from WebTransport to WebSocket, or a decoder is reset.
  The relay sends only when the catch-up can finish before the next key frame (measured drain rate against source
  rate, PROTOCOL "Resync"); viewers decode the catch-up frames without drawing them until they reach live.
  Shared decision and drawing cases in `protocol/resync_vectors.json`.
- Protocol, backward compatible: RESYNC frame (TCP 0x1F, why u8), HELLO attach flags bit6, a features byte at the end
  of attach OK (bit0 = RESYNC accepted), W_HELLO `resync` and W_OK `features` for the web. Old apps and relays keep
  working and simply wait for the next key frame.
- Relay `RESYNC=off` turns resync off. Logs: `resync why= decision= reason= …` lines and `resync_n= resync_wait_n=
  resync_kb=` on the session end and 1-minute lines; app and web `Video resync …`, Stats `resync_n=`, web `Video key_wait …`.
- Development and test variables: `DEV_VIDEO_CODEC_OPTIONS` (e.g. key frame interval on an emulator) and
  `TEST_DROP_MS` (burst UDP loss every `TEST_EVERY_S`).

### Changed

- App: a freeze caused by UDP loss that ends with a key frame is counted as `Stall kind=loss` instead of `src`
  (`stall_loss_n= stall_loss_ms=` on the session end line).
- Web: the JS size budget is 50 KB gzip (was 48 KB).

## [0.1.0] - 2026-12-14

First public release. Reference code, provided as is; no binaries are published — build from source.

### Added

- **Relay** (Go, `relay/`): runs one official scrcpy-server 5.0.1 session on the device (adb over TCP, e.g. Redroid)
  and shares it with up to 3 viewers through per-viewer queues. Audio as raw PCM, FLAC or Opus, encoded only while
  someone uses the format. App media over UDP with Reed-Solomon FEC and NACK (or TCP); browser media over
  WebTransport or WebSocket. Serves the embedded web client. Static `scratch` image with a `healthcheck` subcommand,
  and a minimal Redroid + relay `compose.yaml`.
- **Web client** (TypeScript, no runtime dependencies, `web/`): WebCodecs video, AudioWorklet audio, touch, mouse
  and keyboard input, phone and PC layouts, settings sheet.
- **Android viewer app** (`android/app`): hardware decoding, audio, touch and keyboard input, optional built-in
  WireGuard tunnel, settings for quality, transport and audio, opt-in diagnostic log upload.
- **RemoteIme** (`android/ime`): an input method inside the device, so Korean and English text from the clients
  arrives as composed text instead of key presses.
- **Protocol** documentation (`protocol/PROTOCOL.md`) and shared test vectors read by the Go, TypeScript and Kotlin tests.
- English and Korean user interface and documentation.
- Closed security defaults: `ALLOW_CIDR` and `WEB_ORIGINS` are empty, so every connection and every browser is
  refused until they are set; diagnostic logs are stored only with `LOG_UPLOAD=1`.
- Three-finger menu setting (app and web, default on). When it is off, touches are sent at once and three-finger
  taps reach the device; the menu opens with Back (app) or by swiping in from the right edge (web).
- One version number for the whole repository (`VERSION`): relay start log, `version` and `healthcheck` output,
  web build string (`0.1.0+<commit>.<hash>`), app and IME `versionName`.

### Fixed

- The three-finger menu gesture no longer leaks the first fingers' touches to the device: the first 60 ms of a touch
  are held back and discarded when a third finger arrives (a later CANCEL is not enough for some UI toolkits).
- App audio: the audio buffer is locked so that the decoder thread (push) and the playback thread (pull) no longer race.
- App video decoder: a decoder whose configure or start throws is released; a failed start is retried within the
  same connection after 0.2, 0.5 and 1 s, then falls back to a software decoder.
- App reconnects back off (2, 4, 8 s) when they keep failing for the same reason.

[Unreleased]: https://github.com/tunameatball/scrcpy-relay/compare/v0.3.2...HEAD
[0.3.2]: https://github.com/tunameatball/scrcpy-relay/compare/v0.3.1...v0.3.2
[0.3.1]: https://github.com/tunameatball/scrcpy-relay/compare/v0.3.0...v0.3.1
[0.3.0]: https://github.com/tunameatball/scrcpy-relay/compare/v0.2.1...v0.3.0
[0.2.1]: https://github.com/tunameatball/scrcpy-relay/compare/v0.2.0...v0.2.1
[0.2.0]: https://github.com/tunameatball/scrcpy-relay/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/tunameatball/scrcpy-relay/releases/tag/v0.1.0
