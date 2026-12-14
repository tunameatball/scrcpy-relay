#!/usr/bin/env python3
"""UDP 소리 탐침: attach(udp, 소리 codec) 뒤 UDP 로 오는 소리 패킷(0x22 AUDIO·0x27 AUDIO_PIECE)의 머리를 처음 몇 개 찍는다. CTRL 없음."""
import socket, struct, sys, threading, time
host, port, secs, prefix, want = sys.argv[1], int(sys.argv[2]), float(sys.argv[3]), int(sys.argv[4], 16), sys.argv[5]
code = {"raw": 1, "flac": 2, "opus": 3}[want]
fr = lambda t, p=b"": bytes([t]) + struct.pack(">I", len(p)) + p
def rx(s, n):
    b = b""
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c: raise EOFError
        b += c
    return b
ctl = socket.create_connection((host, port), timeout=10)
ctl.sendall(fr(1, b"SRLY" + bytes([1]) + struct.pack(">IHB", 0, prefix, 0x04 | 0x02 | 0x01) + struct.pack(">BBH", 60, code, 0)))
h = rx(ctl, 5); p = rx(ctl, struct.unpack(">I", h[1:])[0])
session, token, uport = struct.unpack(">IIH", p[:10])
print("ok audio_byte", p[79], "udp_port", uport)
u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); u.settimeout(0.2)
stop = time.time() + secs
def keep():
    while time.time() < stop:
        ctl.sendall(fr(0x11, struct.pack(">Q", int(time.time()*1000))))
        u.sendto(bytes([1, 0x20, 0, 0]) + struct.pack(">II", session, token), (host, uport))
        time.sleep(0.5)
threading.Thread(target=keep, daemon=True).start()
shown = {0x22: 0, 0x27: 0}; cnt = {0x22: 0, 0x27: 0}
while time.time() < stop:
    try: d, _ = u.recvfrom(4096)
    except socket.timeout: continue
    t = d[1]
    if t not in cnt: continue
    cnt[t] += 1
    if shown[t] < 4:
        shown[t] += 1
        fl, ses, seq, codec = struct.unpack(">HIII", d[2:16])
        print(f"type={t:#x} flags={fl} seq={seq} codec={codec:08x} len={len(d)}")
print("counts", {hex(k): v for k, v in cnt.items()})
