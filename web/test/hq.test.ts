// 선명하게 키우기를 켜고 끄는 판단(hq.ts): 창과 영상 크기, 멈춘 화면에서 켜고 끄기, 조각 받기, 저절로 끔.
import { test } from "node:test";
import assert from "node:assert/strict";
import { HqView, HQ, type HqState, type UpscaleMod } from "../src/hq";

function rig(opt: { init?: boolean; failLoad?: boolean } = {}) {
  const ops: string[] = [], states: HqState[] = [], logs: string[] = [];
  const canvas = "HQ" as unknown as OffscreenCanvas, base = "2D" as unknown as OffscreenCanvas;
  const ctx = { drawImage: (c: unknown, ...r: number[]) => ops.push(`2d<-${c} ${r.join(",")}`) } as unknown as OffscreenCanvasRenderingContext2D;
  const up = { behindN: 0, judgedN: 0, lost: false, fail: false,
    draw(s: unknown, w: number, h: number) { if (up.fail) throw new Error("gl"); ops.push(`hq<-${s} ${w}x${h}`); },
    redraw(w?: number, h?: number, plain = false) { ops.push(`redraw${w ? ` ${w}x${h}` : ""}${plain ? " plain" : ""}`); } };
  let loads = 0;
  let done!: () => void;
  const gate = new Promise<void>((r) => { done = r; });
  const mod = { Upscaler: function () { if (opt.init) throw new Error("no_webgl2"); return up; } } as unknown as UpscaleMod;
  const v = new HqView(canvas, base, ctx, async () => { loads++; await gate; if (opt.failLoad) throw new TypeError("fetch"); return mod; }, (s) => states.push(s), (m) => logs.push(m));
  const loaded = async () => { done(); await new Promise((r) => setImmediate(r)); };
  const F = "F" as unknown as VideoFrame;
  const frame = (w = 1280, h = 720) => v.draw(F, w, h);
  return { v, up, ops, states, logs, loaded, frame, loads: () => loads };
}
const whys = (s: HqState[]) => s.map((x) => (x.on ? "on" : x.why));

test("hq: 창이 영상보다 클 때만 켠다. 조각은 그때 한 번 받고, 받는 동안은 2D 로 그린다", async () => {
  const { v, ops, states, loaded, frame, loads } = rig();
  v.set(true, "", 1280, 720);
  assert.equal(frame(), false); // 같은 크기
  assert.equal(loads(), 0, "켤 일이 없으면 받지 않는다");
  v.set(true, "", 1920, 1080);
  assert.equal(frame(), false);
  frame();
  assert.equal(loads(), 1);
  await loaded();
  assert.deepEqual(ops, ["hq<-2D 1920x1080"], "새 프레임이 없어도 2D 의 마지막 그림으로 채운다");
  assert.equal(frame(), true);
  assert.equal(ops.at(-1), "hq<-F 1920x1080");
  v.set(true, "", 960, 540);
  assert.equal(frame(), false);
  assert.deepEqual(whys(states), ["scale", "loading", "on", "scale"]);
  assert.deepEqual([states[2]!.scale, states[2]!.box, states[2]!.video], [1.5, "1920x1080", "1280x720"]);
});

test("hq: 원하지 않으면(설정 끔·폰 모습) 조각을 받지 않는다", () => {
  const { v, states, frame, loads } = rig();
  v.set(false, "phone", 1920, 1080); frame();
  v.set(false, "setting", 1920, 1080); frame();
  assert.equal(loads(), 0);
  assert.deepEqual(whys(states), ["phone", "setting"]);
});

