// 앱 AudioTuningTest·AudioRegulatorTest 를 같은 값으로 옮겼다.
import { test } from "node:test";
import assert from "node:assert/strict";
import { GapWindow, TargetController, TrackBuffer, UnderrunJudge } from "../src/audio/tuning";
import { AudioRegulator, AvJudge, AvSync, type AvFix } from "../src/audio/regulator";
import { JavaRandom } from "./javarandom";

// ---- AudioTuningTest ----

test("tuning: 망 종류로 시작 목표(모르면 셀룰러)", () => {
  assert.equal(TargetController.initialFor("wifi"), 50);
  assert.equal(TargetController.initialFor("cellular"), 70);
  assert.equal(TargetController.initialFor(undefined), 70);
});

test("tuning: underrun 이면 +20, 2초 안의 두 번째는 무시, 200 이 천장", () => {
  const c = new TargetController(50);
  assert.deepEqual(c.onUnderrun(1_000), { fromMs: 50, toMs: 70, why: "up_underrun" });
  assert.equal(c.onUnderrun(2_500), null);
  assert.equal(c.onUnderrun(3_000)!.toMs, 90);
  let t = 3_000;
  for (let i = 0; i < 20; i++) { t += 2_000; c.onUnderrun(t); }
  assert.equal(c.targetMs, 200);
  assert.equal(c.onUnderrun(t + 5_000), null);
});

test("tuning: 200ms 넘는 멈춤 underrun 은 올리지도, 안정 셈을 다시 시작하지도 않는다", () => {
  const c = new TargetController(50);
  c.tick(0, null);
  assert.equal(c.onUnderrun(10_000, 300), null);
  assert.equal(c.targetMs, 50);
  assert.equal(c.onUnderrun(12_000, 120)!.toMs, 70);
  const c2 = new TargetController(70);
  c2.tick(0, null);
  c2.onUnderrun(20_000, 400);
  assert.equal(c2.tick(30_000, null)!.toMs, 60);
  const w = new GapWindow();
  for (let i = 0; i < 10; i++) w.add(i * 100, i === 7 ? 250 : 21);
  assert.equal(w.maxSince(500), 250);
  assert.equal(w.maxSince(800), 21);
});

test("tuning: underrun 은 다음 패킷이 와서 빈틈 길이를 알 때 판단, 1초 넘으면 멈춤", () => {
  const w = new GapWindow();
  let t = 0;
  for (let i = 0; i < 100; i++) { t += 21; w.add(t, 21); }
  const j = new UnderrunJudge();
  j.onUnderrun(t + 60);
  assert.equal(j.poll(t + 100, w.lastAt(), (s) => w.maxSince(s)), null);
  t += 350; w.add(t, 350);
  assert.deepEqual(j.poll(t + 10, w.lastAt(), (s) => w.maxSince(s)), [t - 290, 350]);
  const c = new TargetController(50); c.tick(0, null);
  assert.equal(c.onUnderrun(t, 350), null);
  j.onUnderrun(t + 100);
  assert.deepEqual(j.poll(t + 1_200, w.lastAt(), (s) => w.maxSince(s)), [t + 100, UnderrunJudge.STALL]);
  j.onUnderrun(t + 2_000);
  w.add(t + 2_080, 120);
  assert.deepEqual(j.poll(t + 2_100, w.lastAt(), (s) => w.maxSince(s)), [t + 2_000, 120]);
});

test("tuning: 30초 안정이면 −10, 바닥 40. underrun 이 있으면 다시 센다", () => {
  const c = new TargetController(70);
  const changes: number[] = [];
  const whys = new Set<string>();
  for (let t = 0; t <= 200_000; t += 250) { const x = c.tick(t, null); if (x) { changes.push(x.toMs); whys.add(x.why); } }
  assert.deepEqual(changes, [60, 50, 40]);
  assert.deepEqual([...whys], ["down_stable"]);
  const c2 = new TargetController(70);
  c2.tick(0, null);
  c2.onUnderrun(25_000);
  assert.equal(c2.tick(31_000, null), null);
});

