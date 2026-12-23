import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { ReedSolomon } from "../src/wt/rs";
import { FrameAssembler, AudioAssembler, nackDgram, udpLine, FLAG_KEY, FLAG_RESENT, U } from "../src/wt/assembler";
import { parseMedia } from "../src/proto";

// 실행 위치는 web/. 중계기가 만든 규약 예시(protocol/vectors.json): 프레임 샤드·소리 조각·NACK.
const vectors = JSON.parse(readFileSync("../protocol/vectors.json", "utf8"));
const unhex = (s: string) => new Uint8Array(Buffer.from(s, "hex"));
const hex = (b: Uint8Array) => Buffer.from(b).toString("hex");
const sha = (b: Uint8Array) => createHash("sha256").update(b).digest("hex");

/** 중계기 testutil.PatternData 와 같다. */
function pattern(n: number): Uint8Array {
  const d = new Uint8Array(n);
  for (let i = 0; i < n; i++) d[i] = (i * 131 + n) % 251;
  return d;
}

const parityFor = (data: number) => Math.max(1, Math.ceil(data * 0.2));

/** 중계기 proto.ShardFrameMax 를 옮긴 것(시험용 보내는 쪽). */
function shardFrame(session: number, frame: number, head: bigint, frameLen: number, data: Uint8Array, flags: number, shardMax = 1200): Uint8Array[] {
  const hdr = (block: number, blocks: number, shard: number, nd: number, np: number, size: number, payload: Uint8Array) => {
    const b = new Uint8Array(32 + payload.length);
    const v = new DataView(b.buffer);
    b[0] = 1; b[1] = U.VIDEO; v.setUint16(2, flags); v.setUint32(4, session); v.setUint32(8, frame);
    b[12] = block; b[13] = blocks; b[14] = shard; b[15] = nd; b[16] = np; v.setUint16(18, size); v.setUint32(20, frameLen); v.setBigUint64(24, head);
    b.set(payload, 32);
    return b;
  };
  if (data.length === 0) return [hdr(0, 1, 0, 0, 0, 0, new Uint8Array(0))];
  const blockBytes = shardMax * 200;
  const blocks = Math.ceil(data.length / blockBytes);
  const out: Uint8Array[] = [];
  for (let bi = 0; bi < blocks; bi++) {
    const part = data.subarray(bi * blockBytes, Math.min(data.length, (bi + 1) * blockBytes));
    const nd = Math.ceil(part.length / shardMax), size = Math.ceil(part.length / nd), np = parityFor(nd);
    const shards: Uint8Array[] = [];
    for (let i = 0; i < nd + np; i++) {
      const s = new Uint8Array(size);
      if (i < nd) s.set(part.subarray(i * size, Math.min(part.length, (i + 1) * size)));
      shards.push(s);
    }
    ReedSolomon.of(nd, np).encode(shards);
    shards.forEach((s, i) => out.push(hdr(bi, blocks, i, nd, np, size, s)));
  }
  return out;
}

test("RS·샤드 자르기가 중계기와 바이트까지 같다(vectors.json frames)", () => {
  for (const f of vectors.frames) {
    const head = BigInt("0x" + f.head);
    const frameLen = f.name === "session_meta" ? 720 : f.len;
    const mine = shardFrame(f.session, f.frame, head, frameLen, pattern(f.len), f.flags);
    if (f.packets) assert.deepEqual(mine.map(hex), f.packets, f.name);
    else assert.deepEqual(mine.map(sha), f.sha256, f.name);
  }
});

