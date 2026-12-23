English | [한국어](CUSTOMIZING.ko.md)

# Customizing scrcpy-relay

A map for adapting this code to your own setup — for people and for coding assistants alike.
It describes where things live and what to keep in sync; it is not a set of rules.
Paths are relative to the repository root. `APP` below means
`android/app/src/main/java/io/github/tunameatball/scrcpyrelay`.

## How the pieces connect

```
 android/app (viewer)  ──TCP 27200 control / UDP 27200 media───────┐
 web/ (browser)  ──HTTPS proxy → 27280 /ws, /ws/media──────────────┼─► relay/ (Go) ──adb──► device: scrcpy-server + android/ime
 web/ (browser)  ──UDP 27201 /wt (direct, not through the proxy)───┘
```

- **relay/** owns the device: it connects to adbd (`ADB_ADDR`), pushes the embedded scrcpy-server, starts one
  shared session (`internal/hub`) and fans video/audio out to every viewer. Entry point and all environment
  variables: `relay/main.go`. Listeners and per-viewer transports: `relay/internal/relay/`.
- **web/** is a static TypeScript client. `npm run build` writes it into `relay/webui/dist`, which the relay
  embeds (`relay/webui/embed.go`) and serves on `HTTP_LISTEN`.
- **android/app** is the phone viewer. Protocol code: `APP/relay/`; scrcpy control messages: `APP/scrcpy/`;
  decoding/rendering: `APP/VideoDecoder.kt`, `APP/audio/`; optional WireGuard tunnel: `APP/vpn/`.
- **android/ime** (RemoteIme) runs inside the device. The relay talks to it over adb
  (`relay/internal/relay/imelink.go`, `ime.go`) and forwards text from the clients.
- **protocol/** documents the wire format ([`PROTOCOL.md`](../protocol/PROTOCOL.md) in English, [`PROTOCOL.ko.md`](../protocol/PROTOCOL.ko.md) in Korean) and holds test vectors
  (`constants.json`, `vectors.json`, `web_vectors.json`, `ime_vectors.json`, `touch_hold_vectors.json`, `resync_vectors.json`, `phone_kbd_vectors.json`, `own_vectors.json`, `audio_pieces.bin`) that the Go,
  TypeScript and Kotlin tests all read. If one side changes a constant, the other sides' tests fail.

## I want to … → where to look

| Goal | Where | Notes |
|---|---|---|
| Rename the app / change the launcher name | `android/app/src/main/res/values/strings.xml` (`app_name`), `android/ime/src/main/res/values/strings.xml` (`ime_name`), and the Korean names in `values-ko/strings.xml`. Web: `<title>` in `web/src/index.html` and the key `title` in `web/src/i18n.ts` (both languages) | The UI is English and Korean; other languages can go in `values-<lang>/`. |
| Rename the internal `rv.` / `rv-ime` names | Web: the `rv.` localStorage key prefix in `web/src/main.ts`. Relay ↔ IME: the abstract socket name `rv-ime` in `relay/internal/relay/imelink.go` (also `relay/internal/fakeadb/redroid.go` for tests) and `android/ime/.../ImeLink.kt` | They are kept as stored-state and protocol names. If you rename them, change both sides together (a new `rv.` prefix also forgets the settings stored in browsers). |
| Change the icons | App: `android/app/src/main/res/drawable/ic_launcher_bg.xml`, `ic_launcher_fg.xml`. Web: `web/src/icons/` (`favicon.svg`; PNGs are produced by `CHROME=<path to chrome-headless-shell> node web/scripts/icons.mjs`) | The PNGs are committed because the image build has no browser. |
| Change the Android package name | `applicationId`/`namespace` in `android/app/build.gradle.kts` and `android/ime/build.gradle.kts`, the source directories under `src/*/java/`, the IME component names `imeRemoteID` and `imeNonceID` in `relay/internal/relay/ime.go` (also `relay/internal/fakeadb/redroid.go` for tests), and in `tools/test/emu_session.sh` the `PKG` default and the `ViewerActivity` component name | The relay selects the IME by its component name; if they differ, Korean input silently falls back to key injection. |
| Bake in a default relay address | `./gradlew assembleRelease -PdefaultRelayHost=relay.example.org [-PfallbackRelayIp=10.0.0.1]` → `APP/connect/Endpoints.kt` | Users can still change it in the app's settings (IPv4 address or host name). Default port is `RelayProtocol.PORT` (27200). |
| Use it without a VPN | Nothing to build differently: the app's WireGuard tunnel (`APP/vpn/`) is only used when a config is imported and auto-connect is enabled | The relay has no authentication on the app port (27200 TCP/UDP) or the web entry (27280), and the `Origin` check only stops browsers. Recommended: use it only inside your LAN or VPN (`ALLOW_CIDR` = that range), and a VPN from outside. If you still put only the web client behind a reverse proxy, see README "Security": firewall 27200, 27280 and 27201 so that only the proxy reaches 27280; WebTransport (UDP 27201) does not go through the proxy; `ALLOW_CIDR` sees the proxy's address. |
| Remove the built-in WireGuard tunnel entirely | `APP/vpn/` (and `vpn/tunnel/`), its callers (grep for `scrcpyrelay.vpn`), the `com.wireguard.android:tunnel`, zxing and CameraX dependencies in `android/app/build.gradle.kts`, and the `CAMERA` permission | Expect a fair amount of compile-error-driven cleanup. Keep `vpn/VpnPath.kt` and `vpn/WgPath.kt` (or move them): the reachability check also runs without a tunnel. |
| Control who may connect | `ALLOW_CIDR` (source networks, all listeners), `WEB_ORIGINS` (allowed browser `Origin`s), set in `compose.yaml` / env; checks in `relay/internal/relay/server.go`, `web.go`, `wt.go` | Both are empty by default: an empty `ALLOW_CIDR` refuses every connection (only a HEALTH request from loopback is answered), an empty `WEB_ORIGINS` refuses all browsers. Examples: LAN only `ALLOW_CIDR=192.168.0.0/16`; VPN only `ALLOW_CIDR=10.0.0.0/24` (the setup it was built for). Behind a reverse proxy, `ALLOW_CIDR` sees the proxy's address for the web entry (`X-Forwarded-For` is not trusted). UDP and WebTransport media need a per-session token handed out on the control channel (`media_udp.go`, `wt.go`); it binds media to a control session and is not a login. |
| Change video quality, fps or size | Default bit rate: `VIDEO_BIT_RATE_KBPS` (Redroid's encoder ignores it). Bit rate range: `relay/internal/proto/settings.go` (2000 to 25000). Server command: `startTemplate` in `relay/internal/scrcpy/scrcpy.go`. H.264 or H.265: `VIDEO_CODEC`, `VIDEO_ENCODER_H265`; rules in `relay/internal/hub/h265.go`. Allowed fps/size values: `relay/internal/proto/params.go` (`MaxFps` 30/60, `MaxSize` 0/1280/960) | New values must also be offered by the clients (bit rates: `RATES` in `web/src/own.ts` with the buttons in `web/src/index.html`, and `APP/OwnSettings.kt`; fps: `web/src/index.html`, `APP/ViewerSettingsSheet.kt`) and accepted by `Validate()`. If you raise the highest bit rate, also check `PACE_MBPS` (UDP sends about 1.27 times the video) and `gopMaxBytes` in `relay/internal/hub/hub.go`. The scrcpy test in `relay/internal/scrcpy/scrcpy_test.go` checks the exact command. |
| Change audio formats or the default | Encoders: `relay/internal/audioenc/` (FLAC, Opus via cgo; `noaudioenc` build tag disables them). Per-viewer choice: `relay/internal/hub/`. Defaults: `web/src/main.ts` (`"opus"`), `APP/audio/AudioCodecDefault.kt` | The device always captures raw PCM (48 kHz stereo); the relay encodes per format only while someone uses it. |
| Change the on-screen keyboard / IME behaviour | Relay side: `relay/internal/relay/ime.go` (AOSP LatinIME on/off, remembered in `STATE_DIR/ime`), `imelink.go`. Device side: `android/ime/src/main/java/.../ime/RemoteIme.kt`. Clients: `web/src/input/`, `APP/input/` | Message formats are in `protocol/PROTOCOL.md` ("Remote input method") and `protocol/ime_vectors.json`. |
| Change the touch-start hold (three-finger menu) | App: `HOLD_MS` in `APP/TouchRouter.kt` (state machine `APP/TouchHold.kt`). Web: `HOLD_MS` in `web/src/main.ts` (state machine `web/src/input/touchhold.ts`). Shared cases: `protocol/touch_hold_vectors.json` | The first 60 ms of each touch are held back so that a three-finger double tap (the menu gesture) sends nothing to the device; a CANCEL sent afterwards is not enough, since some UI toolkits (e.g. Unity uGUI) treat it as a release and click the button under the finger. Single-finger touches start up to 60 ms later. `0` turns the hold off. Mouse and pen input are never held. Users can also switch the menu gesture off at runtime (setting "Three-finger menu": app `APP/TripleMenuPref.kt`, web localStorage `rv.triple_menu`); then nothing is held, three-finger taps go to the device, and the menu opens with Back (app) or by swiping in from the right edge (web). |
| Tune or turn off resync (resending the GOP) | Relay `RESYNC=off` turns it off. Decision: `DecideResync` in `relay/internal/hub/resync.go` (constants in `protocol/constants.json` `resync`). Drawing rule: `APP/CatchUpRender.kt`, `web/src/resync.ts`. Shared cases: `protocol/resync_vectors.json` | After a mid-session break the relay resends its cached GOP to that viewer only when the catch-up can finish before the next key frame (PROTOCOL "Resync"). Change the constants in `constants.json` and the three implementations together; the vectors test each side. On a device whose encoder honours key frame requests or uses short key intervals, resync matters less. |
| Tune what is drawn when a viewer joins late | `APP/stats/GopCatchup.kt` (the kept output: `APP/stats/CatchupOutputs.kt`), `web/src/catchup.ts`. Shared cases: `protocol/catchup_vectors.json` | The viewer draws the first key frame, then decodes the rest of the cached GOP without drawing until it reaches live, 5 seconds at most; on a still screen it draws the newest frame after 80 ms (PROTOCOL "Late-join catch-up"). Change both implementations and the vectors together. |
| Tune or remove the sharpening of enlarged video (web) | When it turns on and off: `web/src/hq.ts` (`HQ`). Shader: `web/src/upscale.ts`. Default: `hqPref` in `web/src/main.ts` | PC layout only. It needs WebGL2 in a worker; without it the plain 2D canvas is used. |
| Upgrade scrcpy-server | `relay/scripts/fetch-scrcpy-server.sh` (`VERSION`, `SHA256`), `relay/internal/scrcpy/scrcpy.go` (`scrcpyVersion`, `JarSHA`, `//go:embed` file name, `startTemplate` options, the `list_encoders` output read in `encoder.go`, device path `/data/local/tmp/scrcpy-server-v5.jar`), `APP/scrcpy/ScrcpyServer.kt` (`VERSION`); the version is also written in `README.md`, `NOTICE` and `protocol/PROTOCOL.md` | Take the SHA-256 from the official release; the relay checks `JarSHA` again at runtime and does not start a server that differs. Only 5.0.1 has been tested. Re-check the server options and the control/stream formats against the scrcpy release notes — the relay parses the server's streams directly (config grouping, GOP cache, key-frame detection: PROTOCOL "Hub"), and the web/app build control messages byte by byte (`web/src/coords.ts`, `APP/scrcpy/Control.kt`). |
| Add a field to the relay protocol | Go: `relay/internal/proto/`; TypeScript: `web/src/proto.ts`; Kotlin: `APP/relay/RelayProtocol.kt` (IME: `android/ime/.../Wire.kt`); vectors: `protocol/*.json`; docs: `protocol/PROTOCOL.md` and `protocol/PROTOCOL.ko.md` | Update all three implementations and the vectors together; each side has a constants/vectors test (`*/constants_test.go`, `web/test/protocol.test.ts`, `ProtocolConstantsTest.kt`). Append fields rather than reordering, so older clients keep working. |
| Use another device instead of Redroid | `ADB_ADDR=<device>:5555` (adb over TCP on the device), `VIDEO_ENCODER=<encoder>` only if the automatic choice does not work; code: `relay/internal/scrcpy/encoder.go` | If the device asks for permission, allow the relay on its screen (README "Using a regular Android device"; code: `relay/internal/adb/auth.go`). `adb tcpip` is not encrypted: use it only on a trusted network or VPN. Without `OMX.redroid.h264.encoder` the relay uses the device's default encoder and a key frame every 2.5 s (`VIDEO_KEY_INTERVAL_S`). RemoteIme can be installed on any Android 11+ device. |
| Enable diagnostic log storage | Relay `LOG_UPLOAD=1`; the app also needs the switch in its settings; code: `relay/internal/logup/`, `relay/internal/relay/web_log.go`, `APP/log/LogSync.kt` | Logs are stored inside the device under `/data/local/tmp/viewer-logs`. Off by default. The browser client always sends its log batches (no switch); the app uploads only with its switch on, and while it is off the app also does not run its network path probe. |
| Change ports | `LISTEN`, `HTTP_LISTEN`, `WT_LISTEN` (relay env), published ports in `compose.yaml`, default app port `RelayProtocol.PORT` | The app uses the same port for TCP and UDP. The relay advertises its own UDP port (OK `udpPort`) and WT port (W_OK `wt.url`), so publish 27200/udp and 27201/udp on the same host port numbers as `LISTEN`/`WT_LISTEN`. |

## Building and testing

```bash
relay/scripts/fetch-scrcpy-server.sh                       # required before go build/test
(cd web && npm ci && npm run typecheck && npm test && npm run build)
(cd relay && go vet -tags nolibopusfile ./... && go test -tags nolibopusfile ./...)  # needs libFLAC/libopus
#   without libFLAC/libopus: use -tags noaudioenc instead (raw audio only), for go vet/test/build alike
(cd android && ./gradlew testDebugUnitTest assembleDebug)
docker build -f relay/Dockerfile --target test .            # the only build that runs go vet and go test -race
```

Requirements: Go 1.27+, Node (the image uses node 26), JDK 17 and the Android SDK.
