// 늦게 붙은 시청자의 따라잡기. 앱 stats/GopCatchup.kt 와 같은 셈(같은 시험 값).
// 중계기는 붙을 때 마지막 키프레임부터의 GOP(최대 키 간격만큼 지난 장면)를 먼저 보낸다. 디코더가 그것을 빨리 풀고, 들어온 것 중 가장 새 프레임과
// 두 프레임(34ms) 안으로 붙으면 따라잡은 것이다. 결과: 첫 출력부터 따라잡기까지의 시간·출력 수, 그 사이 출력이 지난 pts 폭(span — 중계기
// STATS 의 gop_ms 와 견준다), 가장 많이 밀렸던 양. 로그 줄: `Decoder catchup ms= frames= span_ms= backlog_max_ms= skip_n= why=`.
//
// 처음 붙을 때 그리기: 중계기는 GOP 를 한꺼번에가 아니라 실시간보다 빠르게 나눠 보낸다. 다 그리면 빨리감기처럼 보이고, "가장 새 입력과 가까움"
// 만으로는 GOP 를 받는 중인지 모른다 — 받은 pts 가 벽시계보다 빨리 느는지(받는 빠르기)를 함께 본다. [draw] 가 디코더 출력마다 정한다:
//   1. 첫 출력(GOP 의 키)은 그린다 — 첫 화면을 늦추지 않는다.
//   2. 받는 빠르기(최근 FAST_WIN_MS 안 입력의 pts 폭 ÷ 지난 시간)가 FAST_RATIO 를 넘거나(GOP 를 받는 중), 가장 새 입력보다 closeUs 넘게
//      뒤인 출력은 디코드만, 그리지 않는다(skip_n). 창이 FAST_WIN_MS/2 보다 짧으면 받는 중으로 본다.
//   3. 둘 다 아니게 된 출력부터 그린다(why=done). 첫 출력에서 maxSkipMs 가 지나면 그만 거르고 그린다(why=timeout).
//   4. 거른 출력은 마지막 하나를 붙들어 둔다([HeldOutput]). 따라잡기 전에 입력도 출력도 IDLE_MS 동안 없으면 그것을 그린다([idle]). 화면이 멈춰 있으면
//      출력이 더 오지 않아 2·3 만으로는 첫 키(지난 장면)가 그대로 남는다. 따라잡기는 끝내지 않는다: GOP 중간에 망이 멈춘 것일 수 있다.
// 다시 맞추기의 ResyncGate 는 닿을 pts 를 미리 알아야 해서 여기 쓰지 못한다(처음 붙을 때는 GOP 가 어디까지인지 모른다).
// 규칙과 값의 까닭은 protocol/PROTOCOL.md "Late-join catch-up", 시험 값은 protocol/catchup_vectors.json(앱과 같은 파일).
export const FAST_WIN_MS = 400, FAST_RATIO = 1.2, IDLE_MS = 80;

export interface CatchupResult { ms: number; frames: number; spanMs: number; backlogMaxMs: number }

export class GopCatchup {
  private newestInUs = Number.NEGATIVE_INFINITY;
  private firstOutMs = -1;
  private firstOutUs = 0;
  private outs = 0;
  private backlogMaxUs = 0;
  /** 최근 입력 [받은 때 ms, pts us](받는 빠르기). */
  private ins: [number, number][] = [];
  /** 마지막 입력·출력의 때(쉼 재기). */
  private lastMs = 0;
  /** 거른 뒤 아직 아무것도 그리지 않았다(붙든 출력이 화면보다 새것이다). */
  private skipped = false;
  result: CatchupResult | null = null;
  /** 처음 붙을 때 그리지 않은 출력 수. */
  skipN = 0;
  /** 따라잡기를 끝낸 까닭: done(붙음)·timeout(maxSkipMs). 끝나기 전은 "". */
  why = "";

  constructor(private readonly closeUs = 34_000, private readonly maxSkipMs = 5_000) {}

