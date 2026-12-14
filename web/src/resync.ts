// 따라잡기 그리기 규칙(다시 맞추기, PROTOCOL.md "다시 맞추기", 공용 표 protocol/resync_vectors.json 의 render — 앱 Kotlin 과 같은 표).
// 디코더 출력마다:
//   1. 목표가 있고 pts < 목표 → 디코드만, 그리지 않는다(catchup).
//   2. 아니고 pts ≤ 마지막으로 그린 pts → 그리지 않는다(old: 다시 맞춘 GOP 의 앞부분이 이미 그린 화면보다 이르다).
//   3. 그 밖 그린다(render). 목표가 있었으면 여기서 따라잡기 끝(render_done).
// 목표는 RESYNC 를 보낼 때 그때까지 받은 가장 늦은 pts. 세션 메타(새 영상)면 둘 다 비운다. 목표에 timeoutMs 안에 닿지 못하면 버린다.

export type RenderVerdict = "catchup" | "old" | "render" | "render_done";

export class ResyncGate {
  private target = -1;
  private lastDrawn = -1;
  private since = 0;
  /** 이번 따라잡기에서 그리지 않은 수(로그). */
  catchupN = 0;
  oldN = 0;

  constructor(private readonly timeoutMs = 5000) {}

  get active(): boolean { return this.target >= 0; }

  /** RESYNC 를 보낼 때: 그때까지 받은 가장 늦은 pts 를 목표로. */
  catchup(targetPts: number, nowMs = 0): void {
    this.target = targetPts;
    this.since = nowMs;
    this.catchupN = 0;
    this.oldN = 0;
  }

  /** 세션 메타(새 영상): 목표와 마지막 그림을 비운다. */
  session(): void { this.target = -1; this.lastDrawn = -1; }

  /** 목표에 timeoutMs 안에 닿지 못했으면 버리고 true. */
  expired(nowMs: number): boolean {
    if (this.target < 0 || nowMs - this.since < this.timeoutMs) return false;
    this.target = -1;
    return true;
  }

  out(pts: number): RenderVerdict {
    if (this.target >= 0 && pts < this.target) { this.catchupN++; return "catchup"; }
    if (pts <= this.lastDrawn) { this.oldN++; return "old"; }
    this.lastDrawn = pts;
    if (this.target >= 0) { this.target = -1; return "render_done"; }
    return "render";
  }
}