test("tuning: 배운 바닥(T+10, 5분마다 −10, 3분 조용하면 없앰, 멈춤은 안 배움)", () => {
  const c = new TargetController(70);
  c.tick(0, null);
  assert.equal(c.onUnderrun(10_000, 110)!.toMs, 90);
  assert.equal(c.learnedFloorMs, 80);
  let t = 10_000;
  const changes: number[] = [];
  const step = (gap: number) => { const x = c.tick(t, null, gap); if (x) changes.push(x.toMs); };
  while (t < 300_000) { t += 250; step(t % 60_000 === 0 ? 100 : 30); }
  assert.deepEqual(changes, [80]);
  while (t < 340_000) { t += 250; step(t % 60_000 === 0 ? 100 : 30); }
  assert.equal(c.learnedFloorMs, 70);
  assert.deepEqual(changes, [80, 70]);
  while (t < 700_000) { t += 250; step(30); }
  assert.equal(c.learnedFloorMs, 0);
  assert.equal(c.targetMs, 40);
  const s = new TargetController(70); s.tick(0, null);
  assert.equal(s.onUnderrun(5_000, 400), null);
  assert.equal(s.learnedFloorMs, 0);
  const u = new TargetController(70); u.tick(0, null);
  u.onUnderrun(1_000, 110); u.onUnderrun(4_000, 110);
  assert.equal(u.learnedFloorMs, 100);
  assert.equal(u.targetMs, 110);
});

test("tuning: 도착 간격 p95×1.2 아래로 내리지 않고, 낮으면 올린다", () => {
  const c = new TargetController(50);
  assert.deepEqual(c.tick(0, 60), { fromMs: 50, toMs: 72, why: "up_gap" });
  for (let t = 250; t <= 200_000; t += 250) c.tick(t, 60);
  assert.equal(c.targetMs, 72);
  const w = new GapWindow();
  assert.equal(w.p95(), null);
  for (let i = 0; i < 100; i++) w.add(i * 21, i % 15 === 0 ? 120 : 21);
  assert.equal(w.p95(), 120);
});

test("tuning: 목표가 바뀌면 av 기준도 옮긴다", () => {
  const j = new AvJudge();
  let t = 0;
  while (t < 8_000) { j.onSample(150, t, t, true); t += 100; }
  j.shiftBase(20);
  while (t <= 13_000) { j.onSample(170, t, t, true); t += 100; }
  assert.equal(j.baseMs, 170);
  j.shiftBase(-30);
  assert.equal(j.baseMs, 140);
  let fixes = 0;
  while (t < 60_000) { if (j.onSample(140, t, t, true) !== null) fixes++; t += 100; }
  assert.equal(fixes, 0);
});

test("tuning: 출력 버퍼 크기", () => {
  const sr = 48_000;
  const cap = TrackBuffer.capacityFrames(sr, 4810);
  assert.equal(cap, 4810);
  assert.equal(TrackBuffer.initialFrames(0, sr, 192, cap), cap);
  assert.equal(TrackBuffer.initialFrames(1, sr, 192, cap), 960);
  assert.equal(TrackBuffer.initialFrames(1, sr, 512, cap), 1024);
  assert.equal(TrackBuffer.initialFrames(1, sr, null, cap), 960);
  assert.equal(TrackBuffer.onUnderrun(960, cap), 1920);
  assert.equal(TrackBuffer.onUnderrun(3840, cap), cap);
  assert.equal(TrackBuffer.onUnderrun(cap, cap), null);
});

test("tuning: hold 문턱은 쓰는 크기·burst 에서(앱 0.6.2), 20ms 로 묶음", () => {
  const chunk = 240;
  const ms = (f: number) => Math.trunc((f * 1000) / 48_000);
  assert.equal(ms(TrackBuffer.holdMinFrames(960, 192, chunk)), 10);
  assert.equal(ms(TrackBuffer.holdMinFrames(960, null, chunk)), 10);
  assert.equal(ms(TrackBuffer.holdMinFrames(960, 512, chunk)), 15);
  assert.equal(ms(TrackBuffer.holdMinFrames(4800, 1088, chunk)), 20);
  assert.equal(ms(TrackBuffer.holdMinFrames(1920, 192, chunk)), 10);
  assert.equal(ms(TrackBuffer.holdMinFrames(240, 192, chunk)), 5);
  // 웹: 오디오 스레드가 128 프레임씩 8번 몰아 부르면(BT 21ms) burst 1024 → 20ms 로 묶인다.
  assert.equal(ms(TrackBuffer.holdMinFrames(2048, 1024, chunk)), 20);
});

