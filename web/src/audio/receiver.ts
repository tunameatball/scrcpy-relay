// 소리 받기(미디어 워커 안): 채널 2(꼴)·1(패킷) → AudioDecoder(opus·flac) 또는 raw 바로 → SAB 고리 → 워클릿.
// 앱 AudioPlayer 의 재생 스레드 밖 일(도착 간격·목표 맞추기·소리 영상 차이 판단)을 여기서 한다. 워클릿이 쓴 셈은 SAB 로 읽는다.
import { AvJudge, AvSync } from "./regulator";
import { GapWindow, TargetController, UnderrunJudge, type TargetChange } from "./tuning";
import { CH, F, I, PcmWriter, SR, type AudioShared } from "./shared";

export const CODEC = { RAW: 0x00726177, FLAC: 0x666c6163, OPUS: 0x6f707573, AAC: 0x00616163 } as const;

export function codecName(c: number): string {
  return c === CODEC.RAW ? "raw" : c === CODEC.FLAC ? "flac" : c === CODEC.OPUS ? "opus" : c === CODEC.AAC ? "aac" : c === 0 ? "off" : c.toString(16).padStart(8, "0");
}

/** 1초 창 셈(메인이 5개를 모아 Stats 줄의 소리 칸을 만든다. 칸 이름·차례는 앱 AudioPlayer.STATS_FIELDS). */
export interface AudioTick {
  state: string; // on·off·disabled
  bufMs: number;
  dropFrames: number;
  underrunN: number;
  avSum: number; avN: number;
  bytes: number;
  rmsSum: number; rmsN: number;
  decInDropN: number;
  inFrames: number; outFrames: number;
  gapMaxMs: number;
  avParts: string;
  avBase: number | null;
  avFixN: number;
  videoHoldN: number;
  targetMs: number;
  trackMs: number;
  gapP95: number | null;
  trkQSum: number; trkQN: number;
  decUsSum: number; decN: number;
  holdMs: number;
  trackUnderrunN: number;
  burstFrames: number;
  holdMinMs: number;
  /** 잃은 패킷 자리에 채운 조용함(프레임)과 닻을 둔 pts 뜀 수. */
  fillFrames: number;
  ptsJumpN: number;
  codec: string;
}

const MAX_DECODER_RESETS = 5;
const DEVICE_HOLD_MS = 5_000;
const TICK_MS = 250;
const AV_EVERY_MS = 100;
const wall = () => performance.timeOrigin + performance.now();

export class AudioReceiver {
  private readonly w: PcmWriter;
  private readonly ctl: Int32Array;
  private readonly st: Float64Array;
  private codec = 0;
  private dec: AudioDecoder | null = null;
  private description: Uint8Array | null = null;
  private resets = 0;
  state = "on";
  // 디코드 시간: 넣은 차례대로 나온다(pts 는 디코더가 pre-skip 만큼 옮길 수 있어 짝으로 쓰지 않는다).
  private decIn: number[] = [];
  // 넣은 패킷의 pts(넣은 차례). Chrome opus AudioDecoder 는 첫 덩어리 뒤로는 나온 샘플 수로 timestamp 를 이어 세어
  // 잃은 패킷·pts 뜀이 보이지 않는다(확인: 0·10·20…ms 중 셋 빼고 2초 뛰어 넣어도 나온 ts 는 480 샘플씩 이어짐).
  // 덩어리 하나에 하나씩 나오므로(첫 것은 pre-skip 만큼 짧게) 넣은 pts 를 차례로 짝지어 조절기에 준다.
  private decPts: { pts: number; loss: boolean }[] = [];
  private scratch = new Float32Array(8192 * CH);
  private plane = new Float32Array(8192);

