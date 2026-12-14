// 소리 재생 워클릿. 앱 AudioPlayer.playLoop 과 같은 차례를 render quantum(128 프레임) 마다 돈다:
//   SAB 블록 → AudioRegulator.push → (출력 고리가 쓰는 크기보다 비면) 240 프레임씩 pull → 출력 고리 → 128 프레임을 장치로.
// 출력 고리 = 앱 AudioTrack 큐 몫. 쓰는 크기 max(20ms, 2×burst), 비면 두 배씩 용량(100ms)까지(앱 TrackBuffer).
// hold(앱 0.6.2): 조절기가 비어 가는데 출력 고리에 holdMinFrames 넘게 남았으면 이번엔 꺼내지 않는다(조용함을 넣어 끊김을 만들지 않는다).
// burst = 오디오 스레드가 한 번에 몰아 부르는 process() 수 × 128(같은 ms 안에 잇달아 오면 한 묶음). BT 는 크다.
// 2초 창에서 가장 흔한 묶음 크기를 쓴다(가장 큰 것을 쓰면 스레드가 한 번 밀려 몰아 도는 것을 burst 로 잡는다: 맥에서 256 → 768).
import { AudioRegulator } from "./regulator";
import { TrackBuffer } from "./tuning";
import { CH, CHUNK_FRAMES, F, I, MAX_BLOCK_FRAMES, PcmReader, SR, type AudioShared } from "./shared";

declare abstract class AudioWorkletProcessor {
  readonly port: MessagePort;
  constructor(options?: { processorOptions?: unknown });
  abstract process(inputs: Float32Array[][], outputs: Float32Array[][], params: Record<string, Float32Array>): boolean;
}
declare function registerProcessor(name: string, ctor: new (options: { processorOptions: AudioShared }) => AudioWorkletProcessor): void;
declare const currentTime: number;

const QUANTUM = 128;
const BURST_WINDOW_MS = 2_000;

class Player extends AudioWorkletProcessor {
  private readonly rd: PcmReader;
  private readonly ctl: Int32Array;
  private readonly st: Float64Array;
  private readonly reg: AudioRegulator;
  private readonly scratch = new Float32Array(MAX_BLOCK_FRAMES * CH);
  private readonly chunk = new Float32Array(CHUNK_FRAMES * CH);
  private readonly capacity = TrackBuffer.capacityFrames(SR, 0);
  private readonly out: Float32Array;
  private outHead = 0;
  private outN = 0;
  private bufFrames: number;
  private holdMin: number;
  private burst: number | null = null;
  // burst 재기
  private lastCallMs = 0;
  private run = 0;
  private readonly runCount = new Int32Array(33);
  private winStart = 0;
  private syncSeq = 0;
  private flushSeq = 0;
  private lastUnderruns = 0;
  private holding = false;

  constructor(options: { processorOptions: AudioShared }) {
    super();
    const sh = options.processorOptions;
    this.rd = new PcmReader(sh);
    this.ctl = this.rd.ctl;
    this.st = new Float64Array(sh.stat);
    this.reg = new AudioRegulator(Atomics.load(this.ctl, I.TARGET_MS) || 70);
    this.out = new Float32Array(this.capacity * CH);
    this.bufFrames = TrackBuffer.initialFrames(1, SR, null, this.capacity);
    this.holdMin = TrackBuffer.holdMinFrames(this.bufFrames, null, CHUNK_FRAMES, SR);
    this.syncSeq = Atomics.load(this.ctl, I.SYNC_SEQ);
    this.flushSeq = Atomics.load(this.ctl, I.FLUSH_SEQ);
    this.st[F.HEAD_PTS_US] = -1;
    this.publishSizes();
  }

