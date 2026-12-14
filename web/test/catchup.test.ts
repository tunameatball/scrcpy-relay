import { test } from "node:test";
import assert from "node:assert/strict";
import { GopCatchup } from "../src/catchup";
import { scrollMessage, touchMessage, ACTION_DOWN, POINTER_MOUSE, BUTTON_PRIMARY } from "../src/coords";

// 앱 GopCatchupTest.kt 와 같은 값.
test("catchup: late join backlog catches up (app GopCatchupTest)", () => {
  const g = new GopCatchup();
  const frameUs = 16_667;
  for (let i = 0; i < 144; i++) g.onInput(i * frameUs);
  let t = 1_000; // ms
  let r = null;
  for (let i = 0; i < 144; i++) {
    t += 3;
    r = g.onOutput(i * frameUs, t);
    if (r) break;
  }
  assert.ok(r);
  assert.equal(r.frames, 142);
  assert.equal(r.ms, 423);
  assert.equal(r.spanMs, 2350);
  assert.equal(r.backlogMaxMs, 2383);
  assert.equal(g.onOutput(144 * frameUs, t + 16), null);
});

test("catchup: live is immediate, counts dropped frames, resets", () => {
  const g = new GopCatchup();
  g.onInput(0); g.onInput(16_667);
  const r = g.onOutput(16_667, 5, 2)!;
  assert.deepEqual(r, { ms: 0, frames: 2, spanMs: 0, backlogMaxMs: 0 });
  g.reset();
  g.onInput(1_000_000);
  assert.equal(g.onOutput(1_000_000, 9)!.ms, 0);
});

test("mouse touch carries buttons, scroll is scrcpy fixed point", () => {
  const t = touchMessage(ACTION_DOWN, POINTER_MOUSE, 5, 6, 1544, 720, 1, BUTTON_PRIMARY, BUTTON_PRIMARY);
  const v = new DataView(t.buffer);
  assert.equal(v.getBigInt64(2), -1n);
  assert.equal(v.getInt32(24), 1); assert.equal(v.getInt32(28), 1);
  const s = scrollMessage(100, 200, 1544, 720, 0, -1);
  assert.equal(s.length, 21);
  const sv = new DataView(s.buffer);
  assert.equal(sv.getUint8(0), 3); assert.equal(sv.getInt32(1), 100); assert.equal(sv.getInt32(5), 200);
  assert.equal(sv.getUint16(9), 1544); assert.equal(sv.getUint16(11), 720);
  assert.equal(sv.getInt16(13), 0); assert.equal(sv.getInt16(15), -2048); // -1/16 * 0x8000
  assert.equal(new DataView(scrollMessage(0, 0, 1, 1, 0, 40).buffer).getInt16(15), 0x7fff); // 상한
});
