import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { changed, follows, mbps, NONE, onOk, RATES, rateOf, shown, toSend, type Vals } from "../src/own";
import { CODEC, SETTINGS } from "../src/proto";

type V = { fps: 30 | 60; kbps: number; codec?: number };
type Case = { name: string; mem: V; sent: V; ok: { fps: number; kbps?: number; cap?: boolean; pick?: string; codec_pref?: number; h265?: boolean }; want: { send: V; shown: V; follow: boolean } };
const full = (v: V): Vals => ({ codec: 0, ...v });
const { cases } = JSON.parse(readFileSync("../protocol/own_vectors.json", "utf8")) as { cases: Case[] };

for (const c of cases) {
  test(`own: ${c.name}`, () => {
    const mem = full(c.mem);
    const o = onOk(mem, full(c.sent), { maxFps: c.ok.fps, bitrateKbps: c.ok.kbps, capSupported: c.ok.cap, pick: c.ok.pick as "own", codec: c.ok.h265 ? CODEC.H265 : CODEC.H264, codecPref: c.ok.codec_pref });
    assert.deepEqual({ send: toSend(o, mem), shown: shown(o, mem), follow: follows(o, mem) }, { send: full(c.want.send), shown: full(c.want.shown), follow: c.want.follow });
    assert.equal(o.rate, c.ok.kbps === undefined ? "old" : c.ok.cap ? "ok" : "ignored");
  });
}

test("own: 붙기 전에는 기억, 고르면 그 값만 바뀐다", () => {
  const mem: Vals = { fps: 60, kbps: 4000, codec: 0 };
  assert.deepEqual(toSend(NONE, mem), mem);
  assert.equal(changed(NONE, { fps: 30 }), NONE);
  const o = onOk(mem, mem, { maxFps: 30, bitrateKbps: 15000, capSupported: true, pick: "follow", codec: CODEC.H264 });
  assert.deepEqual(toSend(changed(o, { fps: 60 }), mem), { fps: 60, kbps: 15000, codec: 0 });
});

test("own: 코덱 — 낼 수 있는지, 내려왔는지", () => {
  const mem: Vals = { fps: 60, kbps: 0, codec: 0 }, s = { maxFps: 60, bitrateKbps: 8000, capSupported: true, pick: "own", codec: CODEC.H264 } as const;
  assert.deepEqual([1, 3].map((codecAvail) => onOk(mem, mem, { ...s, codecAvail }).avail), [false, true]);
  assert.deepEqual([0, 1, 2].map((codecWhy) => onOk(mem, mem, { ...s, codecWhy }).fell), [false, false, true]);
});

test("own: 고르는 값은 범위 안, 글자", () => {
  for (const k of RATES.slice(1)) assert.ok(k >= SETTINGS.MIN_KBPS && k <= SETTINGS.MAX_KBPS);
  assert.deepEqual([null, "", "8000", "0", "9000", "x"].map(rateOf), [0, 0, 8000, 0, 0, 0]);
  assert.deepEqual([8000, 7500, 25000, 2345].map(mbps), ["8", "7.5", "25", "2.3"]);
});
