#!/usr/bin/env python3
"""두 번째 시청자 탐침: 중계기에 tcp-relay attach 로 붙어 영상만 받는다. CTRL 은 보내지 않는다(기기 입력 없음).
쓰기: probe_attach.py HOST PORT SECONDS [PREFIX_HEX]
붙을 때 먼저 오는 것(세션 메타·설정·GOP)과 그 뒤 실시간을 나눠 센다. STATS 줄은 그대로 찍는다."""
import socket, struct, sys, threading, time

host, port, secs = sys.argv[1], int(sys.argv[2]), float(sys.argv[3])
prefix = int(sys.argv[4], 16) if len(sys.argv) > 4 else 0x0101
SESSION, CONFIG, KEY = 1 << 63, 1 << 62, 1 << 61


def frame(t, p=b""):
    return bytes([t]) + struct.pack(">I", len(p)) + p


def read_exact(s, n):
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            raise EOFError
        b += c
    return b


def read_frame(s):
    h = read_exact(s, 5)
    return h[0], read_exact(s, struct.unpack(">I", h[1:])[0])


t0 = time.time()
ctl = socket.create_connection((host, port), timeout=10)
# HELLO attach: SRLY ver scid=0 prefix flags(bit2 attach, 소리 끔) + fps 60, audio raw, size 0
hello = b"SRLY" + bytes([1]) + struct.pack(">IHB", 0, prefix, 0x04) + struct.pack(">BBH", 60, 1, 0)
ctl.sendall(frame(1, hello))
t, p = read_frame(ctl)
if t != 2:
    print(f"ERR type={t} {p!r}")
    sys.exit(1)
session, token, udp_port = struct.unpack(">IIH", p[:10])
name = p[10:74].rstrip(b"\0").decode()
codec, fps, ac, size, viewers = struct.unpack(">IBBHB", p[74:83])
print(f"{time.strftime('%H:%M:%S')} ok session={session:08x} name={name} codec={codec:08x} fps={fps} audio={ac} size={size} viewers={viewers} ok_ms={(time.time()-t0)*1000:.0f}")

stop = time.time() + secs


def control():
    ctl.settimeout(1.5)
    last_ping = 0
    while time.time() < stop:
        if time.time() - last_ping >= 1:
            ctl.sendall(frame(0x11, struct.pack(">Q", int(time.time() * 1000))))
            last_ping = time.time()
        try:
            t, p = read_frame(ctl)
        except socket.timeout:
            continue
        except EOFError:
            print("control closed")
            return
        if t == 0x13:
            print(f"{time.strftime('%H:%M:%S')} STATS {p.decode()}")
        elif t == 0x03:
            print(f"ERR {p.decode()}")
            return


threading.Thread(target=control, daemon=True).start()
vid = socket.create_connection((host, port), timeout=10)
vid.sendall(frame(4, struct.pack(">IIB", session, token, 0)))
vid.settimeout(1.0)
t_att = time.time()
n = 0
burst_n = burst_b = 0
first_key_at = None
live_after = None
last_at = t_att
heads = []
total = 0
while time.time() < stop:
    try:
        h = read_exact(vid, 12)
    except socket.timeout:
        continue
    except EOFError:
        print("video closed")
        break
    pts, sz = struct.unpack(">QI", h)
    now = time.time()
    if pts & SESSION:
        heads.append(("meta", pts & 0xFFFFFFFF, sz))
        continue
    data = read_exact(vid, sz)
    total += sz
    n += 1
    is_key = bool(pts & KEY) or b"\x00\x00\x01\x65" in data[:64]
    if len(heads) < 4:
        heads.append(("config" if pts & CONFIG else ("key" if is_key else "p"), sz))
    if is_key and first_key_at is None:
        first_key_at = now - t_att
    gap = now - last_at
    # 붙을 때 몰려 온 것(앞 패킷과 5ms 안)과 그 뒤 실시간을 가른다.
    if live_after is None:
        if gap < 0.005 or n <= 2:
            burst_n += 1
            burst_b += sz + 12
        else:
            live_after = now - t_att
    last_at = now
print(f"first={heads} first_key_ms={first_key_at*1000 if first_key_at is not None else -1:.0f} "
      f"burst_frames={burst_n} burst_bytes={burst_b} live_after_ms={(live_after or 0)*1000:.0f} frames={n} bytes={total} secs={secs}")
ctl.close()
vid.close()
