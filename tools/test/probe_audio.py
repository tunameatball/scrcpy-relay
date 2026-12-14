#!/usr/bin/env python3
"""소리 탐침: tcp-relay attach 로 소리만 받는다(영상 ATTACH 없음, CTRL 없음 — 기기 입력 없음).
쓰기: probe_audio.py HOST PORT SECONDS PREFIX_HEX CODEC(raw|flac|opus)
코덱 u32, 설정 패킷 바이트, 프레임 수·평균 크기·kbps·pts 간격을 찍는다. STATS 의 aud_* 칸도 찍는다."""
import socket, struct, sys, threading, time

host, port, secs, prefix, want = sys.argv[1], int(sys.argv[2]), float(sys.argv[3]), int(sys.argv[4], 16), sys.argv[5]
CONFIG = 1 << 62
code = {"raw": 1, "flac": 2, "opus": 3}[want]


def frame(t, p=b""):
    return bytes([t]) + struct.pack(">I", len(p)) + p


def rx(s, n):
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            raise EOFError
        b += c
    return b


def rframe(s):
    h = rx(s, 5)
    return h[0], rx(s, struct.unpack(">I", h[1:])[0])


ctl = socket.create_connection((host, port), timeout=10)
hello = b"SRLY" + bytes([1]) + struct.pack(">IHB", 0, prefix, 0x04 | 0x01) + struct.pack(">BBH", 60, code, 0)
ctl.sendall(frame(1, hello))
t, p = rframe(ctl)
if t != 2:
    print(f"ERR {p!r}")
    sys.exit(1)
session, token = struct.unpack(">II", p[:8])
fps, ac, size, viewers = struct.unpack(">BBHB", p[78:83])
print(f"{time.strftime('%H:%M:%S')} ok want={want} got_audio_byte={ac} viewers={viewers}")
stop = time.time() + secs


def control():
    ctl.settimeout(1.5)
    last = 0
    while time.time() < stop:
        if time.time() - last >= 1:
            ctl.sendall(frame(0x11, struct.pack(">Q", int(time.time() * 1000))))
            last = time.time()
        try:
            t, p = rframe(ctl)
        except socket.timeout:
            continue
        except EOFError:
            return
        if t == 0x13:
            print(f"{time.strftime('%H:%M:%S')} STATS " + " ".join(x for x in p.decode().split() if x.startswith(("aud_", "viewers", "relay_drop"))))


threading.Thread(target=control, daemon=True).start()
# 영상 ATTACH 도 해야 한다(tcp-relay 는 5초 안에 영상이 붙지 않으면 세션을 닫는다). 영상은 읽어 버린다.
v = socket.create_connection((host, port), timeout=10)
v.sendall(frame(4, struct.pack(">IIB", session, token, 0)))


def drain_video():
    v.settimeout(1.5)
    while time.time() < stop:
        try:
            if not v.recv(65536):
                return
        except socket.timeout:
            continue
        except OSError:
            return


threading.Thread(target=drain_video, daemon=True).start()
a = socket.create_connection((host, port), timeout=10)
a.sendall(frame(4, struct.pack(">IIB", session, token, 1)))
a.settimeout(2)
codec = struct.unpack(">I", rx(a, 4))[0]
print(f"codec={codec:08x} ({codec.to_bytes(4, 'big').decode('latin1')!r})")
n = tot = 0
pts = []
t0 = time.time()
while time.time() < stop:
    try:
        h = rx(a, 12)
    except socket.timeout:
        continue
    except EOFError:
        print("audio closed")
        break
    pt, sz = struct.unpack(">QI", h)
    d = rx(a, sz)
    if pt & CONFIG:
        print(f"config len={sz} hex={d.hex()}")
        continue
    n += 1
    tot += sz
    if len(pts) < 6:
        pts.append(pt)
el = time.time() - t0
gaps = [pts[i + 1] - pts[i] for i in range(len(pts) - 1)]
print(f"frames={n} avg_bytes={tot // max(n, 1)} kbps={tot * 8 / el / 1000:.0f} pts_gaps_us={gaps} secs={el:.1f}")
