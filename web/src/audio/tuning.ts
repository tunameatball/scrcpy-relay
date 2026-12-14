// 소리 흔들림 목표 맞추기. 앱 android/.../audio/AudioTuning.kt 를 상수·분기 그대로 옮겼다.
// 정수 나눗셈은 Kotlin 처럼 0 쪽으로 자른다(Math.trunc). 시험: web/test/audio.test.ts, 리플레이는 web/test/replay.test.ts.

/** 정렬된 n 개에서 ⌊(n−1)·pct/100⌋ 번째(앱 Quantile). */
export function quantileIndex(n: number, pct: number): number {
  return Math.trunc(((n - 1) * pct) / 100);
}

export function quantileOfInts(v: readonly number[], pct: number): number | null {
  if (v.length === 0) return null;
  const s = Array.from(v).sort((a, b) => a - b);
  return s[quantileIndex(s.length, pct)]!;
}

export interface TargetChange { fromMs: number; toMs: number; why: string }

const NEVER = -1e15;

/**
 * 흔들림 목표 버퍼(앱 TargetController).
 * - 시작 Wi-Fi 50·셀룰러 70. underrun 이면 +20(2초에 한 번), 천장 200. 그 underrun 의 빈틈이 200ms 를 넘으면(멈춤) 올리지 않는다.
 * - 30초 동안 underrun 이 없으면 −10(30초에 한 번), 바닥 40. 도착 간격 p95×1.2 아래로는 내리지 않는다.
 * - 배운 바닥: 목표 T 에서 underrun 으로 올렸으면 T+10 아래로 내리지 않는다. 5분마다 −10 풀리고, 3분 동안 80ms 넘는 빈틈이 없으면 없앤다.
 */
export class TargetController {
  static readonly INIT_WIFI_MS = 50;
  static readonly INIT_CELL_MS = 70;
  static readonly FLOOR_MS = 40;
  static readonly CEIL_MS = 200;
  static readonly UP_STEP_MS = 20;
  static readonly DOWN_STEP_MS = 10;
  static readonly UP_COOLDOWN_MS = 2_000;
  static readonly STABLE_MS = 30_000;
  static readonly GAP_FACTOR = 1.2;
  static readonly LEARN_ABOVE_MS = 10;
  static readonly LEARN_HOLD_MS = 300_000;
  static readonly LEARN_QUIET_MS = 180_000;
  static readonly SPIKE_GAP_MS = 80;

  targetMs: number;
  /** underrun 으로 배운 바닥(0 이면 없음). */
  learnedFloorMs = 0;
  private lastUp = NEVER;
  private lastUnderrun = NEVER;
  private lastDown = NEVER;
  private lastLearn = NEVER;
  private lastSpike = NEVER;
  private started = false;

  constructor(
    initialMs: number,
    private readonly learnAboveMs = TargetController.LEARN_ABOVE_MS,
    private readonly learnHoldMs = TargetController.LEARN_HOLD_MS,
    private readonly learnQuietMs = TargetController.LEARN_QUIET_MS,
  ) {
    this.targetMs = clamp(initialMs, TargetController.FLOOR_MS, TargetController.CEIL_MS);
  }

  /** 망 종류(navigator.connection.type)로 시작 목표. 모르면 셀룰러 값. */
  static initialFor(netType: string | undefined): number {
    return netType === "wifi" || netType === "ethernet" ? TargetController.INIT_WIFI_MS : TargetController.INIT_CELL_MS;
  }

  /** underrun 을 셀 때. recentGapMaxMs 는 그 underrun 을 만든 빈틈(모르면 null). 올렸으면 Change. */
  onUnderrun(nowMs: number, recentGapMaxMs: number | null = null): TargetChange | null {
    const T = TargetController;
    if (recentGapMaxMs !== null && recentGapMaxMs > T.CEIL_MS) return null;
    this.lastUnderrun = nowMs;
    if (nowMs - this.lastUp < T.UP_COOLDOWN_MS || this.targetMs >= T.CEIL_MS) return null;
    this.lastUp = nowMs;
    this.learnedFloorMs = Math.max(this.learnedFloorMs, Math.min(this.targetMs + this.learnAboveMs, T.CEIL_MS));
    this.lastLearn = nowMs;
    return this.set(this.targetMs + T.UP_STEP_MS, "up_underrun");
  }