test("RS 되살리기: 패리티 수만큼 아무거나 잃어도", () => {
  for (const [nd, np] of [[1, 1], [4, 1], [11, 3], [109, 22], [200, 40]] as const) {
    const size = 97;
    const shards = Array.from({ length: nd + np }, (_, i) => (i < nd ? pattern(size + i).subarray(0, size) : new Uint8Array(size)));
    const rs = ReedSolomon.of(nd, np);
    rs.encode(shards);
    for (const start of [0, Math.floor(nd / 2), nd + np - np]) {
      const got: (Uint8Array | null)[] = shards.map((s) => s.slice());
      for (let k = 0; k < np; k++) got[(start + k) % (nd + np)] = null;
      rs.reconstructData(got, size);
      for (let i = 0; i < nd; i++) assert.deepEqual(got[i], shards[i], `${nd}+${np} lost@${start} shard ${i}`);
    }
  }
});

test("NACK 데이터그램이 중계기와 같다", () => {
  assert.equal(hex(nackDgram(0x11223345, 42, 0, [1, 4])), vectors.nack);
});

/** 조립기 + 받은 메시지·NACK 모으기. */
function rig() {
  const out: ReturnType<typeof parseMedia>[] = [];
  const nacks: [number, number, number[]][] = [];
  const losses: number[] = [];
  const a = new FrameAssembler((f, b, s) => nacks.push([f, b, s]), (m) => out.push(parseMedia(m)));
  a.onLoss = (pts) => losses.push(pts);
  return { a, out, nacks, losses };
}

const IDR = (n: number) => { const d = pattern(n); d.set([0, 0, 0, 1, 0x65], 0); return d; };
const P = (n: number) => { const d = pattern(n); d.set([0, 0, 0, 1, 0x41], 0); return d; };

test("조립: 차례대로 내고, 데이터 샤드 하나 잃으면 FEC(shardMax 1100, 두 블록 포함)", () => {
  const { a, out, nacks } = rig();
  const big = IDR(220_001); // 1100 × 200 = 220000 → 두 블록
  const f1 = shardFrame(7, 1, 16667n, big.length, big, FLAG_KEY, 1100);
  const f2 = shardFrame(7, 2, 33334n, 1500, P(1500), 0, 1100);
  f1.splice(3, 1); // 블록 0 데이터 샤드 하나
  for (const b of [...f1, ...f2]) a.onPacket(b, 0);
  assert.equal(out.length, 2);
  assert.deepEqual(out[0]!.data, big);
  assert.deepEqual(out[1]!.data, P(1500));
  assert.equal(nacks.length, 0);
  assert.match(udpLine(a.window(1000)), /fec_recovered_n=1 nack_n=0 nack_recovered_n=0 frame_drop_incomplete_n=0/);
});

test("조립: 패리티보다 많이 잃으면 증거 뒤 10ms 에 NACK, 다시 보낸 것으로 채움", () => {
  const { a, out, nacks } = rig();
  const f1 = shardFrame(7, 1, 16667n, 13000, IDR(13000), FLAG_KEY);
  const lost = [f1[2]!, f1[5]!, f1[6]!, f1[8]!]; // 데이터 11 + 패리티 3 → 넷을 잃음
  for (const b of f1) if (!lost.includes(b)) a.onPacket(b, 0); // 샤드 번호 건너뜀 = 증거(뒤 프레임이 완성되면 기다리지 않고 곧바로 NACK)
  a.tick(5);
  assert.equal(nacks.length, 0, "순서 바뀜 여유 10ms 전");
  a.tick(12);
  assert.deepEqual(nacks, [[1, 0, [2, 5, 6, 8]]]);
  const re = lost[0]!.slice();
  new DataView(re.buffer).setUint16(2, FLAG_KEY | FLAG_RESENT);
  a.onPacket(re, 20);
  assert.equal(out.length, 1);
  assert.deepEqual(out[0]!.data, IDR(13000));
  assert.match(udpLine(a.window(1000)), /nack_n=1 nack_recovered_n=1/);
});

