English | [한국어](README.ko.md)

# Live test tools

Small probes used while developing the relay against a real Redroid. The Python probes only **open streams**
(no control messages, no input is sent to the device); `emu_session.sh` drives the real app on an emulator.
Make sure nobody else is watching before you run them
(`docker compose exec relay /scrcpy-relay healthcheck` should show `sessions=0 viewers=0`).
Afterwards the shared scrcpy server should stop by itself after 60 s (`shared stop why=idle` in the relay log).

| File | What it does |
|---|---|
| `emu_session.sh <name> <secs> <udp\|tcp> [raw\|flac\|opus]` | Uses the app on `emulator-5554` (root): sets transport/audio codec in its prefs, opens the viewer against `RELAY_HOST` for N seconds, then prints a one-line summary plus the relay's session lines (via `ssh $RELAY_SSH docker logs`). Stops if the relay already has sessions (`NOCHECK=1` skips the check). |
| `probe_attach.py HOST PORT SECS [prefix]` | A second viewer over the TCP relay path that only receives video: separates the catch-up part (meta, GOP) from live frames and prints stats. `prefix` is hexadecimal. |
| `probe_audio.py HOST PORT SECS prefix raw\|flac\|opus` | Receives audio over the TCP relay path and prints codec/config bytes, kbps and pts gaps. `prefix` is hexadecimal. |
| `probe_udp_audio.py HOST PORT SECS prefix raw\|flac\|opus` | UDP attach; prints the headers of the first audio packets (0x22/0x27) to check the cold-start codec order. `prefix` is hexadecimal. |

`emu_session.sh` reads these environment variables:

| Variable | Default | Meaning |
|---|---|---|
| `RELAY_HOST` | *(required)* | Relay address the app connects to. |
| `RELAY_SSH` | `RELAY_HOST` | ssh target of the host that runs the relay container. |
| `RELAY_CONTAINER` | `scrcpy-relay` | Relay container name. With the example `compose.yaml` it is `scrcpy-relay-relay-1`. |
| `OUT` | current directory | Where the log `run-<name>.log` is written. |
| `PKG` | `io.github.tunameatball.scrcpyrelay` | Package name of the app. |

The app is built for arm64 only, so the emulator must be an arm64 image (it does not install on x86_64).

The message formats are described in [`protocol/PROTOCOL.md`](../../protocol/PROTOCOL.md) (Korean: [`PROTOCOL.ko.md`](../../protocol/PROTOCOL.ko.md)).