  process(_in: Float32Array[][], outputs: Float32Array[][]): boolean {
    const outCh = outputs[0];
    if (!outCh || outCh.length === 0) return true;
    const now = Date.now();
    const c = this.ctl;
    Atomics.add(c, I.QUANTA, 1);
    this.measureBurst(now);

    // 명령: 비우기·목표·맞추기
    const fs = Atomics.load(c, I.FLUSH_SEQ);
    if (fs !== this.flushSeq) { this.flushSeq = fs; this.rd.drain(); this.reg.flush(); }
    const t = Atomics.load(c, I.TARGET_MS);
    if (t > 0 && t !== this.reg.targetMs) this.reg.targetMs = t;
    const ss = Atomics.load(c, I.SYNC_SEQ);
    if (ss !== this.syncSeq) {
      this.syncSeq = ss;
      const ms = Atomics.load(c, I.SYNC_MS);
      const done = ms > 0 ? this.reg.dropForSync(ms) : -this.reg.insertForSync(-ms);
      Atomics.store(c, I.SYNC_DONE_MS, done);
      Atomics.store(c, I.SYNC_DONE_SEQ, ss);
    }

    // SAB → 조절기
    for (;;) {
      const b = this.rd.next(this.scratch);
      if (!b) break;
      this.reg.push(this.scratch, b[1], b[0], b[2]);
    }

    // 조절기 → 출력 고리(쓰는 크기까지, 앱의 WRITE_BLOCKING 과 같음)
    const nowAudioMs = currentTime * 1000;
    this.holding = false;
    while (this.outN + CHUNK_FRAMES <= this.bufFrames) {
      if (this.reg.shortFor(CHUNK_FRAMES)) {
        if (this.outN > this.holdMin) { this.holding = true; break; }
        Atomics.store(c, I.SHORT_TRACK_Q, this.outN);
      }
      this.reg.pull(this.chunk, nowAudioMs);
      if (this.reg.playing) {
        let sq = 0;
        for (let i = 0; i < this.chunk.length; i++) sq += this.chunk[i]! * this.chunk[i]!;
        this.st[F.RMS_SUM] = this.st[F.RMS_SUM]! + Math.sqrt(sq / this.chunk.length);
        this.st[F.RMS_N] = this.st[F.RMS_N]! + 1;
      }
      if (this.reg.underruns !== this.lastUnderruns) {
        this.lastUnderruns = this.reg.underruns;
        this.st[F.UNDERRUN_AT] = now;
        Atomics.store(c, I.REG_UNDERRUNS, this.reg.underruns);
      }
      this.writeOut(this.chunk);
    }
    if (this.holding) Atomics.add(c, I.HOLD_QUANTA, 1);

    // 출력 고리 → 장치
    const L = outCh[0]!, R = outCh[1] ?? outCh[0]!;
    const n = L.length;
    const k = Math.min(n, this.outN);
    for (let f = 0; f < k; f++) {
      const p = ((this.outHead + f) % this.capacity) * CH;
      L[f] = this.out[p]!;
      R[f] = this.out[p + 1]!;
    }
    for (let f = k; f < n; f++) { L[f] = 0; R[f] = 0; }
    this.outHead = (this.outHead + k) % this.capacity;
    this.outN -= k;
    this.st[F.OUT_TOTAL] = this.st[F.OUT_TOTAL]! + k;
    if (k < n && this.reg.playing) {
      // 출력 고리가 비었다(앱 AudioTrack underrun): 쓰는 크기를 두 배로.
      Atomics.add(c, I.TRACK_UNDERRUNS, 1);
      const next = TrackBuffer.onUnderrun(this.bufFrames, this.capacity);
      if (next !== null) { this.bufFrames = next; this.holdMin = TrackBuffer.holdMinFrames(next, this.burst, CHUNK_FRAMES, SR); Atomics.add(c, I.TRACK_GROW, 1); }
    }

    // 알림
    Atomics.store(c, I.PLAYING, this.reg.playing ? 1 : 0);
    Atomics.store(c, I.LEVEL_FRAMES, this.reg.levelFrames);
    Atomics.store(c, I.OUT_FRAMES, this.outN);
    Atomics.store(c, I.DROP_FRAMES, this.reg.droppedFrames);
    Atomics.store(c, I.DRIFT_FRAMES, this.reg.driftFrames);
    Atomics.store(c, I.INSERT_FRAMES, this.reg.insertedFrames);
    Atomics.store(c, I.FILL_FRAMES, this.reg.filledFrames);
    if (this.reg.ptsJumps !== Atomics.load(c, I.PTS_JUMP_N)) {
      Atomics.store(c, I.PTS_JUMP_MS, Math.trunc(this.reg.lastJumpUs / 1000));
      Atomics.store(c, I.PTS_JUMP_N, this.reg.ptsJumps);
    }
    const avg = this.reg.averageMs;
    Atomics.store(c, I.AVG_MS, avg === null ? -1 : avg);
    this.st[F.HEAD_PTS_US] = this.reg.headPtsUs;
    this.st[F.HEAD_AT] = now;
    this.publishSizes();
    return true;
  }

  private writeOut(src: Float32Array): void {
    const n = src.length / CH;
    let w = (this.outHead + this.outN) % this.capacity;
    for (let f = 0; f < n; f++) {
      this.out[w * CH] = src[f * CH]!;
      this.out[w * CH + 1] = src[f * CH + 1]!;
      w = (w + 1) % this.capacity;
    }
    this.outN += n;
  }

  /** 같은 ms 안에 잇달아 오는 부름을 한 묶음으로 센다. 2초 창의 가장 큰 묶음 × 128 = burst. 처음 정해지면 쓰는 크기·문턱을 다시 낸다. */
  private measureBurst(now: number): void {
    if (now - this.lastCallMs <= 1) this.run++;
    else { if (this.run > 0) this.runCount[Math.min(this.run, 32)]!++; this.run = 1; }
    this.lastCallMs = now;
    if (!this.winStart) this.winStart = now;
    if (now - this.winStart < BURST_WINDOW_MS) return;
    let mode = 1;
    for (let i = 1; i <= 32; i++) if (this.runCount[i]! >= this.runCount[mode]!) mode = i;
    this.runCount.fill(0);
    this.winStart = now;
    const b = mode * QUANTUM;
    if (b === this.burst) return;
    this.burst = b;
    // 쓰는 크기는 늘리기만 한다(앱도 줄이지 않는다).
    this.bufFrames = Math.max(this.bufFrames, TrackBuffer.initialFrames(1, SR, b, this.capacity));
    this.holdMin = TrackBuffer.holdMinFrames(this.bufFrames, b, CHUNK_FRAMES, SR);
  }

  private publishSizes(): void {
    const c = this.ctl;
    Atomics.store(c, I.BUF_FRAMES, this.bufFrames);
    Atomics.store(c, I.BURST_FRAMES, this.burst ?? 0);
    Atomics.store(c, I.HOLD_MIN_FRAMES, this.holdMin);
  }
}

registerProcessor("redroid-player", Player);
