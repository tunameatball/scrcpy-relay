import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { TouchHold, HOLD_DOWN, HOLD_UP, HOLD_MOVE, type TouchEv } from "../src/input/touchhold";

// 앱 TouchHold 와 같은 표(protocol/touch_hold_vectors.json). 실행 위치는 web/.
const vectors = JSON.parse(readFileSync("../protocol/touch_hold_vectors.json", "utf8")) as {
  cases: { name: string; hold_ms: number; steps: { t: number; op: string; a?: string; id?: number; last?: boolean; want?: number | boolean }[]; sent: [number, string, number][] }[];
};
const ACT: Record<string, number> = { DOWN: HOLD_DOWN, UP: HOLD_UP, MOVE: HOLD_MOVE };
const NAME = ["DOWN", "UP", "MOVE", "CANCEL"];

/** 손으로 돌리는 시계와 타이머(앱 시험의 Clock 과 같다). */
class Clock {
  now = 0;
  private tasks: [number, () => void][] = [];
  later = (d: number, r: () => void): void => { this.tasks.push([this.now + d, r]); };
  advance(to: number): void {
    for (;;) {
      const due = this.tasks.filter((t) => t[0] <= to).sort((x, y) => x[0] - y[0])[0];
      if (!due) break;
      this.tasks.splice(this.tasks.indexOf(due), 1);
      this.now = due[0];
      due[1]();
    }
    this.now = to;
  }
}

for (const c of vectors.cases) {
  test(`touch hold: ${c.name}`, () => {
    const clock = new Clock();
    const sent: [number, string, number][] = [];
    const h = new TouchHold(c.hold_ms, (e: TouchEv) => sent.push([clock.now, NAME[e.action]!, e.id]), clock.later);
    for (const s of c.steps) {
      clock.advance(s.t);
      const ev = (): TouchEv => ({ action: ACT[s.a!]!, id: s.id!, atMs: s.t });
      switch (s.op) {
        case "down": h.down(ev()); break;
        case "event": h.event(ev(), s.last === true); break;
        case "discard": assert.equal(h.discard(), s.want, `${c.name} discard @${s.t}`); break;
        case "holding": assert.equal(h.isHolding, s.want, `${c.name} holding @${s.t}`); break;
        case "sent_n": assert.equal(sent.length, s.want, `${c.name} sent_n @${s.t}`); break;
        case "advance": break;
        default: assert.fail(`모르는 op ${s.op}`);
      }
    }
    assert.deepEqual(sent, c.sent);
  });
}