  /** 받은 입력. nowMs 를 주면 받는 빠르기([draw])와 쉼([idle])에도 센다. */
  onInput(ptsUs: number, nowMs = -1): void {
    if (ptsUs > this.newestInUs) this.newestInUs = ptsUs;
    if (nowMs >= 0) this.lastMs = nowMs;
    if (nowMs >= 0 && !this.result) { this.ins.push([nowMs, ptsUs]); if (this.ins.length > 256) this.ins.shift(); }
  }

  /** GOP 를 받는 중인가: 최근 FAST_WIN_MS 안 입력의 pts 가 벽시계보다 FAST_RATIO 배 넘게 빨리 늘었다(창이 짧으면 받는 중으로 본다). */
  private fast(nowMs: number): boolean {
    const w = this.ins;
    while (w.length && nowMs - w[0]![0] > FAST_WIN_MS) w.shift();
    if (!w.length) return false;
    const span = nowMs - w[0]![0];
    return span < FAST_WIN_MS / 2 || (w[w.length - 1]![1] - w[0]![1]) / 1000 > FAST_RATIO * span;
  }

  private finish(ptsUs: number, nowMs: number, why: string): void {
    this.why = why;
    this.ins = [];
    this.result = {
      ms: Math.trunc(nowMs - this.firstOutMs), frames: this.outs,
      spanMs: Math.trunc((ptsUs - this.firstOutUs) / 1000), backlogMaxMs: Math.trunc(this.backlogMaxUs / 1000),
    };
  }

  /** 출력 하나를 세고 그릴지 정한다(위 규칙). 시각은 ms(소수 가능). 따라잡기가 끝난 뒤는 늘 true. */
  draw(ptsUs: number, nowMs: number): boolean {
    this.lastMs = nowMs;
    this.skipped = !this.decide(ptsUs, nowMs);
    if (this.skipped) this.skipN++;
    return !this.skipped;
  }

  /** 새 입력·출력이 없는 동안 되풀이해 부른다. true 면 붙든 마지막 출력을 지금 그린다(한 번만. 그렸으니 skip_n 에서 뺀다). */
  idle(nowMs: number): boolean {
    if (this.result || !this.skipped || nowMs - this.lastMs < IDLE_MS) return false;
    this.skipped = false;
    this.skipN--;
    return true;
  }

  private decide(ptsUs: number, nowMs: number): boolean {
    if (this.result) return true;
    const first = this.firstOutMs < 0;
    if (first) { this.firstOutMs = nowMs; this.firstOutUs = ptsUs; }
    this.outs++;
    const behind = this.newestInUs - ptsUs;
    if (behind > this.backlogMaxUs) this.backlogMaxUs = behind;
    if (behind <= this.closeUs && !this.fast(nowMs)) { this.finish(ptsUs, nowMs, "done"); return true; }
    if (first) return true;
    if (nowMs - this.firstOutMs < this.maxSkipMs) return false;
    this.finish(ptsUs, nowMs, "timeout");
    return true;
  }

  /** 새 영상(세션 메타)이면 처음부터. */
  reset(): void {
    this.newestInUs = Number.NEGATIVE_INFINITY; this.firstOutMs = -1; this.firstOutUs = 0; this.outs = 0; this.backlogMaxUs = 0; this.result = null;
    this.skipN = 0; this.why = ""; this.ins = []; this.lastMs = 0; this.skipped = false;
  }
}

/** 거른 출력 가운데 마지막 하나. 새것을 붙들면 앞의 것을 놓는다. 꺼내거나 놓은 것은 다시 놓지 않는다. */
export class HeldOutput<T> {
  private v: T | null = null;

  constructor(private readonly free: (v: T) => void) {}

  get empty(): boolean { return this.v === null; }

  hold(v: T): void { this.drop(); this.v = v; }

  /** 그리려고 꺼낸다: 이제 부른 쪽이 놓는다. */
  take(): T | null { const v = this.v; this.v = null; return v; }

  drop(): void { const v = this.take(); if (v !== null) this.free(v); }
}