// ---- AudioRegulatorTest ----
const sr = 48_000;
const pkt = (frames = 1024, v = 1000) => new Float32Array(frames * 2).fill(v);
const newChunk = () => new Float32Array(240 * 2);

test("regulator: 고르게 오고 고르게 나가면 버림·빔·흘림 고침 없음", () => {
  const r = new AudioRegulator(60);
  const chunk = newChunk();
  let pts = 0, pushed = 0;
  for (let t = 0; t < 10_000; t++) {
    if (Math.trunc((pushed * 1000) / sr) <= t) { assert.equal(r.push(pkt(), pts), 0); pts += Math.trunc((1024 * 1_000_000) / sr); pushed += 1024; }
    if (t % 5 === 0) r.pull(chunk, t);
  }
  assert.ok(r.playing);
  assert.equal(r.droppedFrames, 0);
  assert.equal(r.underruns, 0);
  assert.equal(r.driftFrames, 0);
  assert.ok(r.levelMs >= 40 && r.levelMs <= 90, `level ${r.levelMs}`);
});

test("regulator: 목표까지 조용함, 찬 뒤 소리(처음 2ms 키움)", () => {
  const r = new AudioRegulator(60);
  const chunk = newChunk();
  r.push(pkt(), 0);
  r.pull(chunk, 0);
  assert.equal(r.playing, false);
  assert.ok(chunk.every((v) => v === 0));
  r.push(pkt(), 21_333); r.push(pkt(), 42_666);
  r.pull(chunk, 5);
  assert.ok(r.playing);
  assert.equal(chunk[0], 0);
  assert.equal(chunk[2 * 200], 1000);
});

test("regulator: 몰려 오면 목표까지 버리고 버린 ms 를 돌려준다", () => {
  const r = new AudioRegulator(60);
  let dropped = 0;
  for (let i = 0; i < 10; i++) dropped += r.push(pkt(), i * 21_333);
  assert.ok(dropped >= 140 && dropped <= 160, `dropped ${dropped}`);
  assert.equal(r.levelMs, 60);
  assert.ok(r.droppedFrames > 0);
});

test("regulator: 다 비면 underrun 하나, 목표까지 다시 차야 재생", () => {
  const r = new AudioRegulator(60);
  const chunk = newChunk();
  for (let i = 0; i < 3; i++) r.push(pkt(), i * 21_333);
  for (let i = 0; i < 12; i++) r.pull(chunk, i * 5);
  assert.equal(r.underruns, 0);
  r.pull(chunk, 60);
  assert.equal(r.underruns, 1);
  assert.equal(r.playing, false);
  assert.equal(chunk[chunk.length - 1], 0);
  r.push(pkt(), 64_000);
  r.pull(chunk, 70);
  assert.equal(r.playing, false);
});

test("regulator: 1초 평균이 목표보다 20ms 넘게 많으면 0.5% 이하로 더 꺼낸다", () => {
  const r = new AudioRegulator(60);
  const chunk = newChunk();
  for (let i = 0; i < 5; i++) r.push(pkt(1056), i * 22_000);
  let pts = 110_000;
  for (let t = 0; t < 1_500; t += 5) { r.pull(chunk, t); r.push(pkt(240), pts); pts += 5_000; }
  assert.ok(r.driftFrames > 0);
  assert.ok(r.driftFrames <= 1_500 / 5);
  assert.equal(r.droppedFrames, 0);
});

test("regulator: 평균이 목표보다 20ms 넘게 적으면 덜 꺼낸다", () => {
  const r = new AudioRegulator(100);
  const chunk = newChunk();
  for (let i = 0; i < 5; i++) r.push(pkt(1056), i * 22_000);
  r.pull(chunk, 0);
  assert.ok(r.playing);
  r.targetMs = 140;
  let pts = 110_000;
  for (let t = 0; t < 1_500; t += 5) { r.pull(chunk, t); r.push(pkt(240), pts); pts += 5_000; }
  assert.ok(r.driftFrames < 0);
});

