// 소리 받기 조각을 기다리는 줄(gate.ts): 차례·받은 때의 값, 넘침, 받는 중 끊기·다시 붙기, 받기 실패.
import { test, mock } from "node:test";
import assert from "node:assert/strict";
import { AudioChunk, AudioGate, type AudioMod } from "../src/audio/gate";
import type { AudioShared } from "../src/audio/shared";

class Fake {
  static made: Fake[] = [];
  calls: unknown[][] = [];
  constructor(readonly sh: unknown, _log: unknown, readonly net: unknown) { Fake.made.push(this); }
  onCodec(...a: unknown[]) { this.calls.push(["codec", ...a]); }
  onPacket(config: boolean, pts: number, data: Uint8Array, at: number, loss: boolean) { this.calls.push(["pkt", config, pts, data[0], at, loss]); }
  onDeviceChange(...a: unknown[]) { this.calls.push(["device", ...a]); }
  flush() { this.calls.push(["flush"]); }
  close() { this.calls.push(["close"]); }
  summary() { return "audio=on"; }
}
const MOD = { AudioReceiver: Fake } as unknown as AudioMod;
const SH = (n: number) => ({ n }) as unknown as AudioShared;
const D = (n: number) => new Uint8Array([n]);
const settle = async () => { for (let i = 0; i < 10; i++) await Promise.resolve(); };

/** 손으로 끝내는 조각 받기. */
function rig() {
  Fake.made = [];
  const waits: { n: number; ok: () => void; fail: () => void }[] = [];
  const logs: string[] = [];
  const chunk = new AudioChunk((n) => new Promise<AudioMod>((ok, no) => { waits.push({ n, ok: () => ok(MOD), fail: () => no(new TypeError("Failed to fetch")) }); }));
  const gate = (n = 1) => new AudioGate(chunk, SH(n), (_t, m) => logs.push(m), "wifi");
  return { chunk, waits, logs, gate };
}

test("gate: 기다리는 동안 온 꼴·설정·패킷이 차례대로, 받은 때의 도착 시각·잃음으로 들어간다", async () => {
  const { waits, logs, gate } = rig();
  const g = gate();
  g.onCodec(7);
  g.onPacket(true, 0, D(1), 100, false);
  g.onPacket(false, 0, D(2), 101, false);
  g.onDeviceChange(105, "base");
  g.onPacket(false, 30_000, D(3), 137, true);
  assert.equal(g.r, null);
  assert.equal(g.summary(), "audio=loading");
  waits[0]!.ok(); await settle();
  g.onPacket(false, 40_000, D(4), 141, false); // 조각이 온 뒤로는 바로
  assert.equal(Fake.made.length, 1);
  assert.equal(Fake.made[0]!.net, "wifi");
  assert.deepEqual(Fake.made[0]!.calls, [["codec", 7], ["pkt", true, 0, 1, 100, false], ["pkt", false, 0, 2, 101, false], ["device", 105, "base"],
    ["pkt", false, 30_000, 3, 137, true], ["pkt", false, 40_000, 4, 141, false]]);
  assert.match(logs[0]!, /^chunk ms=\d+ queued_n=5 drop_n=0 fail_n=0$/);
});

test("gate: 오래 걸리면 100ms 넘은 소리만 버리고 꼴·설정은 남긴다", async () => {
  const { waits, logs, gate } = rig();
  const g = gate();
  g.onCodec(7);
  g.onPacket(true, 0, D(1), 0, false);
  for (let t = 0; t <= 3_000; t += 10) g.onPacket(false, t * 1000, D(2), t, false);
  waits[0]!.ok(); await settle();
  const c = Fake.made[0]!.calls;
  assert.deepEqual(c.slice(0, 2), [["codec", 7], ["pkt", true, 0, 1, 0, false]]);
  assert.deepEqual([c.length, c[2]![4], c.at(-1)![4]], [2 + 11, 2_900, 3_000]);
  assert.match(logs[0]!, /queued_n=13 drop_n=290 /);
});

test("gate: 받는 중 끊고 다시 붙으면 옛 세션 것은 버리고 새 세션 것만 들어간다", async () => {
  const { waits, gate } = rig();
  const a = gate(1);
  a.onCodec(7); a.onPacket(false, 0, D(1), 0, false);
  a.close();
  a.onPacket(false, 1, D(1), 1, false);
  const b = gate(2);
  b.onCodec(8); b.onPacket(false, 5, D(9), 50, false);
  assert.equal(waits.length, 1); // 받는 것은 하나를 같이 기다린다
  waits[0]!.ok(); await settle();
  assert.equal(Fake.made.length, 1);
  assert.deepEqual(Fake.made[0]!.sh, SH(2));
  assert.deepEqual(Fake.made[0]!.calls, [["codec", 8], ["pkt", false, 5, 9, 50, false]]);
  assert.equal(a.r, null);
  // 그다음 세션은 기다리지 않는다
  assert.ok(gate(3).r);
  assert.equal(waits.length, 1);
});

test("gate: 비우기는 줄의 소리만 버린다", async () => {
  const { waits, gate } = rig();
  const g = gate();
  g.onCodec(7); g.onPacket(true, 0, D(1), 0, false); g.onPacket(false, 0, D(2), 1, false);
  g.flush();
  g.onPacket(false, 9, D(3), 9, false);
  waits[0]!.ok(); await settle();
  assert.deepEqual(Fake.made[0]!.calls.map((x) => x[3] ?? x[0]), ["codec", 1, 3]);
  g.flush(); g.close();
  assert.deepEqual(Fake.made[0]!.calls.slice(-2), [["flush"], ["close"]]);
});

test("gate: 미리 받기가 실패하면 소리를 시작할 때 다시 받고, 실패하면 2초 뒤 다시, 5번이면 그만", async () => {
  mock.timers.enable({ apis: ["setTimeout"] });
  try {
    const { chunk, waits, logs, gate } = rig();
    chunk.load().catch(() => {});
    waits[0]!.fail(); await settle();
    const g = gate();
    g.onCodec(7); g.onPacket(true, 0, D(1), 0, false);
    assert.equal(waits.length, 2);
    waits[1]!.fail(); await settle();
    assert.match(logs[0]!, /^chunk_fail n=1 retry=1 TypeError: Failed to fetch/);
    mock.timers.tick(1_999); assert.equal(waits.length, 2);
    mock.timers.tick(1); assert.equal(waits.length, 3);
    assert.deepEqual(waits.map((w) => w.n), [0, 1, 2], "실패할 때마다 다른 주소로 받게 수를 넘긴다(브라우저가 실패한 주소를 기억한다)");
    waits[2]!.ok(); await settle();
    assert.equal(Fake.made[0]!.calls.length, 2); // 꼴·설정이 남아 있다
    assert.match(logs[1]!, /queued_n=2 drop_n=0 fail_n=1$/);

    const r2 = rig(), g2 = r2.gate();
    for (let i = 0; i < AudioGate.TRIES; i++) { r2.waits[i]!.fail(); await settle(); mock.timers.tick(AudioGate.RETRY_MS); }
    assert.equal(r2.waits.length, AudioGate.TRIES);
    assert.match(r2.logs.at(-1)!, /^chunk_fail n=5 retry=0/);
    g2.onPacket(false, 0, D(1), 0, false);
    assert.equal(g2.summary(), "audio=chunk_fail");

    const r3 = rig(), g3 = r3.gate();
    r3.waits[0]!.fail(); await settle();
    g3.close(); mock.timers.tick(10_000);
    assert.equal(r3.waits.length, 1); // 끊으면 다시 받지 않는다
  } finally { mock.timers.reset(); }
});
