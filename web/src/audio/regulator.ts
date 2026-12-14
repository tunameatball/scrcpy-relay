// 소리 버퍼 다스리기·소리 영상 차이. 앱 android/.../audio/AudioRegulator.kt(AudioRegulator·AvSync·AvJudge)를 규칙 그대로 옮겼다.
// 다른 점: PCM 은 Float32(채널 섞어 늘어놓음), 1초 평균 창은 고정 고리(워클릿 안에서 할당 없이). 정수 셈은 Kotlin 처럼 자른다.

/**
 * - 처음과 빈 뒤에는 목표만큼 찰 때까지 조용함을 낸다.
 * - 목표+150ms 를 넘게 몰려 오면 오래된 것을 목표까지 버린다.
 * - 비면 있는 만큼 줄여 내고 나머지는 조용함, underrun 하나.
 * - 1초 이동 평균이 목표와 ±20ms 이상 벌어지면 0.5% 이하로 덜 내거나(버림) 더 낸다(끼움).
 * - (웹만, 앱에는 없음) 들어온 pts 를 따른다. 줄에 소리가 있는데 다음 덩어리 pts 가 기대보다 10~200ms 뒤면(잃은 패킷) 그만큼
 *   조용함을 채운다 — 줄이 그만큼 짧아져 underrun 이 나는 것을 막고, 맨 앞 pts 셈이 맞는다. 200ms 넘게 뛰거나 10ms 넘게 거꾸로면
 *   채우지 않고(지연이 늘지 않게) 그 자리에 pts 닻을 두어, 맨 앞이 거기 닿을 때 headPtsUs 를 다시 맞춘다.
 */
export class AudioRegulator {
  static readonly DROP_OVER_MS = 150;
  static readonly DRIFT_MS = 20;
  static readonly DRIFT_MAX = 0.005;
  static readonly AV_MAX_INSERT_MS = 500;
  static readonly AV_MIN_FIX_MS = 20;
  static readonly AVG_WINDOW_MS = 1_000;
  /** 2ms 에 걸쳐 키우고 줄인다(딸깍 소리 막기). */
  static readonly FADE_FRAMES = 96;
  /** 이보다 작은 pts 어긋남은 흔들림으로 보고 그대로 둔다. */
  static readonly PTS_TOL_US = 10_000;
  /** 이만큼까지 뒤로 뛴 pts 는 잃은 패킷으로 보고 조용함을 채운다. 넘으면 닻. */
  static readonly PTS_FILL_MAX_US = 200_000;
  static readonly MAX_ANCHORS = 16;

  targetMs: number;
  readonly capacity: number;
  private readonly buf: Float32Array;
  private head = 0; // 프레임 자리
  private size = 0; // 프레임 수
  /** 재생 중인지(아니면 목표까지 채우는 중). */
  playing = false;
  /** 버퍼 맨 앞 프레임의 pts(µs). 버퍼가 빈 적이 없으면 -1. */
  headPtsUs = -1;
  droppedFrames = 0;
  underruns = 0;
  driftFrames = 0;
  insertedFrames = 0;
  /** 잃은 패킷 자리에 채운 조용함(프레임, 셈). */
  filledFrames = 0;
  /** 채우지 않고 닻을 둔 pts 뜀 수와 마지막 뜀(µs, +면 앞으로). */
  ptsJumps = 0;
  lastJumpUs = 0;
  /** 다음 덩어리의 기대 pts(µs). 모르면 −1. */
  private tailPtsUs = -1;
  /** pts 닻: 맨 앞에서 몇 프레임 뒤에서 pts 가 무엇인지. 맨 앞이 닿으면 headPtsUs 를 맞춘다. */
  private readonly anchorAt = new Float64Array(AudioRegulator.MAX_ANCHORS);
  private readonly anchorPts = new Float64Array(AudioRegulator.MAX_ANCHORS);
  private anchorN = 0;
  private fadeIn = 0;
  // 1초 이동 평균(고리). pull 은 5ms 마다라 1초에 200칸.
  private readonly avgT = new Float64Array(1024);
  private readonly avgL = new Int32Array(1024);
  private avgHead = 0;
  private avgN = 0;
  private avgSum = 0;

