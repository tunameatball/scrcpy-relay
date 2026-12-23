// WebTransport 데이터그램(앱 UDP 꼴)을 `/ws/media` 와 같은 메시지(채널 u8 + scrcpy 12B 머리 + 데이터)로 되돌린다.
// 앱 FrameAssembler·AudioAssembler(android …/relay/FrameAssembler.kt)를 그대로 옮긴 것이다(PROTOCOL.md "App receive rules"):
// - 블록마다 아무 샤드나 data 개가 모이면 RS 로 되살린다(데이터 샤드가 빠졌으면 fec, NACK 뒤면 nack_recovered).
// - 프레임은 번호 순서로 낸다. 미완성 프레임은 잃었다는 증거(뒤 프레임 도착·샤드 번호 건너뜀)가 있을 때만 NACK: 10ms 뒤 한 번, 60ms 뒤 한 번 더.
//   뒤 프레임이 완성되면 곧바로. 첫 NACK 뒤 150ms 안에 못 채우면 버리고, 증거가 없어도 처음 본 뒤 1초면 버린다. 한 샤드도 안 온 프레임은 통째로 NACK.
// - 버린 뒤에는 다음 키프레임까지 비-키프레임을 내지 않는다(frozen_loss_ms).
// 다른 점 하나: 블록 길이는 1200×200 고정이 아니라 data×size(마지막 블록은 나머지) — WT 샤드 상한이 1200 보다 작을 수 있다.

import { ReedSolomon } from "./rs";
import { hasType, NAL_IDR } from "../avc";
import { Counts } from "./counts";
export { Counts, udpLine } from "./counts";

export const VIDEO_HEADER = 32, AUDIO_HEADER = 36, PIECE_HEADER = 32;
export const FLAG_KEY = 1, FLAG_CONFIG = 2, FLAG_RESENT = 4;
export const U = { HELLO: 0x20, VIDEO: 0x21, AUDIO: 0x22, NACK: 0x23, PING: 0x24, PONG: 0x25, HELLO_ACK: 0x26, PIECE: 0x27 } as const;
const SESSION_BIT = 1n << 63n, CONFIG_BIT = 1n << 62n, PTS_BITS = (1n << 61n) - 1n;

/** 브라우저 → 중계기 데이터그램(머리 8: ver·type·flags·session). */
export function dgram(type: number, session: number, rest: Uint8Array = new Uint8Array(0)): Uint8Array {
  const b = new Uint8Array(8 + rest.length);
  const v = new DataView(b.buffer);
  b[0] = 1; b[1] = type;
  v.setUint32(4, session);
  b.set(rest, 8);
  return b;
}

export function nackDgram(session: number, frame: number, block: number, shards: number[]): Uint8Array {
  const b = new Uint8Array(14 + 2 * shards.length);
  const v = new DataView(b.buffer);
  b[0] = 1; b[1] = U.NACK;
  v.setUint32(4, session); v.setUint32(8, frame >>> 0);
  b[12] = block; b[13] = shards.length;
  shards.forEach((s, i) => v.setUint16(14 + 2 * i, s));
  return b;
}

/** 채널 메시지(`/ws/media` 꼴): ch u8 + head u64 + size u32 + data. */
export function mediaMsg(ch: number, head: bigint, size: number, data: Uint8Array | null): Uint8Array {
  const n = data ? data.length : 0;
  const b = new Uint8Array(13 + n);
  const v = new DataView(b.buffer);
  b[0] = ch;
  v.setBigUint64(1, head);
  v.setUint32(9, size);
  if (data) b.set(data, 13);
  return b;
}

export function codecMsg(codec: number): Uint8Array {
  const b = new Uint8Array(5);
  b[0] = 2;
  new DataView(b.buffer).setUint32(1, codec);
  return b;
}

interface Block { data: number; parity: number; size: number; shards: (Uint8Array | null)[]; have: number; nacks: number }
const blockComplete = (b: Block): boolean => b.data === 0 || b.have >= b.data;

interface Pending {
  frame: number; firstSeenMs: number;
  blocks: (Block | null)[] | null;
  head: bigint; frameLen: number; flags: number; known: boolean;
  nackedAtMs: number; lastNackMs: number; wholeNacks: number; evidenceMs: number;
  original: number; expected: number;
}
const newPending = (frame: number, now: number): Pending => ({ frame, firstSeenMs: now, blocks: null, head: 0n, frameLen: 0, flags: 0, known: false,
  nackedAtMs: -1, lastNackMs: -1, wholeNacks: 0, evidenceMs: -1, original: 0, expected: 0 });