test("조립: 지연 급등(증거 없음)에는 NACK 하지 않고, 150ms 못 채우면 버린 뒤 키프레임까지 멈춤", () => {
  const { a, out, nacks } = rig();
  const f1 = shardFrame(7, 1, 16667n, 13000, IDR(13000), FLAG_KEY);
  a.onPacket(f1[0]!, 0);
  a.tick(500);
  assert.equal(nacks.length, 0, "뒤 프레임도 건너뜀도 없다");
  for (const b of f1.slice(1)) a.onPacket(b, 510);
  assert.equal(out.length, 1);
  // 프레임 2 를 거의 다 잃음 → NACK → 못 채움 → 버림. 3(P)은 건너뛰고 4(IDR)부터.
  const f2 = shardFrame(7, 2, 33334n, 5000, P(5000), 0);
  a.onPacket(f2[0]!, 600);
  for (const b of shardFrame(7, 3, 50001n, 900, P(900), 0)) a.onPacket(b, 601);
  a.tick(612);
  assert.equal(nacks.length, 1);
  a.tick(672);
  assert.equal(nacks.length, 2, "60ms 뒤 한 번 더");
  a.tick(763);
  assert.equal(out.length, 1, "버렸고 3 은 키가 아니라 건너뜀");
  for (const b of shardFrame(7, 4, 66668n, 6000, IDR(6000), 0)) a.onPacket(b, 800);
  assert.equal(out.length, 2);
  assert.deepEqual(out[1]!.data, IDR(6000));
  assert.match(udpLine(a.window(1000)), /frame_drop_incomplete_n=1 frozen_loss_ms=\d+/);
});

// 앱 FrameAssemblerTest.lossCallbackOncePerFreezeWithLatestPts 와 같은 차례에, 1초 창이 바뀌는 것과 설정·세션 머리를 더함
test("조립: 처음 버린 때 한 번 onLoss(머리를 본 가장 늦은 pts), 언 동안은 다시 부르지 않고 키로 풀린 뒤 또 잃으면 한 번 더", () => {
  const { a, out, losses } = rig();
  const put = (n: number, d: Uint8Array, flags: number, t: number, head = BigInt(n) * 16667n) => { for (const b of shardFrame(7, n, head, d.length, d, flags)) a.onPacket(b, t); };
  put(1, IDR(1000), FLAG_KEY, 0);
  put(3, P(300), 0, 10); put(4, P(300), 0, 20); // 2 는 사라짐
  a.tick(30); a.tick(100);
  assert.deepEqual(losses, [], "NACK 으로 채울 때까지 기다린다");
  a.tick(250);
  assert.deepEqual(losses, [4 * 16667]);
  put(6, P(300), 0, 300); a.tick(400); a.window(1000); a.tick(1500); // 5 도 사라짐, 그 사이 1초 창이 바뀜
  assert.equal(losses.length, 1);
  assert.equal(out.length, 1, "언 동안 키 아닌 것은 내지 않는다(그래서 워커의 maxRecvPts 만으로 목표를 세우면 이르다)");
  put(7, IDR(800), FLAG_KEY, 1600);
  put(9, P(300), 0, 1610); a.tick(1620); a.tick(1900);
  assert.deepEqual(losses, [4 * 16667, 9 * 16667]);
  // 다시 온 옛 GOP(이른 pts)는 목표를 낮추지 않고, 설정(CONFIG 비트)은 세지 않는다. 새 영상(세션 머리)이면 처음부터
  put(10, P(20), 0, 1910, 1n << 62n); put(11, IDR(800), FLAG_KEY, 1920, 7n * 16667n);
  put(13, P(300), 0, 1930, 8n * 16667n); a.tick(1940); a.tick(2200);
  assert.equal(losses[2], 9 * 16667);
  put(14, new Uint8Array(0), 0, 2210, (1n << 63n) | 1536n); put(15, IDR(800), FLAG_KEY, 2220, 0n);
  put(17, P(300), 0, 2230, 33334n); a.tick(2240); a.tick(2500);
  assert.deepEqual(losses.slice(3), [33334]);
});

