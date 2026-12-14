// 터치 시작 붙잡기(앱 TouchHold.kt 와 같은 상태 기계 — protocol/touch_hold_vectors.json 으로 함께 시험한다).
//
// 세 손가락 두 번 탭을 할 때 셋째가 닿기 전 첫·둘째 손가락 DOWN 이 이미 Redroid 의 앱에 들어간다. 뒤에 CANCEL 로 거둬도 Unity uGUI 는
// Canceled 를 손 뗌(released)으로 다뤄 단추 위면 클릭이 되고, DOWN 이 한 일은 되돌리지 못한다. 그래서 터치의 첫 DOWN 부터
// holdMs 동안 보내지 않고 모은다:
// - 그 안에 셋째 손가락이 오면 discard — Redroid 에 아무것도 가지 않는다.
// - 시간이 다 되면 모은 것을 한꺼번에 보내고 이 터치의 나머지는 바로 보낸다.
// - 그 안에 마지막 손가락을 떼면(빠른 탭) 모은 것을 지금 보내고 마지막 UP 은 누른 시간만큼 뒤에 보낸다.
// 대가: 터치 시작이 min(holdMs, 누른 시간) 늦는다. holdMs 가 0 이면 아무것도 붙잡지 않는다. 마우스에는 쓰지 않는다.

export const HOLD_DOWN = 0, HOLD_UP = 1, HOLD_MOVE = 2, HOLD_CANCEL = 3;

/** Redroid 로 보낼 터치 하나. atMs 는 이벤트 시각(ms, 같은 시계). 나머지는 그대로 보낸다. */
export interface TouchEv<P = unknown> { action: number; id: number; atMs: number; payload?: P }

export class TouchHold<P = unknown> {
  private queue: TouchEv<P>[] = [];
  private holding = false;
  private t0 = 0;
  private gen = 0;
  /** 빠른 탭의 마지막 UP(누른 시간만큼 뒤에 보낸다). 다음 터치가 먼저 오면 그 전에 보낸다. */
  private tail: TouchEv<P> | null = null;

  constructor(private readonly holdMs: number, private readonly out: (ev: TouchEv<P>) => void,
    private readonly later: (delayMs: number, run: () => void) => void) {}

  get isHolding(): boolean { return this.holding; }

  /** 터치의 첫 손가락. */
  down(ev: TouchEv<P>): void {
    this.flushTail();
    this.gen++;
    if (this.holdMs <= 0) { this.holding = false; this.out(ev); return; }
    this.holding = true;
    this.t0 = ev.atMs;
    this.queue = [ev];
    const g = this.gen;
    this.later(this.holdMs, () => { if (g === this.gen && this.holding) this.release(); });
  }

  /** 첫 DOWN 뒤의 이벤트. last = 마지막 손가락을 뗐다. */
  event(ev: TouchEv<P>, last = false): void {
    if (!this.holding) { this.flushTail(); this.out(ev); return; }
    if (!last) { this.queue.push(ev); return; }
    this.holding = false;
    this.gen++;
    this.queue.forEach(this.out);
    this.queue = [];
    this.tail = ev;
    const g = this.gen;
    this.later(Math.min(Math.max(ev.atMs - this.t0, 0), this.holdMs), () => { if (g === this.gen) this.flushTail(); });
  }

  /** 붙잡은 것을 버린다(셋째 손가락). 버린 손가락(DOWN) 수. 붙잡고 있지 않았으면 0. */
  discard(): number {
    if (!this.holding) return 0;
    const n = this.queue.filter((e) => e.action === HOLD_DOWN).length;
    this.holding = false;
    this.gen++;
    this.queue = [];
    return n;
  }

  private release(): void {
    this.holding = false;
    this.gen++;
    this.queue.forEach(this.out);
    this.queue = [];
  }

  private flushTail(): void {
    const t = this.tail;
    if (t) { this.tail = null; this.out(t); }
  }
}