  private readonly target: TargetController;
  private readonly gaps = new GapWindow();
  private readonly judge = new UnderrunJudge();
  readonly av = new AvSync();
  private readonly avJudge = new AvJudge();
  private lastArrival = -1;
  private lastTick = 0;
  private lastAv = 0;
  private seenUnderruns = 0;
  private seenTrackGrow = 0;
  private trackMs = 0;
  private startedAt = 0;
  private syncSeq = 0;
  private targetChanges = 0;
  private avFixes = 0;
  private readonly avSamples: number[] = [];
  private readonly bufSamples: number[] = [];
  private bytesTotal = 0;
  // 1초 창
  private win = this.emptyWin();
  private prev = { drop: 0, under: 0, trackUnder: 0, hold: 0, out: 0, rmsSum: 0, rmsN: 0, fill: 0, jump: 0 };
  private seenJumps = 0;
  // 사건 줄 5초 5줄
  private evWin = 0; private evN = 0; private evSuppressed = 0;
  // 출력 장치가 바뀐 때(헤드폰 꽂기·BT 전환): 그 뒤 잠시의 underrun 은 망 탓이 아니라 목표를 올리지 않는다(PC 시험에서 목표 60→180).
  private deviceAt = -1e9;

  constructor(sh: AudioShared, private readonly log: (tag: string, msg: string) => void, netType: string | undefined) {
    this.w = new PcmWriter(sh);
    this.ctl = this.w.ctl;
    this.st = new Float64Array(sh.stat);
    this.target = new TargetController(TargetController.initialFor(netType));
    Atomics.store(this.ctl, I.TARGET_MS, this.target.targetMs);
    this.syncSeq = Atomics.load(this.ctl, I.SYNC_SEQ);
    log("Audio", `start target_ms=${this.target.targetMs} net=${netType ?? "-"}`);
  }

  private emptyWin() {
    return { avSum: 0, avN: 0, bytes: 0, decInDropN: 0, inFrames: 0, gapMaxMs: 0, videoHoldN: 0, trkQSum: 0, trkQN: 0, decUsSum: 0, decN: 0 };
  }

  private event(text: string): void {
    const now = performance.now();
    if (now - this.evWin > 5_000) { this.evWin = now; this.evN = 0; }
    if (this.evN >= 5) { this.evSuppressed++; return; }
    this.evN++;
    const sup = this.evSuppressed; this.evSuppressed = 0;
    this.log("Audio", text + (sup > 0 ? ` suppressed_prev=${sup}` : ""));
  }

  onCodec(c: number): void {
    if (c === this.codec) return;
    const was = this.codec;
    this.codec = c;
    this.closeDecoder();
    this.description = null;
    if (c === 0) { this.disable("server_off"); return; }
    if (c !== CODEC.RAW && c !== CODEC.OPUS && c !== CODEC.FLAC) { this.disable(`codec_${codecName(c)}`); return; }
    if (this.state === "disabled") this.state = "on";
    this.flush();
    this.log("Audio", `codec ${codecName(c)} from=${codecName(was)}`);
  }

  private disable(why: string): void {
    if (this.state === "disabled") return;
    this.state = "disabled";
    this.closeDecoder();
    this.log("Audio", `Audio disabled reason=${why}`);
  }

