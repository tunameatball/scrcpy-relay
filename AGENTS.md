English | [한국어](AGENTS.ko.md)

# Notes for contributors and coding assistants

scrcpy-relay is a self-hosted remote-access stack for an Android system (usually Redroid). A Go relay runs one
official scrcpy-server session on the device and shares it with many viewers: a browser client, an Android viewer
app, and an input method inside the device for Korean text. It is published as reference code, as is.

## Layout

- `relay/` — Go relay (`main.go` lists every environment variable). The web client is embedded from `relay/webui/dist`.
- `web/` — TypeScript browser client, no runtime dependencies. Builds into `relay/webui/dist`.
- `android/app` — Kotlin viewer app. `android/ime` — the in-device input method (RemoteIme).
- `protocol/` — wire protocol ([`PROTOCOL.md`](protocol/PROTOCOL.md) in English, [`PROTOCOL.ko.md`](protocol/PROTOCOL.ko.md) in Korean) and test vectors shared by all three languages.
- `tools/test/` — probes for a live relay. `compose.yaml` — minimal Redroid + relay example.

To adapt the project (names, default address, quality, audio, VPN, scrcpy version, protocol fields),
see [docs/CUSTOMIZING.md](docs/CUSTOMIZING.md).

## Build and test

Requirements: Go 1.27+ with libFLAC + libopus via pkg-config, Node (the image uses node 26), JDK 17 and the Android SDK.

```bash
relay/scripts/fetch-scrcpy-server.sh        # downloads scrcpy-server and checks its SHA-256
(cd web && npm ci && npm run typecheck && npm test && npm run build)
(cd relay && go vet -tags nolibopusfile ./... && go test -tags nolibopusfile ./...)
#   without libFLAC/libopus: use -tags noaudioenc instead (raw audio only), for go vet/test/build alike
(cd android && ./gradlew testDebugUnitTest assembleDebug)
docker build -f relay/Dockerfile --target test .   # the only build that runs go vet and go test -race
```

## Good to know

- The protocol is implemented three times (Go `relay/internal/proto`, TypeScript `web/src/proto.ts`,
  Kotlin `android/app/.../relay/RelayProtocol.kt`). The shared vectors in `protocol/` make the tests of the
  other languages fail when only one side changes, so it helps to change them together.
- scrcpy-server is pinned to one version (5.0.1) and SHA-256 in `relay/scripts/fetch-scrcpy-server.sh` and
  `relay/internal/scrcpy/scrcpy.go` (the app's `ScrcpyServer.kt` repeats the version). The jar is downloaded, never committed.
- Security defaults are closed on purpose: the relay has no authentication on the app port or the web entry, so `ALLOW_CIDR` and `WEB_ORIGINS`
  are empty by default (every connection and every browser refused until they are set). The compose example
  publishes ports on all interfaces; `ALLOW_CIDR` (empty by default) decides who may connect. The intended use is inside a LAN or VPN (README "Security").
  Diagnostic logs are stored only with `LOG_UPLOAD=1`; the browser always sends its batches, the app only when its switch is on.
- One version number for the whole repository, in `VERSION` (app, IME, relay and web read it). To release: change
  `VERSION`, move the `[Unreleased]` notes in `CHANGELOG.md` and `CHANGELOG.ko.md` under the new version, then tag `vX.Y.Z`.
- Code comments and log messages are mostly Korean; the UI is English and Korean. English identifiers and log keys
  are stable and grep-friendly.
- Signing keys are not in the repository; see "Signing" in `README.md`.
- Documents come in pairs (`*.md` in English, `*.ko.md` in Korean) with the same content; it helps to update both.