  /** 자주(250ms 마다) 부른다. gapP95Ms 는 최근 도착 간격 p95, gapMaxMs 는 지난 부름 뒤 간격 최대(모르면 null). */
  tick(nowMs: number, gapP95Ms: number | null, gapMaxMs: number | null = null): TargetChange | null {
    const T = TargetController;
    if (!this.started) { this.started = true; this.lastUnderrun = nowMs; this.lastDown = nowMs; }
    if (gapMaxMs !== null && gapMaxMs >= T.SPIKE_GAP_MS) this.lastSpike = nowMs;
    if (this.learnedFloorMs > 0 && nowMs - Math.max(this.lastSpike, this.lastLearn) >= this.learnQuietMs) this.learnedFloorMs = 0;
    if (this.learnedFloorMs > 0 && nowMs - this.lastLearn >= this.learnHoldMs) {
      this.lastLearn = nowMs;
      this.learnedFloorMs = this.learnedFloorMs - T.DOWN_STEP_MS <= T.FLOOR_MS ? 0 : this.learnedFloorMs - T.DOWN_STEP_MS;
    }
    const gapFloor = gapP95Ms !== null ? Math.ceil(gapP95Ms * T.GAP_FACTOR) : 0;
    const floor = Math.max(T.FLOOR_MS, Math.min(gapFloor, T.CEIL_MS));
    if (this.targetMs < floor) return this.set(floor, "up_gap");
    const downTo = Math.max(floor, this.learnedFloorMs);
    if (nowMs - this.lastUnderrun >= T.STABLE_MS && nowMs - this.lastDown >= T.STABLE_MS && this.targetMs > downTo) {
      this.lastDown = nowMs;
      return this.set(Math.max(this.targetMs - T.DOWN_STEP_MS, downTo), "down_stable");
    }
    return null;
  }

  private set(ms: number, why: string): TargetChange | null {
    const to = clamp(ms, TargetController.FLOOR_MS, TargetController.CEIL_MS);
    if (to === this.targetMs) return null;
    const c = { fromMs: this.targetMs, toMs: to, why };
    this.targetMs = to;
    return c;
  }
}

/** 최근 windowMs 의 소리 패킷 도착 간격(앱 GapWindow). 고정 고리라 넣을 때 할당이 없다. */
export class GapWindow {
  private readonly t: Float64Array;
  private readonly g: Int32Array;
  private head = 0;
  private n = 0;

  constructor(private readonly windowMs = 10_000, capacity = 4096) {
    this.t = new Float64Array(capacity);
    this.g = new Int32Array(capacity);
  }

  add(nowMs: number, gapMs: number): void {
    const cap = this.t.length;
    if (this.n === cap) { this.head = (this.head + 1) % cap; this.n--; }
    const w = (this.head + this.n) % cap;
    this.t[w] = nowMs; this.g[w] = gapMs; this.n++;
    while (this.n > 0 && nowMs - this.t[this.head]! > this.windowMs) { this.head = (this.head + 1) % cap; this.n--; }
  }

  /** 마지막 패킷 도착 시각(ms). 없으면 null. */
  lastAt(): number | null {
    return this.n === 0 ? null : this.t[(this.head + this.n - 1) % this.t.length]!;
  }

  /** sinceMs 뒤 간격 최대. 없으면 null. */
  maxSince(sinceMs: number): number | null {
    let m: number | null = null;
    const cap = this.t.length;
    for (let i = 0; i < this.n; i++) {
      const k = (this.head + i) % cap;
      if (this.t[k]! >= sinceMs) m = Math.max(m ?? 0, this.g[k]!);
    }
    return m;
  }

