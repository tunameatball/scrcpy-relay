English | [한국어](CHANGELOG.ko.md)

# Changelog

Notable changes to scrcpy-relay. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and the whole repository shares one version number ([Semantic Versioning](https://semver.org/), file `VERSION`).

## [Unreleased]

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

[Unreleased]: https://github.com/tunameatball/scrcpy-relay/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/tunameatball/scrcpy-relay/releases/tag/v0.1.0