const pendingComplete = (p: Pending): boolean => p.known && p.blocks!.every((b) => b !== null && blockComplete(b));

const MAX_PENDING = 300, SETTLE_MS = 500, MAX_SETTLING = 256;

export class FrameAssembler {
  private pending = new Map<number, Pending>();
  private dropped = new Set<number>();
  private settling = new Map<number, { expected: number; got: number; atMs: number }>();
  private next = 1;
  private maxSeen = 0;
  private frozenSinceMs = -1;
  private latestPts = -1; // 머리를 본 가장 늦은 영상 pts(내보내지 못한 것 포함)
  /** 프레임을 처음 버려 키를 기다리기 시작했다(멈춤 하나에 한 번, 앱 FrameAssembler 와 같다). 그때까지 머리를 본 가장 늦은 pts — 다시 맞추기 목표. */
  onLoss: (latestPtsUs: number) => void = () => {};
  private lastPacketMs = -1;
  private win = new Counts();
  private readonly total = new Counts();

  constructor(
    private readonly sendNack: (frame: number, block: number, shards: number[]) => void,
    private readonly emit: (msg: Uint8Array) => void,
    private readonly reorderMs = 10,
    private readonly nackWaitMs = 150,
    private readonly nackRetryMs = 60,
    private readonly hardCapMs = 1000,
  ) {}

  onPacket(b: Uint8Array, nowMs: number): void {
    if (b.length < VIDEO_HEADER) return;
    const v = new DataView(b.buffer, b.byteOffset, b.byteLength);
    const flags = v.getUint16(2), frame = v.getUint32(8), block = b[12]!, blocks = b[13]!, shard = b[14]!, data = b[15]!, parity = b[16]!;
    const shardSize = v.getUint16(18), frameLen = v.getUint32(20), head = v.getBigUint64(24);
    if (this.lastPacketMs >= 0) this.win.gapMaxMs = Math.max(this.win.gapMaxMs, nowMs - this.lastPacketMs);
    this.lastPacketMs = nowMs;
    const resent = (flags & FLAG_RESENT) !== 0;
    if (frame < this.next) {
      if (!resent && data > 0) {
        if (this.dropped.has(frame)) this.win.late++;
        else { const s = this.settling.get(frame); if (s && s.got < s.expected) s.got++; }
      }
      return;
    }
    if (frame < this.maxSeen && !resent) this.win.reorder++;
    if (frame > this.maxSeen) {
      for (const q of this.pending.values()) if (q.frame < frame && q.evidenceMs < 0 && !pendingComplete(q)) q.evidenceMs = nowMs;
      this.maxSeen = frame;
    }
    let p = this.pending.get(frame);
    if (!p) { p = newPending(frame, nowMs); this.pending.set(frame, p); }
    if (!p.known) {
      p.known = true;
      if (head & SESSION_BIT) this.latestPts = -1; // 새 영상은 pts 가 처음부터 다시 갈 수 있다: 옛 값이 목표가 되면 5초(CATCHUP_TIMEOUT_MS)를 그리지 않는다
      else if (!(head & CONFIG_BIT)) this.latestPts = Math.max(this.latestPts, Number(head & PTS_BITS));
      p.head = head; p.frameLen = frameLen; p.flags = flags & ~FLAG_RESENT;
      p.blocks = new Array<Block | null>(Math.max(1, blocks)).fill(null);
    }
    const bl = p.blocks!;
    if (block >= bl.length) return;
    let blk = bl[block];
    if (!blk) {
      blk = { data, parity, size: shardSize, shards: new Array<Uint8Array | null>(data + parity).fill(null), have: 0, nacks: 0 };
      bl[block] = blk;
      p.expected += data + parity;
    }
    if (!resent && shard > blk.have && p.evidenceMs < 0) p.evidenceMs = nowMs;
    if (blk.data > 0 && shard < blk.shards.length && !blk.shards[shard] && b.length >= VIDEO_HEADER + blk.size) {
      blk.shards[shard] = b.slice(VIDEO_HEADER, VIDEO_HEADER + blk.size);
      blk.have++;
      if (!resent) p.original++;
    }
    if (pendingComplete(p) && frame > this.next) this.nackOlder(frame, nowMs);
    this.deliver(nowMs);
    if (this.pending.size > MAX_PENDING) {
      const ks = [...this.pending.keys()].sort((a, c) => a - c);
      for (const k of ks.slice(0, this.pending.size - MAX_PENDING)) this.pending.delete(k);
    }
  }