test("regulator: dropForSync 는 쌓인 몫 안에서만", () => {
  const r = new AudioRegulator(60);
  for (let i = 0; i < 9; i++) r.push(pkt(), i * 21_333);
  const fixed = r.dropForSync(250);
  assert.ok(fixed >= 120 && fixed <= 135, `fixed ${fixed}`);
  assert.equal(r.levelMs, 60);
  assert.equal(r.dropForSync(250), 0);
});

test("regulator: 1초 평균은 목표 근처인데 순간만 높으면 버리지 않는다", () => {
  const r = new AudioRegulator(60);
  const chunk = newChunk();
  for (let i = 0; i < 3; i++) r.push(pkt(), i * 21_333);
  let pts = 64_000;
  for (let t = 0; t < 1_200; t += 5) { r.pull(chunk, t); r.push(pkt(240), pts); pts += 5_000; }
  for (let i = 0; i < 6; i++) { r.push(pkt(), pts); pts += 21_333; }
  assert.equal(r.dropForSync(260), 0);
});

test("regulator: 조용함을 끼우면 pts 도 앞당긴다(최대 500ms)", () => {
  const r = new AudioRegulator(60);
  for (let i = 0; i < 3; i++) r.push(pkt(), 1_000_000 + i * 21_333);
  const before = r.headPtsUs;
  assert.equal(r.insertForSync(300), 300);
  assert.equal(r.headPtsUs, before - 300_000);
  assert.equal(r.levelMs, 64 + 300);
  assert.equal(r.insertForSync(900), 500);
});

test("avjudge: 늘 ~196ms ±40 흔들림이면 기준이 서고 고침 0", () => {
  const j = new AvJudge();
  const rnd = new JavaRandom(1);
  let fixes = 0;
  for (let t = 0; t < 600_000; t += 100) {
    const d = 196 + rnd.nextInt(81) - 40 + (rnd.nextInt(50) === 0 ? 90 : 0);
    if (j.onSample(d, t, t, true) !== null) fixes++;
  }
  assert.equal(fixes, 0);
  assert.ok(j.baseMs! >= 186 && j.baseMs! <= 206, `base ${j.baseMs}`);
});

test("avjudge: 기준보다 +250 이 3초 이어지면 버림", () => {
  const j = new AvJudge();
  let t = 0;
  while (t < 13_000) { assert.equal(j.onSample(200, t, t, true), null); t += 100; }
  assert.equal(j.onSample(200, t, t, true), null);
  assert.equal(j.baseMs, 200);
  let fix: AvFix | null = null;
  const from = t;
  while (fix === null && t < from + 10_000) { t += 100; fix = j.onSample(450, t, t, true); }
  assert.deepEqual(fix, { kind: "drop", ms: 250 });
  assert.ok(t - from >= 3_000);
});

test("avjudge: 영상이 멈춘 동안은 조용함을 끼우지 않는다", () => {
  const j = new AvJudge();
  let t = 0;
  while (t <= 13_000) { j.onSample(190, t, t, true); t += 100; }
  const from = t;
  while (t < from + 10_000) { assert.equal(j.onSample(-1_800, t, t, false), null); t += 100; }
  let fix: AvFix | null = null;
  while (fix === null && t < from + 20_000) { fix = j.onSample(-200, t, t, true); t += 100; }
  assert.deepEqual(fix, { kind: "insert", ms: 390 });
});

test("avjudge: 안 돌아오면 3→6→12→24→30초, 돌아오면 3초", () => {
  const j = new AvJudge();
  let t = 0;
  while (t <= 13_000) { j.onSample(200, t, t, true); t += 100; }
  const fixTimes: number[] = [];
  const end = t + 120_000;
  while (t < end) { if (j.onSample(600, t, t, true) !== null) fixTimes.push(t); t += 100; }
  const gaps = fixTimes.slice(1).map((b, i) => b - fixTimes[i]!);
  assert.ok(gaps.length >= 4);
  assert.deepEqual(gaps.slice(0, 4).map((g) => Math.trunc(g / 1000) * 1000), [6_000, 12_000, 24_000, 30_000]);
  assert.equal(j.intervalMs, 30_000);
  const until = t + 5_000;
  while (t < until) { j.onSample(210, t, t, true); t += 100; }
  assert.equal(j.intervalMs, 3_000);
});

