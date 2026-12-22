import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { GopCatchup, HeldOutput, FAST_RATIO, FAST_WIN_MS, IDLE_MS } from "../src/catchup";
import { scrollMessage, touchMessage, ACTION_DOWN, POINTER_MOUSE, BUTTON_PRIMARY } from "../src/coords";

// 공용 표 protocol/catchup_vectors.json(앱 GopCatchupTest.kt 와 같은 파일). 실행 위치는 web/.
const v = JSON.parse(readFileSync("../protocol/catchup_vectors.json", "utf8")) as {
  consts: { close_us: number; fast_ratio: number; fast_win_ms: number; idle_ms: number; max_skip_ms: number };
  cases: { name: string; events: [number, number, number][];
    expect: { draws: string; why: string; skip_n: number; result: { ms: number; frames: number; span_ms: number; backlog_max_ms: number } | null } }[];
};

test("catchup: 표가 비어 있지 않고 값이 같다", () => {
  assert.ok(v.cases.length >= 15);
  assert.deepEqual([FAST_RATIO, FAST_WIN_MS, IDLE_MS], [v.consts.fast_ratio, v.consts.fast_win_ms, v.consts.idle_ms]);
});

for (const c of v.cases) {
  test(`catchup: ${c.name}`, () => {
    const g = new GopCatchup(v.consts.close_us, v.consts.max_skip_ms);
    // 두 번째는 reset 뒤 같은 답(앞 상태가 남지 않는다)
    for (let round = 0; round < 2; round++) {
      let draws = "";
      for (const [op, t, pts] of c.events) { if (op === 0) g.onInput(pts, t); else draws += (op === 1 ? g.draw(pts, t) : g.idle(t)) ? "1" : "0"; }
      const r = g.result;
      assert.deepEqual({ draws, why: g.why, skip_n: g.skipN, result: r && { ms: r.ms, frames: r.frames, span_ms: r.spanMs, backlog_max_ms: r.backlogMaxMs } }, c.expect);
      g.reset();
      assert.equal(g.result, null);
    }
  });
}

test("catchup: 새 영상이면 붙든 것을 그리지 않는다", () => {
  const g = new GopCatchup();
  g.onInput(0, 0); g.onInput(16_667, 1);
  assert.equal(g.draw(0, 3), true); assert.equal(g.draw(16_667, 6), false);
  g.reset();
  assert.equal(g.idle(1000), false);
});

test("held output: 하나만 붙들고 한 번만 놓는다", () => {
  const freed: number[] = [];
  const h = new HeldOutput<number>((n) => freed.push(n));
  h.drop(); assert.equal(h.take(), null);
  h.hold(1); h.hold(2); assert.deepEqual(freed, [1]);
  assert.equal(h.take(), 2); h.drop(); // 꺼낸 것은 부른 쪽 것
  assert.deepEqual(freed, [1]); assert.ok(h.empty);
  h.hold(3); h.drop(); h.drop();
  assert.deepEqual(freed, [1, 3]);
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