  constructor(targetMs: number, readonly sampleRate = 48_000, readonly channels = 2, capacityMs = 2_000) {
    this.targetMs = targetMs;
    this.capacity = Math.trunc((sampleRate * capacityMs) / 1000);
    this.buf = new Float32Array(this.capacity * channels);
  }

  get levelMs(): number { return Math.trunc((this.size * 1000) / this.sampleRate); }
  get levelFrames(): number { return this.size; }

  /** 1초 이동 평균(ms). 창이 아직 0.9초가 안 차면 null. */
  get averageMs(): number | null {
    if (this.avgN === 0) return null;
    const first = this.avgT[this.avgHead]!;
    const last = this.avgT[(this.avgHead + this.avgN - 1) % this.avgT.length]!;
    if (last - first < (AudioRegulator.AVG_WINDOW_MS * 9) / 10) return null;
    return Math.trunc((Math.trunc(this.avgSum / this.avgN) * 1000) / this.sampleRate);
  }

  private frames(ms: number): number { return Math.trunc((this.sampleRate * ms) / 1000); }
  private us(frames: number): number { return Math.trunc((frames * 1_000_000) / this.sampleRate); }

  /** 디코딩한 PCM(채널 섞어 늘어놓음)을 넣는다. ptsUs 는 첫 프레임 시각. 몰려 와서 버렸으면 버린 ms. */
  /** [mayFill]: 바로 앞 패킷을 잃었다고 받는 길이 알렸다(WT). 그때만 pts 틈을 조용함으로 채운다 — raw 의 pts 흔들림(±1 덩어리)에 채우면 거짓 끊김·지연이 생긴다. */
  push(pcm: Float32Array, ptsUs: number, frameCount = pcm.length / this.channels, mayFill = false): number {
    const ch = this.channels;
    const n = frameCount;
    const R = AudioRegulator;
    let dropped = 0;
    if (this.size > 0 && this.tailPtsUs >= 0) {
      const gap = ptsUs - this.tailPtsUs;
      if (mayFill && gap >= R.PTS_TOL_US && gap <= R.PTS_FILL_MAX_US) this.fill(this.frames(gap / 1000));
      else if (gap >= R.PTS_TOL_US || gap <= -R.PTS_TOL_US) this.anchor(ptsUs, gap);
    }
    this.tailPtsUs = ptsUs + this.us(n);
    if (n > this.capacity - this.size) dropped += this.dropOldest(n - (this.capacity - this.size));
    const toCopy = Math.min(n, this.capacity);
    const skip = n - toCopy;
    if (this.size === 0) { this.headPtsUs = ptsUs + this.us(skip); this.anchorN = 0; }
    let w = (this.head + this.size) % this.capacity;
    for (let f = skip; f < n; f++) {
      for (let c = 0; c < ch; c++) this.buf[w * ch + c] = pcm[f * ch + c]!;
      w = (w + 1) % this.capacity;
    }
    this.size += toCopy;
    const over = this.targetMs + AudioRegulator.DROP_OVER_MS;
    if (this.levelMs > over) dropped += this.dropOldest(this.size - this.frames(this.targetMs));
    if (dropped > 0) this.fadeIn = AudioRegulator.FADE_FRAMES;
    return Math.trunc((dropped * 1000) / this.sampleRate);
  }

  /** 꼬리에 조용함 k 프레임(자리가 모자라면 있는 만큼). */
  private fill(k: number): void {
    const n = Math.min(k, this.capacity - this.size);
    if (n <= 0) return;
    const ch = this.channels;
    let w = (this.head + this.size) % this.capacity;
    for (let f = 0; f < n; f++) { this.buf.fill(0, w * ch, w * ch + ch); w = (w + 1) % this.capacity; }
    this.size += n;
    this.filledFrames += n;
  }