  /** 자주(10ms 마다) 부른다: NACK 시각, 버릴 시각. */
  tick(nowMs: number): void {
    for (let f = this.next; f < this.maxSeen; f++) {
      if (!this.pending.has(f)) { const q = newPending(f, nowMs); q.evidenceMs = nowMs; this.pending.set(f, q); }
    }
    for (const p of this.pending.values()) {
      if (p.frame < this.next || pendingComplete(p) || p.evidenceMs < 0) continue;
      if (p.nackedAtMs < 0) { if (nowMs - p.evidenceMs >= this.reorderMs) this.nack(p, nowMs); }
      else if (nowMs - p.lastNackMs >= this.nackRetryMs) this.nack(p, nowMs);
    }
    this.deliver(nowMs);
  }

  private nackOlder(upTo: number, nowMs: number): void {
    for (let fr = this.next; fr < upTo; fr++) {
      let p = this.pending.get(fr);
      if (!p) { p = newPending(fr, nowMs); this.pending.set(fr, p); }
      if (p.evidenceMs < 0) p.evidenceMs = nowMs;
      if (!pendingComplete(p) && p.nackedAtMs < 0) this.nack(p, nowMs);
    }
  }

  private nack(p: Pending, nowMs: number): void {
    const first = p.nackedAtMs < 0;
    if (first) p.nackedAtMs = nowMs;
    p.lastNackMs = nowMs;
    const blocks = p.blocks;
    if (!blocks) {
      if (p.wholeNacks < 2) { p.wholeNacks++; this.sendNack(p.frame, 0, []); this.win.nackSent++; }
      return;
    }
    blocks.forEach((blk, i) => {
      if (!blk) { if (first) { this.sendNack(p.frame, i, []); this.win.nackSent++; } return; }
      if (blockComplete(blk) || blk.nacks >= 2) return;
      blk.nacks++;
      const miss: number[] = [];
      for (let k = 0; k < blk.data && miss.length < 255; k++) if (!blk.shards[k]) miss.push(k);
      this.sendNack(p.frame, i, miss); this.win.nackSent++;
    });
  }

  private deliver(nowMs: number): void {
    for (;;) {
      const p = this.pending.get(this.next);
      if (p && pendingComplete(p)) {
        this.pending.delete(this.next); this.next++;
        this.finish(p, nowMs);
        const out = this.build(p);
        if (!out) continue;
        this.win.frames++;
        if (this.frozenSinceMs >= 0) {
          const meta = (p.head & SESSION_BIT) !== 0n, config = (p.head & CONFIG_BIT) !== 0n;
          const key = (p.flags & FLAG_KEY) !== 0 || (!meta && !config && out.data !== null && hasType(out.data, NAL_IDR));
          if (!(meta || config || key)) continue;
          if (key) { this.win.frozenMs += nowMs - this.frozenSinceMs; this.frozenSinceMs = -1; }
        }
        this.emit(mediaMsg(0, p.head, p.frameLen, out.data));
        continue;
      }
      if (this.next < this.maxSeen || (p && !pendingComplete(p))) {
        if (!p) return;
        const waited = p.nackedAtMs >= 0 && nowMs - p.nackedAtMs >= this.nackWaitMs;
        if (!waited && nowMs - p.firstSeenMs < this.hardCapMs) return;
        this.pending.delete(this.next); this.next++;
        this.finish(p, nowMs);
        this.win.dropIncomplete++;
        this.dropped.add(p.frame);
        if (this.dropped.size > 64) this.dropped.delete(this.dropped.values().next().value!);
        if (this.frozenSinceMs < 0) { this.frozenSinceMs = nowMs; this.onLoss(this.latestPts); }
        continue;
      }
      return;
    }
  }

