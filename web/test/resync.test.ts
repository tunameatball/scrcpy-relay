import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { ResyncGate, resyncTarget } from "../src/resync";

// 따라잡기 그리기 규칙: 공용 표 protocol/resync_vectors.json 의 render(앱 Kotlin 과 같은 표). 실행 위치는 web/.
const v = JSON.parse(readFileSync("../protocol/resync_vectors.json", "utf8")) as {
  render: { name: string; ops: { op: string; pts?: number; want?: string }[] }[];
};
const c = JSON.parse(readFileSync("../protocol/constants.json", "utf8")).resync as { CATCHUP_TIMEOUT_MS: number };

test("resync render: 표가 비어 있지 않다", () => assert.ok(v.render.length >= 4));

for (const k of v.render) {
  test(`resync render: ${k.name}`, () => {
    const g = new ResyncGate(c.CATCHUP_TIMEOUT_MS);
    k.ops.forEach((o, i) => {
      if (o.op === "out") assert.equal(g.out(o.pts!), o.want, `${k.name} #${i} pts=${o.pts}`);
      else if (o.op === "catchup") g.catchup(o.pts!);
      else if (o.op === "session") g.session();
      else assert.fail(`모르는 op ${o.op}`);
    });
  });
}

test("resync render: 목표에 5초 안에 못 닿으면 버린다", () => {
  const g = new ResyncGate(c.CATCHUP_TIMEOUT_MS);
  g.out(1_000_000);
  g.catchup(2_000_000, 0);
  assert.equal(g.out(1_500_000), "catchup");
  assert.equal(g.expired(4_999), false);
  assert.equal(g.expired(5_000), true);
  assert.equal(g.active, false);
  assert.equal(g.out(1_600_000), "render");
});

test("resync 청하기: 손실(why=1)은 앞 요청 뒤 500ms 부터, 디코더 오류는 늘, 중계기가 모르면 청하지 않는다", () => {
  assert.equal(resyncTarget(true, 100, 900, true, 499), -1);
  assert.equal(resyncTarget(true, 100, 900, true, 500), 900);
  assert.equal(resyncTarget(true, 100, -1, false, 0), 100);
  assert.equal(resyncTarget(false, 100, 900, true, Infinity), -1);
  assert.equal(resyncTarget(true, -1, -1, false, Infinity), -1, "받은 것이 없다");
});

test("resync 목표: 언 동안 받은 것까지 넣어 다시 온 GOP 를 건너뛴다(내보낸 것만으로 세우면 옛 장면을 그린다)", () => {
  const F = 16_667, run = (target: number) => {
    const g = new ResyncGate(c.CATCHUP_TIMEOUT_MS), drawn: number[] = [];
    for (let i = 0; i <= 60; i++) g.out(i * F); // 60 까지 그림, 61 을 잃고 얾. 70 까지 머리를 봄
    g.catchup(target);
    for (let i = 0; i <= 72; i++) if (/^render/.test(g.out(i * F))) drawn.push(i); // 키(0)부터 다시 온 GOP
    return drawn;
  };
  assert.deepEqual(run(resyncTarget(true, 60 * F, 70 * F, true, Infinity)), [70, 71, 72]);
  assert.equal(run(60 * F).length, 12, "61~69 가 몰아 그려진다");
});