  /** 소리 패킷 하나(12B 머리 뒤 데이터). arrival 은 performance.now(). */
  /** [lossBefore]: 바로 앞 소리 패킷을 잃었다(WT 조립기). 조절기가 그 자리를 조용함으로 채운다. */
  onPacket(config: boolean, ptsUs: number, data: Uint8Array, arrival: number, lossBefore = false): void {
    this.win.bytes += data.length + 13;
    this.bytesTotal += data.length + 13;
    if (this.state !== "on" || !this.codec) return;
    if (config) {
      if (this.codec === CODEC.RAW) return;
      this.description = data.slice();
      this.configure();
      return;
    }
    if (this.lastArrival >= 0) {
      const gap = Math.trunc(arrival - this.lastArrival);
      this.gaps.add(Math.trunc(arrival), gap);
      if (gap > this.win.gapMaxMs) this.win.gapMaxMs = gap;
    }
    this.lastArrival = arrival;
    this.av.onAudioPacket(ptsUs, Math.trunc(arrival * 1000));
    if (this.codec === CODEC.RAW) { this.pushRaw(data, ptsUs, lossBefore); return; }
    const d = this.dec;
    if (!d || d.state !== "configured") return;
    this.decIn.push(performance.now());
    if (this.decIn.length > 256) this.decIn.shift();
    this.decPts.push({ pts: ptsUs, loss: lossBefore });
    if (this.decPts.length > 256) this.decPts.shift();
    try {
      d.decode(new EncodedAudioChunk({ type: "key", timestamp: ptsUs, data }));
    } catch (e) {
      this.onDecoderError(`decode_throw ${String(e).slice(0, 80)}`);
    }
  }

  private pushRaw(data: Uint8Array, ptsUs: number, loss: boolean): void {
    const n = data.length >> 2;
    this.ensureScratch(n);
    const v = new DataView(data.buffer, data.byteOffset, data.byteLength);
    for (let i = 0; i < n * 2; i++) this.scratch[i] = v.getInt16(i * 2, true) / 32768;
    this.write(n, ptsUs, loss);
  }

  private write(n: number, ptsUs: number, loss = false): void {
    if (this.w.write(this.scratch, n, ptsUs, loss)) this.win.inFrames += n;
    else this.win.decInDropN++;
  }

  private ensureScratch(n: number): void {
    if (this.scratch.length < n * CH) this.scratch = new Float32Array(n * CH);
    if (this.plane.length < n) this.plane = new Float32Array(n);
  }

  private configure(): void {
    this.closeDecoder();
    const codec = this.codec === CODEC.OPUS ? "opus" : "flac";
    const cfg: AudioDecoderConfig = { codec, sampleRate: SR, numberOfChannels: CH, description: this.description ?? undefined };
    if (typeof AudioDecoder === "undefined") { this.disable("no_audio_decoder"); return; }
    const d = new AudioDecoder({ output: (a) => this.onOutput(a), error: (e) => this.onDecoderError(`${e.name} ${e.message.slice(0, 80)}`) });
    try {
      d.configure(cfg);
    } catch (e) {
      this.disable(`configure_${codec}`);
      this.log("Audio", `configure throw ${String(e).slice(0, 120)}`);
      return;
    }
    this.dec = d;
    this.log("Audio", `decoder codec=${codec} desc_bytes=${this.description?.length ?? 0}`);
  }

  private onDecoderError(why: string): void {
    this.log("Audio", `decoder_error ${why} resets=${this.resets}`);
    this.closeDecoder();
    if (++this.resets > MAX_DECODER_RESETS) { this.disable("decoder_error"); return; }
    this.flush();
    if (this.description) this.configure();
  }

  private closeDecoder(): void {
    if (this.dec && this.dec.state !== "closed") { try { this.dec.close(); } catch { /* 닫힘 */ } }
    this.dec = null;
    this.decIn = [];
    this.decPts = [];
  }

  private onOutput(a: AudioData): void {
    try {
      const dp = this.decPts.shift();
      const ts = dp?.pts ?? a.timestamp;
      const t0 = this.decIn.shift();
      if (t0 !== undefined) { this.win.decUsSum += (performance.now() - t0) * 1000; this.win.decN++; }
      const n = a.numberOfFrames, chs = a.numberOfChannels;
      this.ensureScratch(n);
      for (let c = 0; c < CH; c++) {
        a.copyTo(this.plane, { planeIndex: Math.min(c, chs - 1), format: "f32-planar" });
        for (let f = 0; f < n; f++) this.scratch[f * CH + c] = this.plane[f]!;
      }
      this.write(n, ts, dp?.loss ?? false);
    } catch (e) {
      this.onDecoderError(`output ${String(e).slice(0, 80)}`);
    } finally {
      a.close();
    }
  }