test("조립: 한 샤드도 안 온 프레임은 통째로 NACK(블록 0, 빈 목록), 세션 메타는 머리만", () => {
  const { a, out, nacks } = rig();
  for (const b of shardFrame(7, 1, (1n << 63n) | 1536n, 720, new Uint8Array(0), 0)) a.onPacket(b, 0);
  assert.equal(out.length, 1);
  assert.equal(out[0]!.packet.kind, "session");
  for (const b of shardFrame(7, 3, 50001n, 900, P(900), 0)) a.onPacket(b, 1);
  a.tick(2);
  assert.deepEqual(nacks, [[2, 0, []]]);
});

test("소리: AUDIO 중복 버림·prev 로 메움, 코덱 메시지 먼저", () => {
  const msgs: Uint8Array[] = [];
  const s = new AudioAssembler((m) => msgs.push(m));
  const pkt = (seq: number, data: number[], prev: number[] = [], flags = 0) => {
    const b = new Uint8Array(36 + data.length + prev.length);
    const v = new DataView(b.buffer);
    b[0] = 1; b[1] = U.AUDIO; v.setUint16(2, flags); v.setUint32(4, 7); v.setUint32(8, seq); v.setUint32(12, 0x6f707573);
    v.setBigUint64(16, BigInt(seq * 10000)); v.setUint16(24, data.length); v.setUint16(26, prev.length); v.setBigUint64(28, BigInt((seq - 1) * 10000));
    b.set(data, 36); b.set(prev, 36 + data.length);
    return b;
  };
  s.onAudio(pkt(1, [1]));
  s.onAudio(pkt(1, [1]));
  s.onAudio(pkt(3, [3], [2])); // 2 를 잃음 → prev 로
  const parsed = msgs.map((m) => parseMedia(m));
  assert.equal(parsed[0]!.channel, 2);
  assert.deepEqual(parsed.slice(1).map((p) => [...p.data]), [[1], [2], [3]]);
  assert.equal(s.recovered, 1);
  assert.equal(s.lost, 0);
});

test("소리 조각(vectors.json audio_raw): 하나 잃어도 바로 되살림", () => {
  const msgs: Uint8Array[] = [];
  const s = new AudioAssembler((m) => msgs.push(m));
  const pieces = (vectors.audio_raw as string[]).map(unhex);
  pieces.splice(1, 1);
  for (const p of pieces) s.onPiece(p);
  const parsed = msgs.map((m) => parseMedia(m));
  assert.equal(parsed[0]!.channel, 2);
  assert.equal(parsed.length, 2);
  assert.deepEqual(parsed[1]!.data, pattern(3840));
  assert.equal(s.recovered, 1);
});

test("소리: 되살리지 못한 잃음 뒤 패킷만 '앞을 잃음'(takeLoss), prev 로 메운 것은 아님", () => {
  const seen: boolean[] = [];
  let s!: AudioAssembler;
  s = new AudioAssembler((m) => { if (parseMedia(m).channel === 1) seen.push(s.takeLoss()); });
  const pkt = (seq: number, prev: boolean) => {
    const data = [seq], pv = prev ? [seq - 1] : [];
    const b = new Uint8Array(36 + data.length + pv.length);
    const v = new DataView(b.buffer);
    b[0] = 1; b[1] = U.AUDIO; v.setUint32(4, 7); v.setUint32(8, seq); v.setUint32(12, 0x6f707573);
    v.setBigUint64(16, BigInt(seq * 10000)); v.setUint16(24, data.length); v.setUint16(26, pv.length); v.setBigUint64(28, BigInt((seq - 1) * 10000));
    b.set(data, 36); b.set(pv, 37);
    return b;
  };
  s.onAudio(pkt(1, true));
  s.onAudio(pkt(3, true)); // 2 잃음 → prev 로 되살림: 앞을 잃지 않음
  s.onAudio(pkt(6, true)); // 4 잃음(되살리지 못함), 5 는 prev 로 → 5 를 낼 때 앞을 잃음, 6 은 아님
  s.onAudio(pkt(9, false)); // 7·8 잃음, prev 없음 → 9 가 앞을 잃음
  assert.deepEqual(seen, [false, false, false, true, false, true]);
});
