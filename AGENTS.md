English | [한국어](AGENTS.ko.md)

# Notes for contributors and coding assistants

scrcpy-relay is a self-hosted remote-access stack for an Android system (usually Redroid). A Go relay runs one
official scrcpy-server session on the device and shares it with many viewers: a browser client, an Android viewer
app, and an input method inside the device for Korean text. It is published as reference code, as is.

## Layout

- `relay/` — Go relay (`main.go` lists every environment variable). The web client is embedded from `relay/webui/dist`.
- `web/` — TypeScript browser client, no runtime dependencies. Builds into `relay/webui/dist`.
- `android/app` — Kotlin viewer app. `android/ime` — the in-device input method (RemoteIme).
- `protocol/` — wire protocol (`PROTOCOL.md` in English, `PROTOCOL.ko.md` in Korean) and test vectors shared by all three languages.
- `tools/test/` — probes for a live relay. `compose.yaml` — minimal Redroid + relay example.

To adapt the project (names, default address, quality, audio, VPN, scrcpy version, protocol fields),
see [docs/CUSTOMIZING.md](docs/CUSTOMIZING.md).

## Build and test

```bash
relay/scripts/fetch-scrcpy-server.sh        # downloads scrcpy-server and checks its SHA-256
cd web && npm ci && npm run typecheck && npm test && npm run build
cd relay && go vet ./... && go test ./...  # without libFLAC/libopus: add -tags noaudioenc
cd android && ./gradlew testDebugUnitTest assembleDebug
docker build -f relay/Dockerfile --target test .
```

## Good to know

- The protocol is implemented three times (Go `relay/internal/proto`, TypeScript `web/src/proto.ts`,
  Kotlin `android/app/.../relay/RelayProtocol.kt`). The shared vectors in `protocol/` make the tests of the
  other languages fail when only one side changes, so it helps to change them together.
- scrcpy-server is pinned to one version and SHA-256 in two places (`relay/scripts/fetch-scrcpy-server.sh`,
  `relay/internal/scrcpy/scrcpy.go`). The jar is downloaded, never committed.
- Security defaults are closed on purpose: the relay has no user authentication, so `ALLOW_CIDR` and `WEB_ORIGINS`
  are empty by default (every connection and every browser refused until they are set). The compose example
  publishes ports on all interfaces; `ALLOW_CIDR` (empty by default) decides who may connect. Diagnostic log upload is off unless `LOG_UPLOAD=1` and the app's switch is on.
- Code comments and log messages are mostly Korean; the UI is English and Korean. English identifiers and log keys
  are stable and grep-friendly.
- Signing keys are not in the repository; see "Signing" in `README.md`.
- Documents come in pairs (`*.md` in English, `*.ko.md` in Korean) with the same content; it helps to update both.