test("avsync: 200ms 넘는 빈틈 뒤 1초는 건강하지 않다", () => {
  const s = new AvSync();
  assert.equal(s.videoHealthy(0), false);
  let t = 1_000_000;
  for (let i = 0; i < 100; i++) { s.onVideoDrawn(t, t); t += 16_667; }
  assert.ok(s.videoHealthy(t));
  assert.equal(s.videoHealthy(t + 250_000), false);
  t += 500_000; s.onVideoDrawn(t, t);
  assert.equal(s.videoHealthy(t + 10_000), false);
  for (let i = 0; i < 70; i++) { t += 16_667; s.onVideoDrawn(t, t); }
  assert.ok(s.videoHealthy(t));
});

test("avsync: 멈춤 뒤 몰아 그려 따라잡는 동안은 건강하지 않다", () => {
  const s = new AvSync();
  let arrive = 1_000_000, pts = 0;
  for (let i = 0; i < 60; i++) { s.onVideoPacket(pts, arrive); s.onVideoDrawn(pts, arrive + 10_000); pts += 16_667; arrive += 16_667; }
  assert.ok(s.videoHealthy(arrive));
  let drawn = arrive + 1_300_000;
  for (let k = 1; k <= 180; k++) {
    s.onVideoDrawn(pts, drawn); pts += 16_667; drawn += 8_333;
    if (k >= 130 && k <= 150) assert.equal(s.videoHealthy(drawn), false, `t=${k}`);
  }
});

test("avsync: 흐름마다 기준을 잡아 차이를 잰다(시계가 달라도)", () => {
  const s = new AvSync();
  assert.equal(s.diffMs(0, 0), null);
  for (let i = 0; i < 50; i++) {
    s.onVideoPacket(i * 16_667, 20_000 + i * 16_667);
    s.onAudioPacket(5_000_000 + i * 21_333, 20_000 + i * 21_333);
  }
  s.onVideoDrawn(49 * 16_667, 20_000 + 49 * 16_667 + 10_000);
  const now = 2_000_000;
  const playingPts = 5_000_000 + (now - 20_000 - 80_000);
  assert.equal(s.diffMs(playingPts, now), 70);
});

// ---- SAB 고리(워커 → 워클릿) ----
import { createAudioShared, PcmReader, PcmWriter, I as SI, PCM_FRAMES, MAX_BLOCK_FRAMES } from "../src/audio/shared";

test("shared: 블록 순서·pts·넘쳐 돌기·가득 차면 버림·비우기", () => {
  const sh = createAudioShared();
  const w = new PcmWriter(sh), r = new PcmReader(sh);
  const dst = new Float32Array(MAX_BLOCK_FRAMES * 2);
  // 고리를 여러 바퀴 돈다(960 프레임씩, 300번 ≈ 2.2바퀴)
  let pts = 0, val = 0, readVal = 0;
  for (let k = 0; k < 300; k++) {
    const src = new Float32Array(960 * 2);
    for (let f = 0; f < 960; f++) { src[f * 2] = val; src[f * 2 + 1] = -val; val++; }
    assert.ok(w.write(src, 960, pts, k === 7));
    const b = r.next(dst)!;
    if (k === 7) { assert.equal(b[2], true); b[2] = false; } // 앞을 잃음 표시가 그대로 건너간다
    assert.deepEqual(b, [960, pts, false]);
    for (let f = 0; f < 960; f++) { assert.equal(dst[f * 2], readVal); assert.equal(dst[f * 2 + 1], -readVal); readVal++; }
    pts += 20_000;
  }
  assert.equal(r.next(dst), null);
  // 큰 덩어리는 나눠 넣고 pts 를 이어 준다
  assert.ok(w.write(new Float32Array(10_000 * 2), 10_000, 1_000_000));
  assert.deepEqual(r.next(dst), [MAX_BLOCK_FRAMES, 1_000_000, false]);
  assert.deepEqual(r.next(dst), [10_000 - MAX_BLOCK_FRAMES, 1_000_000 + Math.trunc((MAX_BLOCK_FRAMES * 1_000_000) / 48_000), false]);
  // 가득 차면 넣지 않고 셈한다
  const big = new Float32Array(8192 * 2);
  let ok = 0;
  while (w.write(big, 8192, 0)) ok++;
  assert.equal(ok, PCM_FRAMES / 8192);
  assert.equal(Atomics.load(w.ctl, SI.RING_DROP_FRAMES), 8192);
  assert.equal(r.drain(), PCM_FRAMES);
  assert.equal(w.queued(), 0);
  assert.equal(r.next(dst), null);
});

