import { test } from "node:test";
import assert from "node:assert/strict";
import { CHANNEL } from "../src/proto";

// 붙든 프레임의 수명: 워커 전체를 가짜 브라우저 API(WebSocket·VideoDecoder·OffscreenCanvas) 위에서 돌린다.
// VideoFrame 은 놓지 않으면 디코더가 막히고(내놓을 수 있는 수가 정해져 있다), 두 번 놓거나 놓은 뒤 그리면 안 된다.
let clock = 0;
let timers: { at: number; id: number; cb: () => void }[] = [];
let ids = 0;

class Frame {
  closed = 0;
  displayWidth = 64; displayHeight = 32;
  constructor(readonly timestamp: number) { frames.push(this); }
  close(): void { this.closed++; }
}
let frames: Frame[] = [];
let drawn: number[] = [];

class Decoder {
  static last: Decoder;
  static isConfigSupported = async () => ({ supported: true });
  state = "unconfigured"; decodeQueueSize = 0; throwNext = false;
  constructor(readonly cb: { output: (f: Frame) => void; error: (e: Error) => void }) { Decoder.last = this; }
  configure(): void { this.state = "configured"; }
  close(): void { this.state = "closed"; }
  decode(c: { timestamp: number }): void {
    if (this.throwNext) throw new Error("decode");
    this.cb.output(new Frame(c.timestamp));
  }
}
class Socket {
  static last: Socket;
  onopen: (() => void) | null = null; onmessage: ((e: { data: ArrayBuffer }) => void) | null = null; onclose: unknown = null; onerror: unknown = null;
  constructor() { Socket.last = this; }
  send(): void {} close(): void {}
}
const g = globalThis as unknown as Record<string, unknown>;
const self_: Record<string, unknown> = { postMessage: () => {}, addEventListener: () => {} };
Object.assign(g, {
  self: self_, WebSocket: Socket, VideoDecoder: Decoder,
  EncodedVideoChunk: class { timestamp: number; constructor(o: { timestamp: number }) { this.timestamp = o.timestamp; } },
  setTimeout: (cb: () => void, ms = 0) => { timers.push({ at: clock + ms, id: ++ids, cb }); return ids; },
  clearTimeout: (id: number) => { timers = timers.filter((t) => t.id !== id); },
  setInterval: () => 0,
});
Object.defineProperty(performance, "now", { value: () => clock });

function advance(ms: number): void {
  const end = clock + ms;
  for (;;) {
    const t = timers.filter((x) => x.at <= end).sort((a, b) => a.at - b.at || a.id - b.id)[0];
    if (!t) break;
    timers = timers.filter((x) => x !== t);
    clock = Math.max(clock, t.at);
    t.cb();
  }
  clock = end;
}
const send = (m: unknown): void => (self_.onmessage as (e: { data: unknown }) => void)({ data: m });

function media(head: (v: DataView) => void, body: number[]): void {
  const b = new Uint8Array(13 + body.length);
  b[0] = CHANNEL.VIDEO; head(new DataView(b.buffer, 1, 12)); b.set(body, 13);
  Socket.last.onmessage!({ data: b.buffer });
}
/** 세션 머리(새 영상): scrcpy 5 의 12바이트 머리(맨 위 비트 = 세션, 너비, 높이). */
const session = (w = 64, h = 32): void => media((v) => { v.setUint32(0, 0x80000000); v.setUint32(4, w); v.setUint32(8, h); }, []);
const SPS = [0, 0, 0, 1, 0x67, 0x42, 0xc0, 0x1f, 0, 0, 0, 1, 0x68, 1], IDR = [0, 0, 0, 1, 0x65, 1], P = [0, 0, 0, 1, 0x41, 1];
function frame(ptsUs: number, key: boolean): void {
  const body = key ? [...SPS, ...IDR] : P;
  media((v) => { v.setBigUint64(0, BigInt(ptsUs) | (key ? 1n << 61n : 0n)); v.setUint32(8, body.length); }, body);
}
/** 멈춘 화면의 GOP: 3ms 마다 하나씩 n 장. */
function gop(n: number, base: number): void { for (let i = 0; i < n; i++) { frame(base + i * 16_667, i === 0); advance(3); } }

async function start(): Promise<void> {
  await import("../src/worker");
  timers = []; frames = []; drawn = [];
  const ctx = { drawImage: (f: Frame) => { assert.equal(f.closed, 0, "놓은 프레임을 그림"); drawn.push(f.timestamp); } };
  send({ t: "init", canvas: { width: 0, height: 0, getContext: () => ctx }, url: "ws://test", drawNow: true, hw: "no-preference", lowLatency: true });
  send({ t: "attach", session: 1, token: 1, resync: true });
  Socket.last.onopen!();
  session();
}
const open = (): number[] => frames.filter((f) => f.closed === 0).map((f) => f.timestamp);
/** 끝: 모든 프레임을 꼭 한 번 놓았고, 남은 타이머가 없다. */
function finish(): void {
  send({ t: "detach" });
  advance(500);
  assert.ok(frames.length > 0);
  assert.deepEqual(frames.map((f) => f.closed), frames.map(() => 1));
  assert.equal(timers.length, 0);
}

test("worker: 멈춘 화면이면 붙든 마지막 프레임을 한 번 그린다", async () => {
  await start();
  gop(10, 0);
  assert.deepEqual(drawn, [0]);
  assert.deepEqual(open(), [150_003]); // 마지막 하나만
  advance(120);
  assert.deepEqual(drawn, [0, 150_003]);
  advance(3_000);
  assert.equal(drawn.length, 2);
  finish();
});

test("worker: 실시간에 닿은 프레임을 그리면 붙든 것을 놓는다", async () => {
  await start();
  gop(3, 0);
  for (let t = 40; drawn.length < 2; t += 40) { assert.ok(t < 1_000); frame(33_334 + t * 1000, false); advance(40); }
  assert.deepEqual(open(), []);
  finish();
});

test("worker: 새 영상이 오면 앞 영상의 붙든 프레임을 그리지 않고 놓는다", async () => {
  await start();
  gop(5, 0);
  session();
  assert.deepEqual(open(), []);
  gop(3, 9_000_000);
  advance(120);
  assert.deepEqual(drawn, [0, 9_000_000, 9_033_334]);
  finish();
});

test("worker: 크기가 바뀐 새 영상에서도 놓는다", async () => {
  await start();
  gop(5, 0);
  session(32, 64);
  assert.deepEqual(open(), []);
  advance(200);
  assert.deepEqual(drawn, [0]);
  finish();
});

test("worker: 디코더가 죽거나 decode 가 던지면 붙든 프레임을 놓는다", async () => {
  await start();
  gop(5, 0);
  Decoder.last.cb.error(new Error("lost"));
  assert.deepEqual(open(), []);
  advance(200);
  assert.deepEqual(drawn, [0]);
  finish();

  await start();
  gop(5, 0);
  Decoder.last.throwNext = true;
  frame(5 * 16_667, false);
  assert.deepEqual(open(), []);
  advance(200);
  assert.deepEqual(drawn, [0]);
  finish();
});

test("worker: 붙든 채 닫거나 다시 붙으면 놓는다", async () => {
  await start();
  gop(5, 0);
  finish();
  assert.deepEqual(drawn, [0]);

  await start();
  gop(5, 0);
  send({ t: "attach", session: 2, token: 2, resync: true });
  assert.deepEqual(open(), []);
  advance(200);
  assert.deepEqual(drawn, [0]);
  finish();
});