  private finish(p: Pending, nowMs: number): void {
    if (!pendingComplete(p)) { this.win.shards += p.original; this.win.expected += p.expected; return; }
    this.settling.set(p.frame, { expected: p.expected, got: Math.min(p.original, p.expected), atMs: nowMs });
    if (this.settling.size > MAX_SETTLING) this.settle(-Infinity, MAX_SETTLING / 2);
    const missingData = p.blocks!.some((b) => b !== null && b.data > 0 && b.shards.slice(0, b.data).some((s) => !s));
    if (p.nackedAtMs >= 0) this.win.nackRecovered++; else if (missingData) this.win.fec++;
  }

  private build(p: Pending): { data: Uint8Array | null } | null {
    const blocks = p.blocks!;
    if (blocks.every((b) => b!.data === 0)) return { data: null };
    const out = new Uint8Array(p.frameLen);
    let off = 0;
    for (const blk of blocks) {
      const b = blk!;
      if (b.data > 0 && b.shards.slice(0, b.data).some((s) => !s)) ReedSolomon.of(b.data, b.parity).reconstructData(b.shards, b.size);
      let left = Math.min(b.data * b.size, p.frameLen - off);
      for (let i = 0; i < b.data && left > 0; i++) {
        const n = Math.min(left, b.size);
        out.set(b.shards[i]!.subarray(0, n), off);
        off += n; left -= n;
      }
    }
    return { data: out };
  }

  /** 창 셈을 내고 창을 비운다. */
  window(nowMs: number): Counts {
    this.settle(nowMs - SETTLE_MS);
    const w = this.win;
    if (this.frozenSinceMs >= 0) { w.frozenMs += nowMs - this.frozenSinceMs; this.frozenSinceMs = nowMs; }
    this.total.add(w);
    this.win = new Counts();
    return w;
  }

  /** 세션 누계. */
  totals(): Counts {
    const c = new Counts();
    c.add(this.total); c.add(this.win);
    for (const s of this.settling.values()) { c.shards += s.got; c.expected += s.expected; }
    return c;
  }

  private settle(beforeMs: number, keep = Number.MAX_SAFE_INTEGER): void {
    let left = this.settling.size;
    for (const [k, s] of this.settling) {
      if (s.atMs >= beforeMs && left <= keep) break;
      this.win.shards += s.got; this.win.expected += s.expected;
      this.settling.delete(k); left--;
    }
  }
}

/**
 * 소리 데이터그램(AUDIO·AUDIO_PIECE): seq 로 중복을 버리고, 한 개 빠졌으면 다음 패킷의 prev 로 채운다. 설정 패킷은 seq 마다 한 번.
 * 조각은 아무것이나 data 개가 모이면 곧바로 되살린다(다시 보내기 없음). 코덱이 바뀌면 채널 2 메시지를 먼저 낸다.
 */
export class AudioAssembler {
  codec: number | null = null;
  lost = 0; recovered = 0; lostWhole = 0; lostPartial = 0; late = 0;
  /** 잃음이 이어진 묶음 수와 가장 긴 묶음(seq 몇 개). 따로 떨어진 손실인지 몰린 손실인지 가른다. */
  lostRuns = 0; lostRunMax = 0;
  /** 지금 내보내는 패킷 바로 앞을 잃었다(되살리지 못함). emit 안에서 takeLoss() 로 읽는다(조절기가 이때만 조용함을 채운다). */
  private lossNext = false;
  takeLoss(): boolean { const l = this.lossNext; this.lossNext = false; return l; }
  private last = 0;
  private configSeen = new Set<number>();
  private missing = new Set<number>();
  private partials = new Map<number, { data: number; parity: number; size: number; head: bigint; frameLen: number; shards: (Uint8Array | null)[]; have: number }>();

  constructor(private readonly emit: (msg: Uint8Array) => void) {}

  private setCodec(c: number): void {
    if (c !== this.codec) { this.codec = c; this.emit(codecMsg(c)); }
  }

  private out(head: bigint, data: Uint8Array): void { this.emit(mediaMsg(1, head, data.length, data)); }

  private trimMissing(): void {
    while (this.missing.size > 256) this.missing.delete(this.missing.values().next().value!);
  }