  /** 조절기·고리를 비우라고 워클릿에 알린다. */
  flush(): void {
    Atomics.add(this.ctl, I.FLUSH_SEQ, 1);
    this.lastArrival = -1;
  }

  private onTarget(c: TargetChange): void {
    Atomics.store(this.ctl, I.TARGET_MS, c.toMs);
    this.avJudge.shiftBase(c.toMs - c.fromMs);
    this.targetChanges++;
    this.log("Audio", `target ms=${c.toMs} from_ms=${c.fromMs} why=${c.why} gap_p95_ms=${this.gaps.p95() ?? "-"} base_ms=${this.avJudge.baseMs ?? "-"} learned_floor_ms=${this.target.learnedFloorMs}`);
  }

  /** 메인이 출력 지연·base 가 바뀐 것을 알렸다. */
  onDeviceChange(now: number, why: string): void {
    this.deviceAt = now;
    this.log("Audio", `device why=${why} hold_s=${DEVICE_HOLD_MS / 1000}`);
  }

  /** 워커가 자주(약 50ms 마다) 부른다. */
  poll(now: number): void {
    if (this.state !== "on") return;
    const c = this.ctl;
    const playing = Atomics.load(c, I.PLAYING) === 1;
    if (playing && !this.startedAt) this.startedAt = now;
    // 조절기 underrun(워클릿이 시각을 남김)
    const u = Atomics.load(c, I.REG_UNDERRUNS);
    if (u !== this.seenUnderruns) {
      this.seenUnderruns = u;
      const at = this.st[F.UNDERRUN_AT]! - performance.timeOrigin;
      this.judge.onUnderrun(Math.trunc(at));
      const tq = Atomics.load(c, I.SHORT_TRACK_Q);
      this.event(`underrun n=${u} target_ms=${this.target.targetMs} src=reg track_q_ms=${Math.trunc((tq * 1000) / SR)} track_underrun_n=${Atomics.load(c, I.TRACK_UNDERRUNS)}`);
    }
    // pts 뜀(채우지 않고 닻): 어디서 오는지 보려고 남긴다
    const jn = Atomics.load(c, I.PTS_JUMP_N);
    if (jn !== this.seenJumps) {
      this.seenJumps = jn;
      this.event(`pts_jump n=${jn} gap_ms=${Atomics.load(c, I.PTS_JUMP_MS)} level_ms=${Math.trunc((Atomics.load(c, I.LEVEL_FRAMES) * 1000) / SR)} fill_ms=${Math.trunc((Atomics.load(c, I.FILL_FRAMES) * 1000) / SR)}`);
    }
    // 출력 고리 크기 바뀜(앱 track buf … why=underrun)
    const bufMs = Math.trunc((Atomics.load(c, I.BUF_FRAMES) * 1000) / SR);
    if (bufMs !== this.trackMs) {
      const before = this.trackMs;
      this.trackMs = bufMs;
      const grow = Atomics.load(c, I.TRACK_GROW);
      const why = grow !== this.seenTrackGrow ? "underrun" : before === 0 ? "init" : "burst";
      this.seenTrackGrow = grow;
      if (before) this.avJudge.shiftBase(bufMs - before);
      const burst = Atomics.load(c, I.BURST_FRAMES);
      this.log("Audio", `track buf_ms=${bufMs} from_ms=${before} burst_frames=${burst || "-"} hold_min_ms=${Math.trunc((Atomics.load(c, I.HOLD_MIN_FRAMES) * 1000) / SR)} track_underrun_n=${Atomics.load(c, I.TRACK_UNDERRUNS)} why=${why}`);
    }
    this.win.trkQSum += Math.trunc((Atomics.load(c, I.OUT_FRAMES) * 1000) / SR); this.win.trkQN++;
    if (now - this.lastTick >= TICK_MS) {
      const prevTick = this.lastTick;
      this.lastTick = now;
      const j = this.judge.poll(now, this.gaps.lastAt(), (s) => this.gaps.maxSince(s));
      if (j) {
        const [at, gap] = j;
        if (at - this.deviceAt < DEVICE_HOLD_MS) {
          this.event(`target_hold why=device gap_ms=${gap === UnderrunJudge.STALL ? ">1000" : gap} target_ms=${this.target.targetMs}`);
        } else {
          // 도착 빈틈이 목표보다 짧았으면 망 탓이 아니다(출력 쪽): 올리지 않는다(앱과 같음).
          const ch = gap < this.target.targetMs ? null : this.target.onUnderrun(at, gap);
          if (gap < this.target.targetMs) this.event(`target_hold why=output gap_ms=${gap} target_ms=${this.target.targetMs}`);
          if (ch) this.onTarget(ch);
          else if (gap > TargetController.CEIL_MS) this.event(`target_hold why=stall gap_ms=${gap === UnderrunJudge.STALL ? ">1000" : gap} target_ms=${this.target.targetMs}`);
        }
      }
      const ch = this.target.tick(now, this.gaps.p95(), this.gaps.maxSince(prevTick));
      if (ch) this.onTarget(ch);
      const avg = Atomics.load(c, I.AVG_MS);
      if (playing) this.bufSamples.push(avg >= 0 ? avg : Math.trunc((Atomics.load(c, I.LEVEL_FRAMES) * 1000) / SR));
      if (this.bufSamples.length > 20_000) this.bufSamples.splice(0, 10_000);
    }
    if (playing && now - this.lastAv >= AV_EVERY_MS) {
      this.lastAv = now;
      this.avStep(now);
    }
  }

