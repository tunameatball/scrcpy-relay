English | [한국어](README.ko.md)

# scrcpy-relay

Self-hosted remote access to an Android system (typically [Redroid](https://github.com/remote-android/redroid-doc)
running on a home server) from a phone app and from a browser, built on top of the official **scrcpy server**.

A small Go relay starts one scrcpy session on the device and fans it out to any number of viewers:
an Android viewer app, a browser client, and a Korean-capable input method that runs inside the device.

> **Reference code, provided as is.** This is a personal project published as "here is how I built it,
> take what is useful". There is no support, no roadmap and no guarantee that it works for your setup.
> Issues and pull requests may not be answered. Use it at your own risk.
>
> **Unofficial.** This project is not affiliated with or endorsed by scrcpy or Genymobile.
> It uses the unmodified scrcpy server (Apache-2.0), which is downloaded from the official release at build time.

## What it is

```
                    VPN (WireGuard etc.)                         Docker host
 ┌──────────────┐                        ┌──────────────────────────────────────────────────┐
 │ Android app  │── TCP 27200 (control) ─┤                                                  │
 │ android/app  │── UDP 27200 (media,  ──┤   relay (Go, relay/)          Redroid             │
 │              │   FEC + NACK)          │   ┌───────────────┐  adb  ┌──────────────────┐   │
 └──────────────┘                        │   │ hub: one      │◄─────►│ scrcpy-server    │   │
 ┌──────────────┐  HTTPS (reverse proxy) │   │ shared scrcpy │       │ (official 5.0.1) │   │
 │ Browser      │── /ws  (control)  ─────┤   │ session       │       │                  │   │
 │ web/         │── /ws/media (WebSocket)┤   │ per-viewer    │  adb  │ RemoteIme        │   │
 │ (WebCodecs)  │── /wt (WebTransport, ──┤   │ queues, audio │◄─────►│ android/ime      │   │
 └──────────────┘   UDP 27201 datagrams) │   │ encoders      │       └──────────────────┘   │
                                         │   └───────────────┘                              │
                                         └──────────────────────────────────────────────────┘
```

| Directory | What |
|---|---|
| `relay/` | Go relay. Talks adb to the device, pushes and starts scrcpy-server, shares the stream, serves the web client (embedded). |
| `web/` | Browser client (TypeScript, no runtime dependencies): WebCodecs video, AudioWorklet audio, keyboard/touch input. Built into `relay/webui/dist`. |
| `android/app` | Android viewer app (Kotlin, Android 11+, arm64). Optional built-in WireGuard tunnel. |
| `android/ime` | Input method installed inside the device. Receives committed/composing text from the clients so Korean (Hangul) composition works in apps. |
| `protocol/` | Wire protocol (`PROTOCOL.md`, in English and Korean) and shared test vectors used by the Go, Kotlin and TypeScript tests. |
| `tools/test/` | Small probes for testing against a live relay. |

## What is different from other scrcpy front-ends

1. **One device session, many viewers, per-viewer audio format.** The relay runs a single scrcpy server
   (video + raw audio) and fans it out. Each viewer gets its own queue (a slow viewer skips to the next key frame
   without blocking the others), late joiners get the current GOP first, and each viewer chooses raw PCM,
   FLAC or Opus — the relay encodes per format only when someone asks for it.
2. **Unreliable transports with loss recovery.** The Android app receives media over UDP with Reed-Solomon FEC
   and NACK-based retransmission; the browser uses WebTransport datagrams with the same packet format,
   and falls back to a WebSocket automatically when UDP is blocked.
3. **An input method inside the device.** `android/ime` (RemoteIme) is installed in Redroid. Text typed on the
   phone or PC keyboard — including in-progress Hangul composition — is committed through `InputConnection`
   instead of injected key events, so text fields (including Unity text inputs that close without an active IME)
   behave like on a real phone.

## Quick start (Docker Compose)

Requirements: a Linux host that can run Redroid (binder support, see the Redroid docs), Docker with Compose.

```bash
git clone https://github.com/tunameatball/scrcpy-relay.git
cd scrcpy-relay
docker compose up -d --build
```

[`compose.yaml`](compose.yaml) starts the official `redroid/redroid` image and the relay. The relay image build
downloads `scrcpy-server-v5.0.1` from the scrcpy GitHub release and checks its SHA-256 before embedding it.

By default the ports are published on all interfaces (`BIND_ADDR`, default `0.0.0.0`), and who may connect is
decided only by `ALLOW_CIDR`. `compose.yaml` leaves `ALLOW_CIDR` and `WEB_ORIGINS` empty (with commented examples).
**Without `ALLOW_CIDR` nothing can connect**, so set both, for example in an `.env` file next to `compose.yaml`:

```dotenv
ALLOW_CIDR=10.0.0.0/24
WEB_ORIGINS=https://relay.example.com
# optional: publish the ports on one interface only (e.g. your VPN address)
# BIND_ADDR=10.0.0.1
```

- **Browser:** open the web client through an HTTPS reverse proxy that forwards to `HTTP_LISTEN` (port 27280),
  including WebSocket upgrades. WebCodecs needs a secure context, so plain `http://` only works on `localhost`.
  Chromium-based browsers are what it was developed with.
- **Android app:** build it (below), install it, and enter `<host>:27200` in its settings.
- **Korean input:** build `android/ime` and install it into the Redroid container with adb
  (for example `adb connect <redroid-container-ip>:5555 && adb install android/ime/build/outputs/apk/debug/ime-debug.apk`). The relay enables it
  when a client opens the keyboard.

### Configuration (relay environment variables)

| Variable | Default | Meaning |
|---|---|---|
| `ADB_ADDR` | `127.0.0.1:5555` | adbd of the device (Redroid). |
| `LISTEN` | `0.0.0.0:27200` | App control (TCP) and media (UDP), same port. |
| `HTTP_LISTEN` | `0.0.0.0:27280` | Web client and `/ws`, `/ws/media`. `off` disables the web entry. |
| `WT_LISTEN` | `0.0.0.0:27201` | WebTransport (UDP). `off` disables it; browsers then use `/ws/media`. |
| `WEB_ORIGINS` | *(empty)* | Comma-separated `Origin`s accepted on `/ws`, `/ws/media` and `/wt`. Empty means every browser is refused. |
| `ALLOW_CIDR` | *(empty — everything refused)* | Comma-separated source networks allowed on every listener. Empty means every connection is refused (only a HEALTH request from loopback is answered, for the container healthcheck), and the relay logs a warning at start. |
| `STATE_DIR` | *(empty)* | Where small state is remembered (the image uses `/state`). |
| `LOG_UPLOAD` | *(off)* | `1` lets clients upload diagnostic logs, stored inside the device under `/data/local/tmp/viewer-logs`. The app also has to opt in (Settings). |
| `PACE_MBPS` | `40` | Per-viewer UDP pacing rate. |
| `TZ` | | Time zone for log timestamps. |

Development-only variables (`DEV_*`, `TEST_*`, `WEB_DEV_ORIGINS`) are described in `relay/main.go`.

## Building from source

```bash
# relay (needs Go, and libFLAC/libopus via pkg-config for the audio encoders)
relay/scripts/fetch-scrcpy-server.sh          # downloads and verifies scrcpy-server v5.0.1
(cd web && npm ci && npm run build)            # builds the web client into relay/webui/dist
(cd relay && go test ./... && go build -o scrcpy-relay .)
#   without libFLAC/libopus: go test -tags noaudioenc ./...  (raw audio only)

# Android app and IME (needs JDK 17 and the Android SDK)
cd android && ./gradlew assembleDebug
```

The container build (`docker build -f relay/Dockerfile .`) does all of the relay steps, runs the tests
(`--target test`) and produces a static binary on a `scratch` image.

### Signing

No signing key is included. Debug builds use the standard Android debug key. For release builds (or a stable
key across machines, so you can update the installed app), create your own key:

```bash
mkdir -p android/signing
keytool -genkeypair -keystore android/signing/release.jks -storetype PKCS12 \
  -alias scrcpy-relay -keyalg RSA -keysize 4096 -validity 10000
cat > android/signing/keystore.properties <<'EOF'
storeFile=signing/release.jks
storePassword=<your password>
keyAlias=scrcpy-relay
keyPassword=<your password>
EOF
```

`android/signing/` is ignored by git. Alternatively set `SCRCPY_RELAY_KEYSTORE`, `SCRCPY_RELAY_KEYSTORE_PASSWORD`,
`SCRCPY_RELAY_KEY_ALIAS` and `SCRCPY_RELAY_KEY_PASSWORD` (see `android/signing.gradle.kts`).
The app's default server address can be baked in with `./gradlew assembleRelease -PdefaultRelayHost=relay.example.org`.

## Customizing

To adapt it to your setup (names and icons, default relay address, quality, audio formats, VPN, scrcpy version,
protocol fields, non-Redroid devices), see [docs/CUSTOMIZING.md](docs/CUSTOMIZING.md). [AGENTS.md](AGENTS.md) is a
short orientation for contributors and coding assistants.

## Security

**The relay has no user accounts or passwords.** Whoever can reach its ports can watch the screen and control
the device. It was designed to sit behind a VPN on a home network.

- Keep every port (27200 TCP/UDP, 27280 TCP, 27201 UDP) reachable only through a VPN such as WireGuard
  or on your LAN. Do not expose them directly to the internet.
- `ALLOW_CIDR` filters source addresses on all listeners (including UDP before the QUIC handshake). It has no
  default: when it is empty, every connection is refused. Choose what fits your setup, for example:
  - LAN only: `ALLOW_CIDR=192.168.0.0/16` (your LAN range)
  - VPN only: `ALLOW_CIDR=10.0.0.0/24` (your VPN range) — the setup it was built for
  - Open to anyone: `ALLOW_CIDR=0.0.0.0/0,::/0` — only behind a TLS reverse proxy that authenticates users. The
    relay itself has no user accounts or access token; the per-session tokens below only bind media streams to a
    control session, they are not a login.
- `WEB_ORIGINS` is checked on every WebSocket/WebTransport connection to block cross-site requests;
  set it to exactly the origin of your reverse proxy.
- UDP media sessions and WebTransport sessions require a per-session random token handed out over the
  control channel; the WebTransport certificate is a short-lived in-memory self-signed one whose
  hash is pinned through the HTTPS control channel.
- The adb port of the device should never be published.

## Limitations

- Developed and tested only against Redroid with scrcpy-server **5.0.1**. The video encoder name defaults to
  Redroid's (`OMX.redroid.h264.encoder`); other devices need `DEV_VIDEO_ENCODER`.
- One device per relay. H.264 video only.
- The app and web UI are in English and Korean (English by default, Korean when the device or browser language
  is Korean). Code comments and log messages are mostly Korean (identifiers and log keys are English).
- The Android app is built for arm64 only and requires Android 11 (API 30) or newer.
- Diagnostic log upload is off by default (`LOG_UPLOAD`, plus a switch in the app). While it is off, the app also
  does not run its network path probe (pings to the gateway and 1.1.1.1). The app always keeps its own local log
  files on the phone.

## License

[Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for scrcpy and other third-party components.
