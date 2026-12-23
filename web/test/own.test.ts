import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { changed, follows, mbps, NONE, onOk, RATES, rateOf, shown, toSend, type Vals } from "../src/own";
import { SETTINGS } from "../src/proto";

type Case = { name: string; mem: Vals; sent: Vals; ok: { fps: number; kbps?: number; cap?: boolean; pick?: string }; want: { send: Vals; shown: Vals; follow: boolean } };
const { cases } = JSON.parse(readFileSync("../protocol/own_vectors.json", "utf8")) as { cases: Case[] };

for (const c of cases) {
  test(`own: ${c.name}`, () => {
    const o = onOk(c.mem, c.sent, { maxFps: c.ok.fps, bitrateKbps: c.ok.kbps, capSupported: c.ok.cap, pick: c.ok.pick as "own" });
    assert.deepEqual({ send: toSend(o, c.mem), shown: shown(o, c.mem), follow: follows(o, c.mem) }, c.want);
    assert.equal(o.rate, c.ok.kbps === undefined ? "old" : c.ok.cap ? "ok" : "ignored");
  });
}

test("own: 붙기 전에는 기억, 고르면 그 값만 바뀐다", () => {
  const mem: Vals = { fps: 60, kbps: 4000 };
  assert.deepEqual(toSend(NONE, mem), mem);
  assert.equal(changed(NONE, { fps: 30 }), NONE);
  const o = onOk(mem, mem, { maxFps: 30, bitrateKbps: 15000, capSupported: true, pick: "follow" });
  assert.deepEqual(toSend(changed(o, { fps: 60 }), mem), { fps: 60, kbps: 15000 });
});

test("own: 고르는 값은 범위 안, 글자", () => {
  for (const k of RATES.slice(1)) assert.ok(k >= SETTINGS.MIN_KBPS && k <= SETTINGS.MAX_KBPS);
  assert.deepEqual([null, "", "8000", "0", "9000", "x"].map(rateOf), [0, 0, 8000, 0, 0, 0]);
  assert.deepEqual([8000, 7500, 25000, 2345].map(mbps), ["8", "7.5", "25", "2.3"]);
});
