English | [한국어](README.ko.md)

# Live test tools

Small probes used while developing the relay against a real Redroid. All of them only **open streams**
(no control messages, no input is sent to the device). Make sure nobody else is watching before you run them
(`docker exec scrcpy-relay /scrcpy-relay healthcheck` should show `sessions=0 viewers=0`).
Afterwards the shared scrcpy server should stop by itself after 60 s (`shared stop why=idle` in the relay log).

| File | What it does |
|---|---|
| `emu_session.sh <name> <secs> <udp\|tcp> [raw\|flac\|opus]` | Uses the app on `emulator-5554` (root): sets transport/audio codec in its prefs, opens the viewer against `RELAY_HOST` for N seconds, then prints a one-line summary plus the relay's session lines (via `ssh $RELAY_SSH docker logs`). Stops if the relay already has sessions (`NOCHECK=1` skips the check). |
| `probe_attach.py HOST PORT SECS [prefix]` | A second viewer over the TCP relay path that only receives video: separates the catch-up part (meta, GOP) from live frames and prints stats. |
| `probe_audio.py HOST PORT SECS prefix raw\|flac\|opus` | Receives audio over the TCP relay path and prints codec/config bytes, kbps and pts gaps. |
| `probe_udp_audio.py HOST PORT SECS prefix raw\|flac\|opus` | UDP attach; prints the headers of the first audio packets (0x22/0x27) to check the cold-start codec order. |

The message formats are described in [`protocol/PROTOCOL.md`](../../protocol/PROTOCOL.md) (Korean: [`PROTOCOL.ko.md`](../../protocol/PROTOCOL.ko.md)).