  private avStep(now: number): void {
    const head = this.st[F.HEAD_PTS_US]!;
    if (head < 0) return;
    const out = Atomics.load(this.ctl, I.OUT_FRAMES);
    const elapsedMs = wall() - this.st[F.HEAD_AT]!;
    const playingPts = head - (out * 1_000_000) / SR + elapsedMs * 1000;
    const nowUs = Math.trunc(now * 1000);
    const diff = this.av.diffMs(playingPts, nowUs);
    if (diff === null || !this.startedAt) return;
    this.avSamples.push(diff); if (this.avSamples.length > 20_000) this.avSamples.splice(0, 10_000);
    this.win.avSum += diff; this.win.avN++;
    const healthy = this.av.videoHealthy(nowUs);
    if (!healthy) this.win.videoHoldN++;
    const fix = this.avJudge.onSample(diff, now, now - this.startedAt, healthy);
    if (!fix) return;
    this.avFixes++;
    const ms = fix.kind === "drop" ? fix.ms : -fix.ms;
    Atomics.store(this.ctl, I.SYNC_MS, ms);
    this.syncSeq = (this.syncSeq + 1) | 0;
    Atomics.store(this.ctl, I.SYNC_SEQ, this.syncSeq);
    this.log("Audio", `av_correct diff_ms=${diff} base_ms=${this.avJudge.baseMs} excess_ms=${this.avJudge.lastExcessMs} action=${fix.kind} want_ms=${fix.ms} next_interval_ms=${this.avJudge.intervalMs}`);
  }

