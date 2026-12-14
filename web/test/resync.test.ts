import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { ResyncGate } from "../src/resync";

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