  /** 지금 꼬리(맨 앞에서 size 프레임 뒤)의 pts 가 ptsUs 다. 줄이 차 있으면 가장 오래된 닻을 지금 적용한다. */
  private anchor(ptsUs: number, gap: number): void {
    this.ptsJumps++;
    this.lastJumpUs = gap;
    if (this.anchorN === AudioRegulator.MAX_ANCHORS) this.applyFirstAnchor(0);
    this.anchorAt[this.anchorN] = this.size;
    this.anchorPts[this.anchorN] = ptsUs;
    this.anchorN++;
  }

  /** 맨 앞에서 k 프레임이 나갔다(냄·버림): pts 를 셈하고, 지난 닻이 있으면 그 닻으로 맞춘다. */
  private advance(k: number): void {
    this.headPtsUs += this.us(k);
    if (this.anchorN === 0) return;
    for (let i = 0; i < this.anchorN; i++) this.anchorAt[i] = this.anchorAt[i]! - k;
    while (this.anchorN > 0 && this.anchorAt[0]! <= 0) this.applyFirstAnchor(-this.anchorAt[0]!);
  }

  /** 첫 닻을 적용한다: 맨 앞이 닻에서 past 프레임 지났다. */
  private applyFirstAnchor(past: number): void {
    this.headPtsUs = this.anchorPts[0]! + this.us(past);
    for (let i = 1; i < this.anchorN; i++) { this.anchorAt[i - 1] = this.anchorAt[i]!; this.anchorPts[i - 1] = this.anchorPts[i]!; }
    this.anchorN--;
  }

  private dropOldest(n: number): number {
    const k = Math.min(Math.max(n, 0), this.size);
    this.head = (this.head + k) % this.capacity;
    this.size -= k;
    this.advance(k);
    this.droppedFrames += k;
    return k;
  }

  /** 다 비운다(디코더를 다시 만들었거나 탭이 멈췄다 돌아옴). 앱에는 없다 — 웹에서 AudioContext 가 멈췄다 이어질 때 쓴다. 버린 것으로 센다. */
  flush(): void {
    this.droppedFrames += this.size;
    this.head = 0; this.size = 0;
    this.playing = false;
    this.headPtsUs = -1;
    this.tailPtsUs = -1;
    this.anchorN = 0;
    this.clearAverage();
  }

  /** 재생 중인데 다음 n 프레임을 다 줄 수 없다(이대로 pull 하면 underrun). */
  shortFor(n: number): boolean {
    return this.playing && this.size < n + Math.max(1, Math.trunc(n * AudioRegulator.DRIFT_MAX));
  }

  /** out 을 가득 채운다. nowMs 는 이동 평균의 시계. */
  pull(out: Float32Array, nowMs: number): void {
    const R = AudioRegulator;
    const ch = this.channels;
    const n = out.length / ch;
    if (!this.playing) {
      if (this.size >= this.frames(this.targetMs)) {
        this.playing = true;
        this.fadeIn = R.FADE_FRAMES;
        this.clearAverage();
      } else {
        out.fill(0);
        return;
      }
    }
    this.recordLevel(nowMs);
    let consume = n;
    const avg = this.averageMs;
    if (avg !== null) {
      const step = Math.max(1, Math.trunc(n * R.DRIFT_MAX));
      if (avg - this.targetMs >= R.DRIFT_MS) consume = n + step;
      else if (avg - this.targetMs <= -R.DRIFT_MS) consume = n - step;
    }
    if (this.size < consume) {
      // 비었다: 있는 만큼 줄여 내고 조용함.
      const k = this.size;
      for (let f = 0; f < k; f++) this.copyFrame((this.head + f) % this.capacity, out, f);
      const fk = Math.min(R.FADE_FRAMES, k);
      for (let f = 0; f < fk; f++) this.scaleFrame(out, k - 1 - f, f / R.FADE_FRAMES);
      out.fill(0, k * ch);
      this.head = (this.head + k) % this.capacity;
      this.advance(k);
      this.size = 0;
      this.underruns++;
      this.playing = false;
      this.clearAverage();
      return;
    }
    if (consume === n) {
      for (let f = 0; f < n; f++) this.copyFrame((this.head + f) % this.capacity, out, f);
    } else {
      // 선형 보간으로 consume 프레임을 n 프레임에 맞춘다(0.5% 이하라 들리지 않는다).
      const den = Math.max(n - 1, 1);
      for (let f = 0; f < n; f++) {
        const pos = (f * (consume - 1)) / den;
        const i0 = Math.trunc(pos);
        const i1 = Math.min(i0 + 1, consume - 1);
        const t = pos - i0;
        const a = ((this.head + i0) % this.capacity) * ch;
        const b = ((this.head + i1) % this.capacity) * ch;
        for (let c = 0; c < ch; c++) out[f * ch + c] = this.buf[a + c]! * (1 - t) + this.buf[b + c]! * t;
      }
      this.driftFrames += consume - n;
    }
    this.head = (this.head + consume) % this.capacity;
    this.size -= consume;
    this.advance(consume);
    if (this.fadeIn > 0) {
      const k = Math.min(this.fadeIn, n);
      const done = R.FADE_FRAMES - this.fadeIn;
      for (let f = 0; f < k; f++) this.scaleFrame(out, f, (done + f) / R.FADE_FRAMES);
      this.fadeIn -= k;
    }
  }