  /** 표본이 minSamples 보다 적으면 null. */
  p95(minSamples = 50): number | null {
    if (this.n < minSamples) return null;
    const a = new Int32Array(this.n);
    for (let i = 0; i < this.n; i++) a[i] = this.g[(this.head + i) % this.t.length]!;
    a.sort();
    return a[quantileIndex(this.n, 95)]!;
  }
}

/**
 * 출력 버퍼 크기(앱 TrackBuffer). 웹에서는 워클릿 안의 출력 고리가 AudioTrack 큐 몫을 맡는다:
 * 용량 100ms, 처음 쓰는 크기 max(20ms, 2×burst), 출력 고리가 비면 두 배씩 용량까지. burst 는 오디오 스레드가 한 번에 몰아 부르는 양(잰 값).
 */
export const TrackBuffer = {
  CAPACITY_MS: 100,
  LOW_LATENCY_MS: 20,
  /** hold 문턱의 위(앱 0.6.0 의 고정값). */
  HOLD_MAX_MS: 20,

  capacityFrames(sampleRate: number, minBufFrames: number): number {
    return Math.max(minBufFrames, Math.trunc((sampleRate * TrackBuffer.CAPACITY_MS) / 1000));
  },

  /** 처음 쓸 크기(프레임). perf 1 = 저지연. 웹은 늘 1 로 부른다. */
  initialFrames(perf: number, sampleRate: number, burstFrames: number | null, capacity: number): number {
    if (perf !== 1) return capacity;
    return Math.min(Math.max(Math.trunc((sampleRate * TrackBuffer.LOW_LATENCY_MS) / 1000), 2 * (burstFrames ?? 0)), capacity);
  },

  /** 출력이 비었으면 다음 크기. 이미 용량이면 null. */
  onUnderrun(current: number, capacity: number): number | null {
    return current >= capacity ? null : Math.min(current * 2, capacity);
  },

  /**
   * 조절기가 비어 갈 때 출력 큐가 이만큼(프레임) 넘게 남았으면 조용함을 넣지 않고 기다린다(앱 0.6.2 hold).
   * max(burst 2개, 덩어리 2개) 를 20ms 로 묶고, 쓰는 크기 − 한 덩어리를 넘지 않게, 적어도 한 덩어리.
   */
  holdMinFrames(bufFrames: number, burstFrames: number | null, chunkFrames: number, sampleRate = 48_000): number {
    let v = Math.max(2 * (burstFrames ?? 0), 2 * chunkFrames);
    v = Math.min(v, Math.trunc((sampleRate * TrackBuffer.HOLD_MAX_MS) / 1000));
    v = Math.min(v, bufFrames - chunkFrames);
    return Math.max(v, chunkFrames);
  },
};

/**
 * underrun 이 '덮을 수 있는 흔들림' 인지 '멈춤' 인지(앱 UnderrunJudge). underrun 뒤 첫 패킷이 오면 그 사이 가장 긴 간격으로,
 * 1초가 넘도록 안 오면 멈춤(Number.MAX_SAFE_INTEGER)으로 본다.
 */
export class UnderrunJudge {
  static readonly STALL = 2_147_483_647; // Kotlin Int.MAX_VALUE
  private pendingAt = -1;

  constructor(private readonly giveUpMs = 1_000) {}

  onUnderrun(nowMs: number): void { if (this.pendingAt < 0) this.pendingAt = nowMs; }

  /** 판단이 섰으면 [underrun 시각, 빈틈 ms], 아직이면 null. */
  poll(nowMs: number, lastArrivalMs: number | null, gapMaxSince: (since: number) => number | null): [number, number] | null {
    const at = this.pendingAt;
    if (at < 0) return null;
    if (lastArrivalMs !== null && lastArrivalMs > at) {
      this.pendingAt = -1;
      return [at, gapMaxSince(at) ?? 0];
    }
    if (nowMs - at > this.giveUpMs) { this.pendingAt = -1; return [at, UnderrunJudge.STALL]; }
    return null;
  }
}

function clamp(v: number, lo: number, hi: number): number {
  return v < lo ? lo : v > hi ? hi : v;
}