  /** 1초 창을 넘기고 비운다. */
  second(): AudioTick {
    const c = this.ctl;
    const drop = Atomics.load(c, I.DROP_FRAMES), under = Atomics.load(c, I.REG_UNDERRUNS), trackUnder = Atomics.load(c, I.TRACK_UNDERRUNS);
    const hold = Atomics.load(c, I.HOLD_QUANTA), out = this.st[F.OUT_TOTAL]!, rmsSum = this.st[F.RMS_SUM]!, rmsN = this.st[F.RMS_N]!;
    const avg = Atomics.load(c, I.AVG_MS);
    const fill = Atomics.load(c, I.FILL_FRAMES), jump = Atomics.load(c, I.PTS_JUMP_N);
    const p = this.av.lastParts;
    const w = this.win;
    const t: AudioTick = {
      state: this.state,
      bufMs: avg >= 0 ? avg : Math.trunc((Atomics.load(c, I.LEVEL_FRAMES) * 1000) / SR),
      dropFrames: drop - this.prev.drop,
      underrunN: under - this.prev.under,
      avSum: w.avSum, avN: w.avN,
      bytes: w.bytes,
      rmsSum: rmsSum - this.prev.rmsSum, rmsN: rmsN - this.prev.rmsN,
      decInDropN: w.decInDropN,
      inFrames: w.inFrames, outFrames: out - this.prev.out,
      gapMaxMs: w.gapMaxMs,
      avParts: p ? `${p[0]}/${p[1]}` : "-",
      avBase: this.avJudge.baseMs,
      avFixN: this.avFixes,
      videoHoldN: w.videoHoldN,
      targetMs: this.target.targetMs,
      trackMs: this.trackMs,
      gapP95: this.gaps.p95(),
      trkQSum: w.trkQSum, trkQN: w.trkQN,
      decUsSum: w.decUsSum, decN: w.decN,
      holdMs: ((hold - this.prev.hold) * 128 * 1000) / SR,
      trackUnderrunN: trackUnder - this.prev.trackUnder,
      burstFrames: Atomics.load(c, I.BURST_FRAMES),
      holdMinMs: Math.trunc((Atomics.load(c, I.HOLD_MIN_FRAMES) * 1000) / SR),
      fillFrames: fill - this.prev.fill,
      ptsJumpN: jump - this.prev.jump,
      codec: codecName(this.codec),
    };
    this.prev = { drop, under, trackUnder, hold, out, rmsSum, rmsN, fill, jump };
    this.win = this.emptyWin();
    return t;
  }

  /** 세션 끝 한 줄(앱 summary 의 소리 칸). */
  summary(): string {
    const c = this.ctl;
    const q = (v: number[], pct: number) => { if (!v.length) return "-"; const s = v.slice().sort((a, b) => a - b); return String(s[Math.trunc(((s.length - 1) * pct) / 100)]); };
    const ms = (frames: number) => Math.trunc((frames * 1000) / SR);
    return `audio=${this.state} aud_drop_ms=${ms(Atomics.load(c, I.DROP_FRAMES))} aud_underrun_n=${Atomics.load(c, I.REG_UNDERRUNS)} ` +
      `av_diff_p95_ms=${q(this.avSamples, 95)} av_base_ms=${this.avJudge.baseMs ?? "-"} av_fix_n=${this.avFixes} aud_target_ms=${this.target.targetMs} ` +
      `aud_target_changes=${this.targetChanges} aud_track_ms=${this.trackMs} aud_drift_ms=${Math.trunc((Atomics.load(c, I.DRIFT_FRAMES) * 1000) / SR)} ` +
      `aud_insert_ms=${ms(Atomics.load(c, I.INSERT_FRAMES))} aud_bytes=${this.bytesTotal} aud_buf_p50_ms=${q(this.bufSamples, 50)} ` +
      `aud_track_underrun_n=${Atomics.load(c, I.TRACK_UNDERRUNS)} aud_hold_ms=${Math.round((Atomics.load(c, I.HOLD_QUANTA) * 128 * 1000) / SR)} ` +
      `aud_ring_drop_ms=${ms(Atomics.load(c, I.RING_DROP_FRAMES))} aud_pts_fill_ms=${ms(Atomics.load(c, I.FILL_FRAMES))} aud_pts_jump_n=${Atomics.load(c, I.PTS_JUMP_N)} aud_codec=${codecName(this.codec)}`;
  }

  close(): void {
    this.closeDecoder();
    this.flush();
  }
}