  /** 소리가 늦다: 목표보다 더 쌓인 몫(1초 평균 기준) 안에서 ms 만큼 버린다. 20ms 도 안 되면 그대로. 버린 ms. */
  dropForSync(ms: number): number {
    const avg = this.averageMs;
    const avgFrames = avg !== null ? this.frames(avg) : this.size;
    const want = Math.min(this.frames(ms), avgFrames - this.frames(this.targetMs), this.size - this.frames(this.targetMs));
    if (want < this.frames(AudioRegulator.AV_MIN_FIX_MS)) return 0;
    const k = this.dropOldest(want);
    if (k > 0) this.fadeIn = AudioRegulator.FADE_FRAMES;
    return Math.trunc((k * 1000) / this.sampleRate);
  }

  /** 소리가 이르다(영상이 늦다): 소리 앞에 조용함을 끼운다(최대 500ms). 끼운 ms. */
  insertForSync(ms: number): number {
    const k = Math.min(this.frames(ms), this.frames(AudioRegulator.AV_MAX_INSERT_MS), this.capacity - this.size);
    if (k <= 0) return 0;
    const ch = this.channels;
    this.head = (((this.head - k) % this.capacity) + this.capacity) % this.capacity;
    for (let f = 0; f < k; f++) { const p = ((this.head + f) % this.capacity) * ch; this.buf.fill(0, p, p + ch); }
    this.size += k;
    this.headPtsUs -= this.us(k);
    for (let i = 0; i < this.anchorN; i++) this.anchorAt[i] = this.anchorAt[i]! + k;
    this.insertedFrames += k;
    return Math.trunc((k * 1000) / this.sampleRate);
  }

  private recordLevel(nowMs: number): void {
    const cap = this.avgT.length;
    if (this.avgN === cap) { this.avgSum -= this.avgL[this.avgHead]!; this.avgHead = (this.avgHead + 1) % cap; this.avgN--; }
    const w = (this.avgHead + this.avgN) % cap;
    this.avgT[w] = nowMs; this.avgL[w] = this.size; this.avgSum += this.size; this.avgN++;
    while (this.avgN > 0 && nowMs - this.avgT[this.avgHead]! > AudioRegulator.AVG_WINDOW_MS) {
      this.avgSum -= this.avgL[this.avgHead]!;
      this.avgHead = (this.avgHead + 1) % cap;
      this.avgN--;
    }
  }

  private clearAverage(): void { this.avgHead = 0; this.avgN = 0; this.avgSum = 0; }

  private copyFrame(from: number, out: Float32Array, to: number): void {
    const ch = this.channels;
    for (let c = 0; c < ch; c++) out[to * ch + c] = this.buf[from * ch + c]!;
  }

  private scaleFrame(out: Float32Array, f: number, g: number): void {
    const ch = this.channels;
    for (let c = 0; c < ch; c++) out[f * ch + c] = out[f * ch + c]! * g;
  }
}

