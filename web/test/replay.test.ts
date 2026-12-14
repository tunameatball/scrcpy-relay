import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { TargetController } from "../src/audio/tuning";
import * as R from "./replay";

// 앱 JitterReplay(Kotlin)로 뽑은 줄(fixtures/kotlin-replay.txt)과 TS 옮김이 숫자 하나까지 같아야 한다.
// 줄 꼴은 Kotlin 쪽 덤프와 같다: 도착 열(ARR)과 결과(RES, before = learnHoldMs 1, after = 지금 규칙).
const f6 = (x: number) => x.toFixed(6);

function lines(): string[] {
  const out: string[] = [];
  const series: [string, number[], number][] = [
    ["LTE_2254", R.LTE_2254, R.LTE_JITTER_MS],
    ["LTE_2210", R.LTE_2210, R.LTE_JITTER_MS],
    ["WIFI_0543", R.WIFI_0543, R.WIFI_JITTER_MS],
    ["HANDOVER", [...R.LTE_2254.slice(0, 90), ...R.WIFI_0543.slice(0, 120)], R.WIFI_JITTER_MS],
  ];
  for (const [name, s, j] of series) for (const seed of [1, 2, 3]) {
    const init = name.startsWith("WIFI") ? 50 : 70;
    const arr = R.arrivals(s, j, seed);
    out.push(`ARR ${name} ${seed} n=${arr.length} a10=${f6(arr[10]!)} last=${f6(arr[arr.length - 1]!)}`);
    for (const [ctlName, ctl] of [["before", new TargetController(init, 10, 1)], ["after", new TargetController(init)]] as const) {
      const r = R.run(arr, init, ctl, name === "HANDOVER" ? 450_000 : 0);
      out.push(`RES ${name} ${seed} ${ctlName} changes=${r.targetChanges} ups=${r.ups} downs=${r.downs} underruns=${r.underruns} ` +
        `target_mean=${f6(r.meanTargetMs)} peak=${r.peakTargetMs} level_mean=${f6(r.meanLevelMs)} ` +
        `gap_p95=${r.gapP95Ms} gap_max=${r.gapMaxMs} drift_ms=${r.driftMs} end=${r.endTargetMs} tail=${f6(r.tailMeanTargetMs)}`);
    }
  }
  return out;
}

test("replay: TS 옮김이 앱 JitterReplay 와 숫자가 같다(LTE 2개·Wi-Fi·LTE→Wi-Fi, 시드 3개)", () => {
  const want = readFileSync(new URL("../test/fixtures/kotlin-replay.txt", import.meta.url), "utf8").trim().split("\n");
  const got = lines();
  assert.equal(got.length, want.length);
  for (let i = 0; i < want.length; i++) assert.equal(got[i], want[i]);
});

// 앱 JitterReplayTest 의 판단도 그대로.
test("replay: LTE 는 덜 출렁이고 underrun 은 늘지 않는다, Wi-Fi 는 그대로", () => {
  const avg = (rs: R.ReplayResult[], k: (r: R.ReplayResult) => number) => rs.reduce((a, r) => a + k(r), 0) / rs.length;
  for (const s of [R.LTE_2254, R.LTE_2210]) {
    const arr = [1, 2, 3].map((seed) => R.arrivals(s, R.LTE_JITTER_MS, seed));
    const b = arr.map((a) => R.run(a, 70, new TargetController(70, 10, 1)));
    const a = arr.map((x) => R.run(x, 70, new TargetController(70)));
    assert.ok(avg(b, (r) => r.targetChanges) >= 30);
    assert.ok(avg(a, (r) => r.targetChanges) <= avg(b, (r) => r.targetChanges) / 2);
    assert.ok(avg(a, (r) => r.underruns) <= avg(b, (r) => r.underruns));
    assert.ok(Math.max(...a.map((r) => r.peakTargetMs)) <= 150);
  }
  const w = [1, 2, 3].map((seed) => R.run(R.arrivals(R.WIFI_0543, R.WIFI_JITTER_MS, seed), 50));
  assert.deepEqual(w.map((r) => [r.targetChanges, r.underruns, r.endTargetMs]), [[1, 0, 40], [1, 0, 40], [1, 0, 40]]);
});
