English | [한국어](CHANGELOG.ko.md)

# Changelog

Notable changes to scrcpy-relay. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and the whole repository shares one version number ([Semantic Versioning](https://semver.org/), file `VERSION`).

## [Unreleased]

### Security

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

[Unreleased]: https://github.com/tunameatball/scrcpy-relay/compare/v0.2.0...HEAD
[0.2.0]: https://github.com/tunameatball/scrcpy-relay/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/tunameatball/scrcpy-relay/releases/tag/v0.1.0