/** window 동안의 최솟값을 반 창씩 굴려 본다(앱 SlidingMin). */
export class SlidingMin {
  private cur = Infinity;
  private prev = Infinity;
  private since = -Infinity;
  constructor(private readonly window: number) {}
  add(v: number, now: number): void {
    if (this.since === -Infinity) this.since = now;
    if (now - this.since >= this.window / 2) { this.prev = this.cur; this.cur = Infinity; this.since = now; }
    if (v < this.cur) this.cur = v;
  }
  get(): number | null { const m = Math.min(this.cur, this.prev); return m === Infinity ? null : m; }
  reset(): void { this.cur = Infinity; this.prev = Infinity; this.since = -Infinity; }
}

/**
 * 소리·영상 차이(앱 AvSync). 흐름마다 "도착 시각 − pts" 의 최솟값을 기준으로 삼아, 각 흐름의 늦음 = 실제 시각 − (pts + 기준),
 * av_diff = 소리 늦음 − 영상 늦음. 최솟값은 10초 창으로 굴린다. 시각은 모두 µs(같은 시계).
 */
export class AvSync {
  static readonly VIDEO_GAP_US = 200_000;
  static readonly VIDEO_SETTLE_US = 1_000_000;
  static readonly VIDEO_LATE_SPREAD_US = 100_000;

  private readonly audio: SlidingMin;
  private readonly video: SlidingMin;
  private videoLateUs: number | null = null;
  /** 마지막 diffMs 의 두 몫(소리 늦음, 영상 늦음 ms). */
  lastParts: [number, number] | null = null;
  private lastDrawnUs = 0;
  private lastGapEndUs = -1e15;
  private readonly lateT: number[] = [];
  private readonly lateV: number[] = [];

  constructor(windowUs = 10_000_000) {
    this.audio = new SlidingMin(windowUs);
    this.video = new SlidingMin(windowUs);
  }

  onAudioPacket(ptsUs: number, arrivalUs: number): void { this.audio.add(arrivalUs - ptsUs, arrivalUs); }
  onVideoPacket(ptsUs: number, arrivalUs: number): void { this.video.add(arrivalUs - ptsUs, arrivalUs); }

  /** 영상 프레임 하나를 화면에 냈다. */
  onVideoDrawn(ptsUs: number, drawnUs: number): void {
    if (this.lastDrawnUs > 0 && drawnUs - this.lastDrawnUs >= AvSync.VIDEO_GAP_US) this.lastGapEndUs = drawnUs;
    this.lastDrawnUs = drawnUs;
    const off = this.video.get();
    if (off === null) return;
    const late = drawnUs - (ptsUs + off);
    this.videoLateUs = late;
    this.lateT.push(drawnUs); this.lateV.push(late);
    while (this.lateT.length > 0 && drawnUs - this.lateT[0]! > AvSync.VIDEO_SETTLE_US) { this.lateT.shift(); this.lateV.shift(); }
  }

  /** 영상이 멀쩡한지: 200ms 안에 그렸고, 200ms 넘는 빈틈이 끝난 지 1초가 지났고, 지난 1초 늦음이 100ms 안에서 고르다. */
  videoHealthy(nowUs: number): boolean {
    return this.lastDrawnUs > 0 && nowUs - this.lastDrawnUs < AvSync.VIDEO_GAP_US &&
      nowUs - this.lastGapEndUs >= AvSync.VIDEO_SETTLE_US && this.videoLateSteady();
  }

  private videoLateSteady(): boolean {
    if (this.lateV.length === 0) return true;
    let lo = Infinity, hi = -Infinity;
    for (const v of this.lateV) { if (v < lo) lo = v; if (v > hi) hi = v; }
    return hi - lo <= AvSync.VIDEO_LATE_SPREAD_US;
  }