// ---- 들어온 pts 따르기(웹만) ----
const P = Math.trunc((1024 * 1_000_000) / sr); // 21333µs

/** 맨 앞 pts 가 "그 프레임의 들어온 pts" 와 맞는지: 꺼낸 프레임 수로 어느 덩어리 몇 번째인지 따져 비교한다. */
function pullFrames(r: AudioRegulator, frames: number, t0 = 0): void {
  const chunk = newChunk();
  for (let i = 0; i < frames / 240; i++) r.pull(chunk, t0 + i * 5);
}

test("regulator pts 따르기: 잃은 패킷 하나 → 그 길이만큼 조용함을 채우고 맨 앞 pts 가 맞다", () => {
  const r = new AudioRegulator(60);
  let pts = 1_000_000;
  for (let i = 0; i < 4; i++) { r.push(pkt(), pts); pts += P; }
  pts += P; // 하나 잃음 — WT 조립기가 다음 패킷에 "앞을 잃음" 을 붙인다
  for (let i = 0; i < 4; i++) { r.push(pkt(), pts, undefined, i === 0); pts += P; }
  assert.equal(r.filledFrames, 1023); // 21333µs → 1023 프레임(자름)
  assert.equal(r.ptsJumps, 0);
  pullFrames(r, 240 * 30); // 7200 프레임: 잃은 자리를 지나 뒤 덩어리 안
  const want = 1_000_000 + 5 * P + Math.trunc(((7200 - 5 * 1024 + 1) * 1_000_000) / sr);
  assert.ok(Math.abs(r.headPtsUs - want) < 100, `head ${r.headPtsUs} want ${want}`);
});

test("regulator pts 따르기: 200ms 넘는 뜀은 채우지 않고 닻 — 맨 앞이 닿으면 pts 를 다시 맞춘다", () => {
  const r = new AudioRegulator(60);
  let pts = 1_000_000;
  for (let i = 0; i < 4; i++) { r.push(pkt(), pts); pts += P; }
  pts += 2_160_000; // 시작 2.2초 뜀
  for (let i = 0; i < 4; i++) { r.push(pkt(), pts); pts += P; }
  assert.equal(r.filledFrames, 0);
  assert.equal(r.ptsJumps, 1);
  assert.equal(r.lastJumpUs, 2_160_000);
  assert.equal(r.levelFrames, 8 * 1024);
  pullFrames(r, 240 * 20); // 4800 프레임 = 뜀 자리(4096) 지나 704
  const want = 1_000_000 + 4 * P + 2_160_000 + Math.trunc((704 * 1_000_000) / sr);
  assert.ok(Math.abs(r.headPtsUs - want) < 100, `head ${r.headPtsUs} want ${want}`);
});

test("regulator pts 따르기: 거꾸로 뜀은 닻, 10ms 아래 흔들림은 그대로", () => {
  const r = new AudioRegulator(60);
  r.push(pkt(), 1_000_000);
  r.push(pkt(), 1_000_000 + P + 5_000); // 5ms 흔들림
  assert.equal(r.filledFrames, 0); assert.equal(r.ptsJumps, 0);
  r.push(pkt(), 500_000); // 거꾸로
  assert.equal(r.ptsJumps, 1);
  assert.ok(r.lastJumpUs < 0);
  assert.equal(r.levelFrames, 3 * 1024);
});

