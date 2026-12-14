// 늦게 붙은 시청자의 따라잡기. 앱 stats/GopCatchup.kt 와 같은 셈(같은 시험 값, test/catchup.test.ts).
// 중계기는 붙을 때 마지막 키프레임부터의 GOP(최대 2.5초 지난 장면)를 먼저 보낸다. 디코더가 그것을 빨리 풀고, 들어온 것 중 가장 새 프레임과
// 두 프레임(34ms) 안으로 붙으면 따라잡은 것이다. 결과: 첫 출력부터 따라잡기까지의 시간·출력 수, 그 사이 출력이 지난 pts 폭(span — 중계기
// STATS 의 gop_ms 와 견준다), 가장 많이 밀렸던 양. 로그 줄: `Decoder catchup ms= frames= span_ms= backlog_max_ms=`.

export interface CatchupResult { ms: number; frames: number; spanMs: number; backlogMaxMs: number }

export class GopCatchup {
  private newestInUs = Number.NEGATIVE_INFINITY;
  private firstOutMs = -1;
  private firstOutUs = 0;
  private outs = 0;
  private backlogMaxUs = 0;
  result: CatchupResult | null = null;

  constructor(private readonly closeUs = 34_000) {}

  onInput(ptsUs: number): void {
    if (ptsUs > this.newestInUs) this.newestInUs = ptsUs;
  }

  /** 출력 하나(그리기 전에 덮인 것도 [count] 로 센다). 따라잡은 그 출력에서 결과를 내고, 그 뒤로는 null. 시각은 ms(소수 가능). */
  onOutput(ptsUs: number, nowMs: number, count = 1): CatchupResult | null {
    if (this.result) return null;
    if (this.firstOutMs < 0) { this.firstOutMs = nowMs; this.firstOutUs = ptsUs; }
    this.outs += count;
    const behind = this.newestInUs - ptsUs;
    if (behind > this.backlogMaxUs) this.backlogMaxUs = behind;
    if (behind > this.closeUs) return null;
    this.result = {
      ms: Math.trunc(nowMs - this.firstOutMs), frames: this.outs,
      spanMs: Math.trunc((ptsUs - this.firstOutUs) / 1000), backlogMaxMs: Math.trunc(this.backlogMaxUs / 1000),
    };
    return this.result;
  }

  /** 새 영상(세션 메타)이면 처음부터. */
  reset(): void {
    this.newestInUs = Number.NEGATIVE_INFINITY; this.firstOutMs = -1; this.firstOutUs = 0; this.outs = 0; this.backlogMaxUs = 0; this.result = null;
  }
}