  /** 지금 들리는 소리의 pts 로 av_diff(ms, +면 소리가 늦다). 아직 모르면 null. */
  diffMs(audioPlayingPtsUs: number, nowUs: number): number | null {
    const off = this.audio.get();
    if (off === null) return null;
    const v = this.videoLateUs;
    if (v === null) return null;
    const a = nowUs - (audioPlayingPtsUs + off);
    this.lastParts = [Math.trunc(a / 1000), Math.trunc(v / 1000)];
    return Math.trunc((a - v) / 1000);
  }
}

export type AvFix = { kind: "drop"; ms: number } | { kind: "insert"; ms: number };

/**
 * 소리·영상 차이를 언제 얼마나 고칠지(앱 AvJudge).
 * - 기준(av_base): 소리 시작 3~13초의 중앙값. 기준 전엔 고치지 않는다.
 * - 넘침 = av_diff − 기준. |넘침| ≥ 200ms 가 3초 이어지면 고친다(+ 버림, − 조용함 끼움 ≤500ms). 영상이 멈췄거나 막 풀렸으면 보지 않는다.
 * - 고친 3초 뒤에도 안 돌아왔으면 다음 간격을 두 배(3→…→30초), 돌아왔으면 3초로.
 */
export class AvJudge {
  static readonly LIMIT_MS = 200;
  static readonly HOLD_MS = 3_000;
  static readonly CHECK_AFTER_MS = 3_000;
  static readonly MIN_INTERVAL_MS = 3_000;
  static readonly MAX_INTERVAL_MS = 30_000;
  static readonly MIN_SETTLE_SAMPLES = 20;

  baseMs: number | null = null;
  intervalMs = AvJudge.MIN_INTERVAL_MS;
  lastExcessMs: number | null = null;
  private readonly settle: number[] = [];
  private holdSince = -1;
  private lastFixAt = -1e15;
  private verified = true;

  constructor(private readonly settleFromMs = 3_000, private readonly settleToMs = 13_000) {}

  /** 소리 쪽 늘 있는 지연이 deltaMs 만큼 바뀌었다(목표·출력 버퍼). 기준을 같이 옮긴다. */
  shiftBase(deltaMs: number): void {
    if (this.baseMs !== null) this.baseMs += deltaMs;
    else for (let i = 0; i < this.settle.length; i++) this.settle[i] = this.settle[i]! + deltaMs;
  }

  /** av_diff 표본 하나. sinceStartMs 는 소리 시작부터. 고칠 때만 Fix. */
  onSample(diffMs: number, nowMs: number, sinceStartMs: number, videoHealthy: boolean): AvFix | null {
    const J = AvJudge;
    const base = this.baseMs;
    if (base === null) {
      if (sinceStartMs >= this.settleFromMs && sinceStartMs < this.settleToMs && videoHealthy) this.settle.push(diffMs);
      if (sinceStartMs >= this.settleToMs && this.settle.length >= J.MIN_SETTLE_SAMPLES) {
        const s = this.settle.slice().sort((a, b) => a - b);
        this.baseMs = s[Math.trunc(s.length / 2)]!;
      }
      return null;
    }
    const excess = diffMs - base;
    this.lastExcessMs = excess;
    if (!videoHealthy) { this.holdSince = -1; return null; }
    if (!this.verified && nowMs - this.lastFixAt >= J.CHECK_AFTER_MS) {
      this.verified = true;
      this.intervalMs = Math.abs(excess) < J.LIMIT_MS ? J.MIN_INTERVAL_MS : Math.min(this.intervalMs * 2, J.MAX_INTERVAL_MS);
    }
    if (Math.abs(excess) < J.LIMIT_MS) {
      this.holdSince = -1;
      if (this.verified) this.intervalMs = J.MIN_INTERVAL_MS;
      return null;
    }
    if (this.holdSince < 0) this.holdSince = nowMs;
    if (nowMs - this.holdSince < J.HOLD_MS || nowMs - this.lastFixAt < this.intervalMs) return null;
    this.holdSince = -1;
    this.lastFixAt = nowMs;
    this.verified = false;
    return excess > 0 ? { kind: "drop", ms: excess } : { kind: "insert", ms: Math.min(-excess, AudioRegulator.AV_MAX_INSERT_MS) };
  }
}