test("regulator pts 따르기: 닻이 있을 때 조용함을 끼우거나 버려도 맞는다, 비면 닻을 버린다", () => {
  const r = new AudioRegulator(60);
  let pts = 1_000_000;
  for (let i = 0; i < 4; i++) { r.push(pkt(), pts); pts += P; }
  pts += 1_000_000;
  const jumpPts = pts;
  for (let i = 0; i < 4; i++) { r.push(pkt(), pts); pts += P; }
  assert.equal(r.insertForSync(100), 100); // 4800 프레임 앞에
  pullFrames(r, 240 * 40); // 9600 = 4800 끼움 + 4096 + 704
  const want = jumpPts + Math.trunc((704 * 1_000_000) / sr);
  assert.ok(Math.abs(r.headPtsUs - want) < 100, `head ${r.headPtsUs} want ${want}`);
  // 다 비운 뒤 새 pts 로 다시 시작
  r.flush();
  r.push(pkt(), 9_000_000);
  assert.equal(r.headPtsUs, 9_000_000);
});

// 맥 모의(60초, 1024 프레임): 목표 60·잃음 1/50 underrun 19 → 0, 1/20 70 → 0. 목표 40 은 잃음 하나가 42ms 빈틈이라 1/50 57 → 3.
test("regulator pts 따르기: 따로 떨어진 잃음(50개에 하나)을 채우면 줄이 목표 근처에 머물고 underrun 이 없다", () => {
  const r = new AudioRegulator(60);
  const chunk = newChunk();
  let pts = 0, pushed = 0, seq = 0;
  let minLevel = Infinity;
  for (let t = 0; t < 20_000; t++) {
    if (Math.trunc((pushed * 1000) / sr) <= t) {
      if (seq % 50 !== 25) r.push(pkt(), pts, undefined, seq % 50 === 26);
      pts += P; pushed += 1024; seq++;
    }
    if (t % 5 === 0) { r.pull(chunk, t); if (t > 2_000) minLevel = Math.min(minLevel, r.levelMs); }
  }
  assert.equal(r.underruns, 0);
  assert.ok(r.filledFrames >= 18 * 1023, `fill ${r.filledFrames}`);
  assert.ok(r.levelMs >= 20 && r.levelMs <= 90, `level ${r.levelMs}`);
});

// ---- 소리 크기(앱과 같은 규칙) ----
import { clampVolume, volumeDb, volumeGain, VOLUME_DEFAULT } from "../src/audio/volume";

test("volume: 0~100% 5 단위, 틀린 저장값은 기본 100", () => {
  assert.equal(VOLUME_DEFAULT, 100);
  assert.equal(clampVolume(undefined), 100);
  assert.equal(clampVolume("abc"), 100);
  assert.equal(clampVolume("70"), 70);
  assert.equal(clampVolume(72), 70);
  assert.equal(clampVolume(73), 75);
  assert.equal(clampVolume(-5), 0);
  assert.equal(clampVolume(150), 100);
});

test("volume: dB 곡선 — 100% 0dB, 50% −20dB, 10% −36dB, 0% 소리 없음, 줄곧 커진다", () => {
  assert.equal(volumeGain(100), 1);
  assert.equal(volumeDb(50), -20);
  assert.ok(Math.abs(volumeGain(50) - 0.1) < 1e-9);
  assert.equal(volumeDb(10), -36);
  assert.equal(volumeGain(0), 0);
  assert.equal(volumeDb(0), -Infinity);
  let prev = -1;
  for (let p = 0; p <= 100; p += 5) { const g = volumeGain(p); assert.ok(g > prev, `p=${p}`); assert.ok(g <= 1); prev = g; }
});

test("regulator: 잃음 알림 없는 pts 흔들림(raw ±1 덩어리)은 채우지 않고 닻 — 줄이 자라지 않는다", () => {
  // 실제 raw 세션에서 +21ms 뒤 −21ms 가 이어져 채움 65ms·버퍼 78→130ms 였다.
  const r = new AudioRegulator(60);
  let pts = 1_000_000;
  for (let i = 0; i < 4; i++) { r.push(pkt(), pts); pts += P; }
  const before = r.levelFrames;
  r.push(pkt(), pts + P); // +21ms 늦게 찍힌 pts(잃음 없음)
  r.push(pkt(), pts + P); // 다음은 제자리(−21ms)
  assert.equal(r.filledFrames, 0);
  assert.equal(r.ptsJumps, 2);
  assert.equal(r.levelFrames, before + 2 * 1024); // 들어온 소리만큼만
});
