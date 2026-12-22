// 앱 android/app/src/test/.../audio/JitterReplay.kt 를 그대로 옮겼다. 기기에서 남긴 Stats 의 aud_gap_max_ms 줄을 도착 시각으로 되살려
// 재생 배선(5ms 마다 pull, 250ms 마다 UnderrunJudge·TargetController)에 흘린다.
import { AudioRegulator } from "../src/audio/regulator";
import { GapWindow, TargetController, UnderrunJudge, quantileOfInts, type TargetChange } from "../src/audio/tuning";
import { JavaRandom } from "./javarandom";

export const PKT_FRAMES = 1024;
export const SR = 48_000;
export const PKT_MS = (PKT_FRAMES * 1000.0) / SR;
export const WINDOW_MS = 5_000;
export const SPIKE_FROM_MS = 45;
export const LTE_JITTER_MS = 11.0;
export const WIFI_JITTER_MS = 7.0;

export interface ReplayResult {
  targetChanges: number;
  ups: number;
  downs: number;
  underruns: number;
  meanTargetMs: number;
  peakTargetMs: number;
  meanLevelMs: number;
  gapP95Ms: number;
  gapMaxMs: number;
  driftMs: number;
  endTargetMs: number;
  tailMeanTargetMs: number;
  changes: [number, TargetChange][];
}

/** 창마다 gap_max 줄로 도착 시각(ms)을 만든다. */
export function arrivals(gapMax: readonly number[], jitterMs: number, seed: number): Float64Array {
  const rnd = new JavaRandom(seed);
  const totalMs = gapMax.length * WINDOW_MS;
  const n = Math.trunc(totalMs / PKT_MS);
  const spikeAt = new Float64Array(gapMax.length).fill(-1);
  for (let w = 0; w < gapMax.length; w++) {
    if (gapMax[w]! >= SPIKE_FROM_MS) spikeAt[w] = w * WINDOW_MS + 200 + rnd.nextDouble() * (WINDOW_MS - 400);
  }
  const out = new Float64Array(n);
  let prev = 0;
  let spikeEnd = -1;
  let w = 0;
  for (let i = 0; i < n; i++) {
    const sent = i * PKT_MS;
    while (w < gapMax.length && spikeAt[w]! >= 0 && spikeAt[w]! <= sent) { spikeEnd = Math.max(spikeEnd, prev + gapMax[w]!); w++; }
    while (w < gapMax.length && spikeAt[w]! < 0 && (w + 1) * WINDOW_MS <= sent) w++;
    let a = sent + rnd.nextDouble() * jitterMs;
    if (spikeEnd > a) a = spikeEnd;
    if (a < prev) a = prev;
    out[i] = a;
    prev = a;
  }
  return out;
}

export function run(arrivalsMs: Float64Array, initialTargetMs: number, ctl = new TargetController(initialTargetMs), tailFromMs = 0): ReplayResult {
  const reg = new AudioRegulator(ctl.targetMs);
  const gaps = new GapWindow();
  const judge = new UnderrunJudge();
  const pkt = new Float32Array(PKT_FRAMES * 2).fill(1000);
  const chunk = new Float32Array(240 * 2);
  const changes: [number, TargetChange][] = [];
  const allGaps: number[] = [];
  let i = 0;
  let pts = 0;
  let lastArrivalUs = 0;
  let lastTick = 0;
  let lastUnderruns = 0;
  let targetSum = 0, tailSum = 0, tailN = 0, levelSum = 0, samples = 0;
  let peak = ctl.targetMs;
  const endMs = Math.trunc(arrivalsMs[arrivalsMs.length - 1]!);
  let now = 0;
  const onTarget = (c: TargetChange) => { reg.targetMs = c.toMs; changes.push([now, c]); peak = Math.max(peak, c.toMs); };
  while (now <= endMs) {
    while (i < arrivalsMs.length && arrivalsMs[i]! <= now) {
      const arrivalUs = Math.trunc(arrivalsMs[i]! * 1000);
      if (lastArrivalUs > 0) {
        const gap = Math.trunc((arrivalUs - lastArrivalUs) / 1000);
        gaps.add(Math.trunc(arrivalUs / 1000), gap);
        allGaps.push(gap);
      }
      lastArrivalUs = arrivalUs;
      reg.push(pkt, pts);
      pts += Math.trunc((PKT_FRAMES * 1_000_000) / SR);
      i++;
    }
    if (now - lastTick >= 250) {
      const prevTick = lastTick;
      lastTick = now;
      const j = judge.poll(now, gaps.lastAt(), (s) => gaps.maxSince(s));
      if (j) { const c = ctl.onUnderrun(j[0], j[1]); if (c) onTarget(c); }
      const c = ctl.tick(now, gaps.p95(), gaps.maxSince(prevTick));
      if (c) onTarget(c);
    }
    reg.pull(chunk, now);
    const u = reg.underruns;
    if (u !== lastUnderruns) { lastUnderruns = u; judge.onUnderrun(now); }
    targetSum += reg.targetMs; levelSum += reg.levelMs; samples++;
    if (now >= tailFromMs) { tailSum += reg.targetMs; tailN++; }
    now += 5;
  }
  let gapMax = -1;
  for (const g of allGaps) if (g > gapMax) gapMax = g;
  return {
    targetChanges: changes.length,
    ups: changes.filter(([, c]) => c.toMs > c.fromMs).length,
    downs: changes.filter(([, c]) => c.toMs < c.fromMs).length,
    underruns: reg.underruns,
    meanTargetMs: targetSum / samples,
    peakTargetMs: peak,
    meanLevelMs: levelSum / samples,
    gapP95Ms: quantileOfInts(allGaps, 95) ?? -1,
    gapMaxMs: gapMax,
    driftMs: Math.trunc((reg.driftFrames * 1000) / SR),
    endTargetMs: reg.targetMs,
    tailMeanTargetMs: tailN > 0 ? tailSum / tailN : NaN,
    changes,
  };
}