test("hq: 멈춘 화면에서 끄면 세우지 않은 마지막 그림을 2D 로 옮기고, 창 크기가 바뀌면 다시 그린다", async () => {
  const { v, ops, loaded, frame } = rig();
  v.set(true, "", 1920, 1080); frame(); await loaded(); frame();
  ops.length = 0;
  v.set(true, "", 2560, 1440);
  assert.deepEqual(ops, ["redraw 2560x1440"]);
  ops.length = 0;
  assert.equal(String(v.shown()), "HQ");
  v.set(false, "setting", 2560, 1440);
  assert.deepEqual(ops, ["redraw", "redraw 1280x720 plain", "2d<-HQ 0,0"]);
  assert.equal(String(v.shown()), "2D");
  ops.length = 0;
  v.set(true, "", 2560, 1440);
  v.set(false, "setting", 2560, 1440);
  v.set(true, "", 2560, 1440);
  assert.deepEqual(ops, ["redraw 2560x1440", "redraw 2560x1440"], "되풀이해도 질감의 원본에서 그린다. 2D 에서 다시 올리지 않는다");
  ops.length = 0;
  v.set(false, "setting", 2560, 1440); frame(); // 끈 동안 새 프레임이 왔다: 질감은 옛 그림이다
  v.set(true, "", 2560, 1440);
  assert.deepEqual(ops, ["hq<-2D 2560x1440"]);
});

test("hq: 멈추면 1초 안에 마지막 그림을 2D 에도 두어, 그 뒤 GPU 를 잃어도 남는다", async () => {
  const { v, up, ops, loaded, frame } = rig();
  v.set(true, "", 1920, 1080); frame(); await loaded(); frame();
  ops.length = 0;
  v.tick();
  assert.deepEqual(ops, [], "움직이는 동안은 옮기지 않는다");
  v.tick();
  assert.deepEqual(ops, ["redraw 1280x720 plain", "2d<-HQ 0,0", "redraw 1920x1080"]);
  v.tick();
  assert.equal(ops.length, 3, "한 번만");
  up.lost = true;
  v.tick();
  assert.equal(v.on, false);
  assert.equal(ops.length, 3);
});

test("hq: GPU 가 밀리거나 그리기가 느린 것이 3초 이어지면 끄고 다시 켜지 않는다. 한 번 느린 것은 넘어간다", async () => {
  const { v, up, ops, states, logs, loaded, frame } = rig();
  v.set(true, "", 1920, 1080); frame(); await loaded();
  const second = (behind: number) => { for (let i = 0; i < 60; i++) frame(); up.judgedN = 60; up.behindN = behind; return v.tick(); };
  second(30); second(30); second(0); second(30); second(30);
  assert.equal(v.on, true);
  assert.equal(second(30).behindN, 30);
  assert.equal(v.on, false);
  assert.deepEqual(ops.slice(-2), ["redraw 1280x720 plain", "2d<-HQ 0,0"]);
  assert.match(logs[0]!, /^hq auto_off why=gpu_slow err="behind=30\/60 /);
  v.set(true, "", 2560, 1440);
  assert.equal(frame(), false);
  assert.deepEqual(whys(states), ["loading", "on", "auto_off"]);
  assert.ok(HQ.SLOW_S === 3 && HQ.BEHIND_PCT === 25);
});

test("hq: 조각을 못 받거나, WebGL2 가 없거나, 그리기가 실패하거나, 문맥을 잃으면 2D 로 이어 간다", async () => {
  for (const [opt, why] of [[{ failLoad: true }, "load"], [{ init: true }, "init"]] as const) {
    const { v, states, logs, loaded, frame, loads } = rig(opt);
    v.set(true, "", 1920, 1080); frame(); await loaded();
    assert.equal(frame(), false); frame();
    assert.equal(loads(), 1);
    assert.equal(logs.length, 1);
    assert.match(logs[0]!, new RegExp(`^hq auto_off why=${why} `));
    assert.deepEqual(whys(states), ["loading", "auto_off"]);
  }
  for (const why of ["error", "context_lost"]) {
    const { v, up, ops, logs, loaded, frame } = rig();
    v.set(true, "", 1920, 1080); frame(); await loaded(); frame();
    if (why === "error") up.fail = true; else up.lost = true;
    ops.length = 0;
    if (why === "context_lost") v.tick(); // 멈춘 화면: 프레임이 오지 않아도 1초 안에 안다
    assert.equal(frame(), false, "이 프레임은 부르는 쪽이 2D 로 그린다");
    assert.equal(v.on, false);
    assert.equal(String(v.shown()), "2D");
    assert.deepEqual(ops, []);
    assert.equal(logs.length, 1);
    assert.match(logs[0]!, new RegExp(`why=${why}`));
  }
});
