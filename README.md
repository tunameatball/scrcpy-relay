English | [한국어](README.ko.md)

# scrcpy-relay

Self-hosted remote access to an Android system (typically [Redroid](https://github.com/remote-android/redroid-doc)
running on a home server) from a phone app and from a browser, built on top of the official **scrcpy server**.

A small Go relay starts one scrcpy session on the device and fans it out to several viewers (up to 3 at once):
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
 │ (WebCodecs)  │                        │   │ queues, audio │◄─────►│ android/ime      │   │
 │              │  direct UDP, no proxy  │   │ encoders      │       └──────────────────┘   │
 │              │── /wt (WebTransport, ──┤   └───────────────┘                              │
 └──────────────┘   UDP 27201 datagrams) │                                                  │
                                         └──────────────────────────────────────────────────┘
```

| Directory | What |
|---|---|
| `relay/` | Go relay. Talks adb to the device, pushes and starts scrcpy-server, shares the stream, serves the web client (embedded). |
| `web/` | Browser client (TypeScript, no runtime dependencies): WebCodecs video, AudioWorklet audio, keyboard/touch input. Built into `relay/webui/dist`. |
| `android/app` | Android viewer app (Kotlin, Android 11+, arm64). Optional built-in WireGuard tunnel. |
| `android/ime` | Input method installed inside the device. Receives committed/composing text from the clients so Korean (Hangul) composition works in apps. |
| `protocol/` | Wire protocol ([`PROTOCOL.md`](protocol/PROTOCOL.md); Korean: [`PROTOCOL.ko.md`](protocol/PROTOCOL.ko.md)) and shared test vectors used by the Go, Kotlin and TypeScript tests. |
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
4. **Resync instead of waiting for the next key frame.** Redroid's encoder ignores key frame requests and emits one
   only every 150 frames (about 2.5 s). When one viewer's decoding breaks mid-session (a UDP frame lost beyond
   recovery, a queue overflow, a browser media path reconnect or fallback, a decoder reset), the relay puts its
   cached GOP into that viewer's queue again, and the viewer decodes the catch-up frames without drawing them until
   it reaches live. The relay sends it only when the catch-up can finish before the next key frame would arrive:
   with `remain` = key interval − GOP age and `catchup` = GOP size ÷ (that viewer's measured drain rate − source
   rate), it sends when `catchup` + 150 ms < `remain` (unmeasured, it assumes twice the source rate, i.e. only in
   the first half of the GOP), and otherwise waits as before. In tests against a fake device server and an emulator,
   the average wait after a browser media reconnect fell from about 1.7 s to 0.6 s and after a decoder reset from
   about 1.0 s to 0.25 s. Details: PROTOCOL "Resync"; `RESYNC=off` turns it off.

## Quick start (Docker Compose)

Requirements: a Linux host that can run Redroid (binder support, see the Redroid docs), Docker with Compose.

```bash
git clone https://github.com/tunameatball/scrcpy-relay.git
cd scrcpy-relay
```

`compose.yaml` leaves `ALLOW_CIDR` and `WEB_ORIGINS` empty (with commented examples), and
**without `ALLOW_CIDR` nothing can connect**. Set both first, for example in an `.env` file next to `compose.yaml`
(use your own LAN or VPN range; see "Security"):

```dotenv
ALLOW_CIDR=10.0.0.0/24
WEB_ORIGINS=https://relay.example.com
# optional: publish the ports on one interface only (e.g. your VPN address)
# BIND_ADDR=10.0.0.1
```

Then start it:

```bash
docker compose up -d --build
```

[`compose.yaml`](compose.yaml) starts the official `redroid/redroid` image and the relay. The relay image build
downloads `scrcpy-server-v5.0.1` from the scrcpy GitHub release and checks its SHA-256 before embedding it.
The ports are published on all interfaces (`BIND_ADDR` in `compose.yaml`, default `0.0.0.0`); who may connect is
decided only by `ALLOW_CIDR`. After changing `.env`, run `docker compose up -d` again.

- **Browser:** inside your LAN or VPN, open the web client through an HTTPS reverse proxy that forwards to
  `HTTP_LISTEN` (port 27280), including WebSocket upgrades, and keeps the relay's COOP/COEP headers (audio needs them).
  WebCodecs needs a secure context, so plain `http://` only works on `localhost`. WebTransport does not go through
  the proxy: the browser connects directly to UDP 27201 on the host named in the page's origin, and falls back to
  `/ws/media` when it cannot. Read "Security" before making anything reachable from outside.
- **Android app:** build it (below), install it, and enter `<host>:27200` in its settings (IPv4 address or host name).
- **Korean input:** build `android/ime` and install it into the Redroid container with adb
  (for example `adb connect <redroid-container-ip>:5555 && adb install android/ime/build/outputs/apk/debug/ime-debug.apk`).
  The debug build also adds a test screen to the launcher; for daily use build `:ime:assembleRelease` signed with your
  own key (see "Signing"). The relay enables and selects it (and turns off AOSP LatinIME) whenever the shared scrcpy
  server starts, as long as the "On-screen keyboard" setting is off (the default). If you install it while a viewer
  is connected, it is picked up at the next server start or when you toggle that setting.
  In a phone browser this input method is what makes typing possible at all: the phone keyboard opens when it reports an
  open text field. Browsers that allow this only on a tap (iOS Safari and others) show an "Open keyboard" button instead.
  **When updating to 0.2.1 or later, install the new input method first, then update the relay:** the relay now checks
  that it is talking to the real input method and rejects one from 0.2.0 or earlier (relay log
  `ime_link reject why=no_mac`). Until it is updated, text falls back to key injection and the clipboard.

### Configuration (relay environment variables)

| Variable | Default | Meaning |
|---|---|---|
| `ADB_ADDR` | `127.0.0.1:5555` | adbd of the device (Redroid). |
| `LISTEN` | `0.0.0.0:27200` | App control (TCP) and media (UDP), same port. |
| `HTTP_LISTEN` | `0.0.0.0:27280` | Web client and `/ws`, `/ws/media`. `off` disables the web entry (and WebTransport). |
| `WT_LISTEN` | `0.0.0.0:27201` | WebTransport (UDP). `off` disables it; browsers then use `/ws/media`. |
| `WEB_ORIGINS` | *(empty)* | Comma-separated `Origin`s accepted on `/ws`, `/ws/media` and `/wt`. Empty means every browser is refused (the relay logs a warning at start). |
| `ALLOW_CIDR` | *(empty — everything refused)* | Comma-separated source networks allowed on every listener. Empty means every connection is refused (only a HEALTH request from loopback is answered, for the container healthcheck), and the relay logs a warning at start. |
| `STATE_DIR` | *(empty)* | Where the on-screen-keyboard setting is remembered (`compose.yaml` sets `/state`, a volume). Empty: not remembered. |
| `LOG_UPLOAD` | *(off)* | `1` stores client diagnostic logs inside the device under `/data/local/tmp/viewer-logs`. The Android app uploads only when its own switch is also on; the browser client always sends its log batches, so with `1` every browser's log is stored. While it is off, the relay keeps only the browsers' `Session`/`Stats` lines in its own log. |
| `PACE_MBPS` | `40` | Per-viewer UDP pacing rate. |
| `IDLE_S` | `15` | Close a session when its control path is silent this long (seconds). |
| `SHARED_IDLE_S` | `60` | Stop the shared scrcpy server this long after the last viewer leaves (seconds). |
| `RESYNC` | *(on)* | `off` turns resync off (viewers wait for the next key frame after a break, as before). |
| `TZ` | | Time zone for log timestamps (`compose.yaml` default `UTC`). |

`BIND_ADDR` is not a relay variable: `compose.yaml` uses it to choose the interface the ports are published on.

Development and test variables (read in `relay/main.go`; its comments are in Korean):

| Variable | Default | Meaning |
|---|---|---|
| `DEV_VIDEO_ENCODER` | *(empty)* | Video encoder name for devices other than Redroid (e.g. `c2.android.avc.encoder` on the emulator). |
| `DEV_VIDEO_CODEC_OPTIONS` | *(empty)* | scrcpy `video_codec_options`, e.g. `i-frame-interval:float=2.5` so an emulator's encoder spaces key frames like Redroid's. |
| `DEV_NO_SWEEP` | *(off)* | `1` skips the startup sweep that kills leftover shared scrcpy servers on the device. |
| `DEV_SHARED_PREFIX` | *(empty: `7fff`)* | Another 4-hex-digit prefix for the shared server (not `0` or `7fff`), so a development relay does not mix with the main one. |
| `WEB_DEV_ORIGINS` | *(empty)* | Extra `Origin`s for development (e.g. `http://localhost:27280`), added to `WEB_ORIGINS`. |
| `TEST_LOSS_PCT` | `0` | Simulated packet loss in percent (UDP and WebTransport sends). |
| `TEST_SPIKE_MS` / `TEST_EVERY_S` | `0` | Simulated delay spike of this many milliseconds every N seconds. |
| `TEST_DROP_MS` | `0` | With `TEST_EVERY_S`: drop every UDP send for the first this many milliseconds of each period (a burst loss, like a Wi-Fi dropout). |

### Troubleshooting

- **After an update, Korean text no longer shows while you compose it (it goes in through key injection or the
  clipboard), and the relay logs `ime_link reject why=no_mac … hint="old input method…"`:** the input method in the
  device is older than 0.2.1. Update the input method first (build and install `android/ime`), then the relay; the
  relay reconnects by itself within 10 seconds and logs `ime_link up`.
- **`ime_link reject why=not_default`:** another input method is selected. Turn the "On-screen keyboard" setting off,
  or run `ime set io.github.tunameatball.scrcpyrelay.ime/.RemoteIme` in an adb shell.
- **`ime_link reject why=mac_bad`:** another app answers on the `rv-ime` socket. The relay sends it no text; find and
  remove that app. The other reasons are listed in [PROTOCOL.md](protocol/PROTOCOL.md) ("Nonce handshake").

## Building from source

```bash
# relay: Go 1.27+, Node (the image uses node 26), and libFLAC + libopus via pkg-config for the audio encoders
relay/scripts/fetch-scrcpy-server.sh          # downloads and verifies scrcpy-server v5.0.1
(cd web && npm ci && npm run build)            # builds the web client into relay/webui/dist
(cd relay && go test -tags nolibopusfile ./... && go build -tags nolibopusfile -ldflags "-X main.version=$(cat ../VERSION)" -o scrcpy-relay .)
#   without libFLAC/libopus: use -tags noaudioenc instead (raw audio only), for go vet/test/build alike

# Android app and IME (needs JDK 17 and the Android SDK)
(cd android && ./gradlew assembleDebug)
```

`docker build -f relay/Dockerfile .` builds the web client (running its type check and tests), fetches and verifies
scrcpy-server and produces a static binary on a `scratch` image. `docker build -f relay/Dockerfile --target test .`
is the only build that also runs `go vet` and `go test -race` (`docker compose up --build` does not run them).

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

### Versioning

The whole repository has one version number ([SemVer](https://semver.org/)), kept in the top-level `VERSION` file;
changes are listed in [CHANGELOG.md](CHANGELOG.md). Releases are tagged `vX.Y.Z`. No binaries, images or APKs are
published: build them yourself as above. The relay takes the number at build time (`-X main.version`, the Dockerfile
does this) and logs it at start (`start version=`); the web build string is `<version>+<commit>.<hash>`; the app and
the IME read it in Gradle, with `versionCode = major*10000 + minor*100 + patch` (0.1.0 → 100). Version codes start
over at 0.1.0, so an app installed from an older build of this code with a higher code must be uninstalled first.

## Customizing

To adapt it to your setup (names and icons, default relay address, quality, audio formats, VPN, scrcpy version,
protocol fields, non-Redroid devices), see [docs/CUSTOMIZING.md](docs/CUSTOMIZING.md). [AGENTS.md](AGENTS.md) is a
short orientation for contributors and coding assistants.

## Security

**The relay has no user accounts, passwords or access tokens.** Whoever can reach its ports can watch the screen
and control the device: neither the app port (27200 TCP/UDP) nor the web entry (27280) has any authentication,
and the `Origin` check only stops browsers, not other clients. It was designed to sit behind a VPN on a home network.

- **Recommended:** use it only inside your LAN or VPN, and set `ALLOW_CIDR` to that range. To use it from outside,
  use a VPN such as WireGuard (the app has an optional built-in tunnel). Do not expose the ports to the internet.
- `ALLOW_CIDR` filters source addresses on all listeners (including UDP before the QUIC handshake). It has no
  default: when it is empty, every connection is refused. For example:
  - LAN only: `ALLOW_CIDR=192.168.0.0/16` (your LAN range)
  - VPN only: `ALLOW_CIDR=10.0.0.0/24` (your VPN range) — the setup it was built for
- Do not open it to everyone (`ALLOW_CIDR=0.0.0.0/0,::/0`), not even behind a reverse proxy that authenticates
  users: the proxy covers only the web entry, and anyone who reaches 27200 or 27280 directly gets in.
- If you nevertheless put only the web client behind a reverse proxy:
  - Firewall 27200 (TCP/UDP), 27280 and 27201 so that only the proxy can reach 27280 and only your LAN or VPN
    can reach 27200 and 27201. The app then still connects only through your LAN or VPN.
  - `ALLOW_CIDR` sees the proxy's address for the web entry (it does not trust `X-Forwarded-For`), so include the
    proxy's address (for a proxy container on the same host, its Docker network, e.g. `172.16.0.0/12`).
  - WebTransport does not go through the proxy: the browser connects directly to UDP 27201 on the host named in
    the page's origin. It is used only when that port is reachable and the browser's address is in `ALLOW_CIDR`;
    otherwise the browser falls back to `/ws/media` through the proxy.
  - Keep the relay's response headers (COOP/COEP) in the proxy; without them there is no audio.
- `WEB_ORIGINS` is checked on every WebSocket/WebTransport connection to block cross-site requests;
  set it to exactly the origin of your reverse proxy.
- UDP media sessions and WebTransport sessions require a per-session random token handed out over the
  control channel; it binds media streams to a control session and is not a login. The WebTransport certificate
  is a short-lived in-memory self-signed one whose hash is pinned through the HTTPS control channel.
- The relay checks the input method inside the device before it sends it any text (a one-time nonce that only adb shell
  can deliver, then an HMAC answer), so another app that takes the `rv-ime` socket name first receives nothing.
- The adb port of the device should never be published.

## Limitations

- Only scrcpy-server **5.0.1** is supported: the relay embeds exactly that jar (pinned by SHA-256 and checked again
  at runtime). Newer releases (5.1 and later) are untested; see [docs/CUSTOMIZING.md](docs/CUSTOMIZING.md) "Upgrade scrcpy-server".
- Only devices whose adbd does not require adb authentication (`ro.adb.secure=0`, e.g. Redroid or a userdebug/eng
  build). The relay does not implement adb authentication, so regular phones do not connect as is.
  The video encoder name defaults to Redroid's (`OMX.redroid.h264.encoder`); other devices need `DEV_VIDEO_ENCODER`.
- One device per relay. H.264 video only. Never run two relays against one device: at startup a relay kills
  leftover shared scrcpy servers on the device, including the other relay's.
- At most 3 viewers at once. When a viewer changes fps or size, the shared server restarts and every other viewer
  briefly reconnects.
- Fixed video settings: 8 Mbps, fps 30 or 60, size 0 (original), 1280 or 960. No clipboard sync.
- The UDP ports must be published with the same host and container numbers (`27200/udp`, `27201/udp`): the relay
  tells the clients its own port numbers.
- The app takes the relay address as an IPv4 address or a host name (no IPv6 addresses).
- Browser: needs WebCodecs (`VideoDecoder`) and `OffscreenCanvas`; audio needs `AudioWorklet` and cross-origin
  isolation (`crossOriginIsolated`), so a reverse proxy must keep the relay's COOP/COEP headers. Developed with
  Chromium-based browsers; Safari falls back to WebSocket; Safari on iOS and Firefox are untested.
- Typing with a phone's keyboard in the browser: "delete word" deletes only one character.
- The app and web UI are in English and Korean (English by default, Korean when the device or browser language
  is Korean). Code comments and log messages are mostly Korean (identifiers and log keys are English).
- The Android app is built for arm64 only and requires Android 11 (API 30) or newer.
- Diagnostic logs are stored only with `LOG_UPLOAD=1`. The browser client always sends its log batches (there is
  no switch in the web client). The app uploads only when its own switch is also on; while that switch is off, it
  also does not run its network path probe (pings to the gateway and 1.1.1.1). The app always keeps its own local
  log files on the phone.

## License

[Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for scrcpy and other third-party components.