const parse = (s: string) => s.split(",").map((x) => parseInt(x.trim(), 10));

/** LTE(udp) 의 5초 창 최대 빈틈: 100ms 남짓한 빈틈이 1~2분마다 온다. */
export const LTE_A = parse(
  "31,35,56,122,36,39,35,35,100,42,35,36,39,47,47,37,40,34,35,35,107,34,38,31,35,33,33,35,34,39,116,35,34,108,40,105,35,104,33,96," +
  "99,119,39,40,36,51,47,37,41,96,38,36,38,35,32,34,37,36,33,31,36,34,87,47,33,35,112,38,39,103,36,103,110,35,32,33,32,103,35,38," +
  "57,34,36,32,39,38,32,32,42,34,36,31,36,31,32,36,33,114,32,32,35,33,32,31,30,32,31,38,35,31,33,31,28,31,34,33,29,28,106,31," +
  "33,34,33,37,30,31,31,55,33,36,36,36,32,35,34,35,38,45,43,41,110,37,32,105,35,34,35,35,55,36,38,36,42,40,36,35,104,39,123,40," +
  "101,104,111,37,38,36,44,46,104,35,38,99,84,40",
);

/** 또 다른 LTE(udp): 빈틈이 더 잦고, 어떤 목표로도 못 덮는 멈춤(312)이 하나 있다. */
export const LTE_B = parse(
  "33,94,35,35,79,41,32,134,38,48,114,49,91,84,38,122,104,122,113,119,40,115,38,41,37,36,37,47,36,42,104,97,33,37,34,39,112,35,71,36," +
  "75,122,34,36,38,36,36,34,100,34,106,43,91,37,37,312,42,102,34,116,35,38,114,37,36,40,92,107,36,31,108,31,50,36,37,32,48,35,31,31," +
  "34,31,109,34,35,31,31,43,34,102,32,36,33,33,34,31,34,34,34,34,109,43,33,27,103,102,34,30,37,36,32,34,110,35,35,31,33,34,36,34," +
  "35,116,34,55,106,37,35,34,32,37,32,37,38,38,37,36,68,34,35,31,41,38,40,41,33,33,31,34,38,34,38,33,34,35,102,41,90,36,36,40," +
  "46,110,33,108,38,38,104,96,38,36,36,35,108,45,46,126,36,38,36,49,35,41,36,42,36,35,39,44,37,39,40,37,112,120,106,38,109",
);

/** Wi-Fi(udp): 빈틈이 작아 underrun 이 없다. */
export const WIFI_A = parse(
  "31,33,29,29,31,30,29,32,37,32,30,33,34,34,32,35,36,28,31,32,34,31,31,35,35,32,33,32,34,34,38,35,39,31,37,33,33,29,36,31," +
  "32,37,39,35,30,34,37,29,34,38,32,35,29,34,30,29,35,32,31,36,31,34,31,30,31,33,39,33,29,36,30,29,29,34,28,31,29,32,33,31," +
  "35,29,52,29,28,34,35,34,30,31,29,32,30,33,31,36,33,28,33,34,31,37,36,34,34,30,32,33,34,40,32,31,31,31,34,30,39,34,29,31," +
  "29,31,40,37,37,37,36,30,44,31,35,38,37,38,36,31,39,30,38,31,33,38,31,29,34,35,33,33,35,34,34,37,32,36,32,30,34,32,30,33," +
  "32,31,31,36,32,39,33,33,31,32,37,29,31,35,36,35,30,32,31,31,34,28,30,31,30,31,32,33,31,35,36,31,32,35,33,32,29,30,30,42," +
  "46,37,30,40,31,31,34,34,32,33,42",
);