  onAudio(b: Uint8Array): void {
    if (b.length < AUDIO_HEADER) return;
    const v = new DataView(b.buffer, b.byteOffset, b.byteLength);
    const flags = v.getUint16(2), seq = v.getUint32(8), codec = v.getUint32(12), head = v.getBigUint64(16);
    const len = v.getUint16(24), prevLen = v.getUint16(26), prevHead = v.getBigUint64(28);
    if (b.length < AUDIO_HEADER + len + prevLen) return;
    const data = b.subarray(AUDIO_HEADER, AUDIO_HEADER + len), prev = b.subarray(AUDIO_HEADER + len, AUDIO_HEADER + len + prevLen);
    this.setCodec(codec);
    if (flags & FLAG_CONFIG) {
      if (!this.configSeen.has(seq)) { this.configSeen.add(seq); this.out(head, data.slice()); }
      if (this.configSeen.size > 64) this.configSeen.delete(this.configSeen.values().next().value!);
      if (seq > this.last) {
        if (this.last > 0) for (let q = this.last + 1; q < seq; q++) { this.missing.add(q); this.lost++; }
        this.trimMissing();
        this.last = seq;
        for (const k of this.partials.keys()) if (k <= this.last) this.partials.delete(k);
      }
      return;
    }
    if (len === 0) return; // 코덱만 알리는 패킷(꺼짐·오류)
    if (seq <= this.last) {
      if (this.missing.delete(seq)) { this.lost--; this.late++; }
      return;
    }
    if (this.last > 0 && seq === this.last + 2 && prevLen > 0) {
      this.out(prevHead, prev.slice()); this.recovered++;
    } else if (this.last > 0 && seq > this.last + 1) {
      const to = prevLen > 0 ? seq - 2 : seq - 1;
      for (let q = this.last + 1; q <= to; q++) { this.missing.add(q); this.lost++; }
      this.lostRuns++; this.lostRunMax = Math.max(this.lostRunMax, seq - this.last - 1);
      this.lossNext = to >= this.last + 1;
      if (prevLen > 0) { this.out(prevHead, prev.slice()); this.recovered++; }
      this.trimMissing();
    }
    this.last = seq;
    this.out(head, data.slice());
  }

  onPiece(b: Uint8Array): void {
    if (b.length <= PIECE_HEADER) return;
    const v = new DataView(b.buffer, b.byteOffset, b.byteLength);
    const seq = v.getUint32(8), codec = v.getUint32(12), head = v.getBigUint64(16), frameLen = v.getUint32(24);
    const piece = b[28]!, data = b[29]!, parity = b[30]!;
    const payload = b.subarray(PIECE_HEADER);
    const size = payload.length;
    this.setCodec(codec);
    if (data === 0 || piece >= data + parity || frameLen <= 0 || frameLen > data * size) return;
    if (seq <= this.last) {
      if (this.missing.delete(seq)) { this.lost--; this.late++; }
      return;
    }
    let q = this.partials.get(seq);
    if (!q) { q = { data, parity, size, head, frameLen, shards: new Array<Uint8Array | null>(data + parity).fill(null), have: 0 }; this.partials.set(seq, q); }
    if (q.data !== data || q.parity !== parity || q.size !== size || q.shards[piece]) return;
    q.shards[piece] = payload.slice();
    q.have++;
    if (q.have < q.data) {
      if (this.partials.size > 64) {
        const ks = [...this.partials.keys()].sort((a, c) => a - c);
        for (const k of ks.slice(0, this.partials.size - 64)) this.partials.delete(k);
      }
      return;
    }
    this.partials.delete(seq);
    if (q.shards.slice(0, q.data).some((s) => !s)) { ReedSolomon.of(q.data, q.parity).reconstructData(q.shards, q.size); this.recovered++; }
    const out = new Uint8Array(q.frameLen);
    let off = 0;
    for (let i = 0; i < q.data; i++) {
      const n = Math.min(q.size, q.frameLen - off);
      if (n <= 0) break;
      out.set(q.shards[i]!.subarray(0, n), off);
      off += n;
    }
    if (this.last > 0 && seq > this.last + 1) {
      for (let x = this.last + 1; x < seq; x++) {
        this.missing.add(x); this.lost++;
        if ((this.partials.get(x)?.have ?? 0) === 0) this.lostWhole++; else this.lostPartial++;
      }
      this.trimMissing();
      this.lossNext = true;
    }
    this.last = seq;
    for (const k of this.partials.keys()) if (k <= this.last) this.partials.delete(k);
    this.out(q.head, out);
  }
}
