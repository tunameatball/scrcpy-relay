// 선명하게 키우기(PC 만)를 켜고 끄는 판단: 메인이 원하고(설정 켬·PC 모습) 창 픽셀이 영상보다 클 때만 둘째 캔버스(WebGL2, upscale.ts)에 그린다.
// 그 밖에는 2D 캔버스 그대로다. 멈춘 화면에서는 새 프레임이 오지 않으므로, 켜고 끄거나 창 크기가 바뀌면 마지막 그림을 옮겨 그린다.
import type { HqTick } from "./msgs";
import type { Upscaler } from "./upscale";

export type UpscaleMod = { Upscaler: new (c: OffscreenCanvas) => Pick<Upscaler, "draw" | "redraw" | "behindN" | "judgedN" | "lost"> };
export interface HqState { on: boolean; why: string; scale: number; box: string; video: string }

/** 1초 창이 SLOW_S 번 잇달아 느리면 끈다. 느림: 앞 프레임의 GPU 일이 다음 프레임까지 안 끝난 것이 BEHIND_PCT 넘음(넷에 하나가 밀리면 끊겨 보인다),
 *  또는 그리기 호출이 평균 CPU_MS 넘음(60fps 한 프레임 16.7ms 의 셋에 하나를 넘으면 디코드·소리가 밀린다). MIN_N 보다 적게 그린 창은 보지 않는다. */
export const HQ = { BEHIND_PCT: 25, CPU_MS: 6, SLOW_S: 3, MIN_N: 20 } as const;

export class HqView {
  on = false;
  private up: InstanceType<UpscaleMod["Upscaler"]> | null = null;
  private mod: UpscaleMod | null = null;
  private loading = false;
  private dead = ""; // 저절로 끈 까닭. 이 페이지에서는 다시 켜지 않는다(켰다 껐다 되풀이하지 않게)
  private want = false;
  private wantWhy = "setting";
  private bw = 0; private bh = 0; // 영상 칸(창 픽셀)
  private fw = 0; private fh = 0; // 마지막으로 그린 프레임
  private baseOk = false; private texOk = false; // 마지막 그림이 2D 캔버스에·키우기 질감에 들었는지
  private why = "setting"; // 꺼진 까닭, 켰으면 빈 글
  private told = "";
  private n = 0; private msSum = 0; private msMax = 0; private slowS = 0;

  constructor(private readonly canvas: OffscreenCanvas, private readonly base: OffscreenCanvas, private readonly ctx: OffscreenCanvasRenderingContext2D,
    private readonly load: () => Promise<UpscaleMod>, private readonly tell: (s: HqState) => void, private readonly log: (msg: string) => void) {}

  /** 설정·모습·창 크기가 바뀌었다. 다음 프레임을 기다리지 않는다. */
  set(want: boolean, why: string, w: number, h: number): void {
    this.want = want; this.wantWhy = why; this.bw = w; this.bh = h;
    this.refresh();
  }

  /** 프레임을 키워 그렸으면 true. false 면 부르는 쪽이 2D 로 그린다. */
  draw(f: VideoFrame, w: number, h: number): boolean {
    this.fw = w; this.fh = h;
    this.why = this.decide();
    this.on = !this.why;
    if (this.on) {
      const t0 = performance.now();
      try { this.up!.draw(f, this.bw, this.bh); } catch (e) { this.why = this.kill("error", e); this.on = false; }
      const ms = performance.now() - t0;
      this.n++; this.msSum += ms; if (ms > this.msMax) this.msMax = ms;
    }
    this.texOk = this.on; this.baseOk = !this.on;
    this.report();
    return this.on;
  }

  /** 마지막 화면이 든 캔버스(같은 처리 안에서 읽는다). */
  shown(): OffscreenCanvas {
    if (!this.on || !this.up || this.up.lost) return this.base;
    this.up.redraw();
    return this.canvas;
  }

  /** 1초마다: 셈을 주고 비우며, 느리면 끈다. */
  tick(): HqTick {
    const u = this.up, behind = u?.behindN ?? 0, judged = u?.judgedN ?? 0;
    const t: HqTick = { on: this.on, n: this.n, msSum: this.msSum, msMax: this.msMax, behindN: behind };
    if (u) u.behindN = u.judgedN = 0;
    this.n = this.msSum = this.msMax = 0;
    const gpu = judged >= HQ.MIN_N && behind * 100 > judged * HQ.BEHIND_PCT;
    this.slowS = this.on && t.n >= HQ.MIN_N && (gpu || t.msSum / t.n > HQ.CPU_MS) ? this.slowS + 1 : 0;
    if (this.slowS >= HQ.SLOW_S) {
      this.kill(gpu ? "gpu_slow" : "cpu_slow", `behind=${behind}/${judged} ms_avg=${(t.msSum / t.n).toFixed(1)}`);
      this.refresh();
    } else if (this.on && u?.lost) this.refresh();
    else if (this.on && !t.n && !this.baseOk) { this.toBase(); u!.redraw(this.bw, this.bh); } // 멈췄다: 그 사이 GPU 를 잃어도(잠자기 등) 마지막 그림이 남게 옮겨 둔다
    return t;
  }

  /** 새 프레임 없이 다시 판단하고, 보이는 캔버스에 마지막 그림이 있게 한다. */
  private refresh(): void {
    if (!this.fw) return;
    this.why = this.decide();
    this.on = !this.why;
    if (this.on) try {
      if (this.texOk) this.up!.redraw(this.bw, this.bh); else { this.up!.draw(this.base, this.bw, this.bh); this.texOk = true; }
    } catch (e) { this.why = this.kill("error", e); this.on = false; }
    if (!this.on) this.toBase();
    this.report();
  }

  /** 2D 캔버스가 옛 그림이면 질감에 든 마지막 그림을 세우지 않고 영상 크기로 옮긴다(세운 그림을 옮기면 껐다 켤 때마다 더 세진다). GPU 를 잃었으면 옮길 것이 없다. */
  private toBase(): void {
    if (this.baseOk || !this.texOk || !this.up || this.up.lost) return;
    this.up.redraw(this.fw, this.fh, true);
    this.ctx.drawImage(this.canvas, 0, 0);
    this.baseOk = true;
  }

  /** 끈 까닭, 켤 것이면 빈 글. */
  private decide(): string {
    if (!this.want) return this.wantWhy;
    if (this.dead) return "auto_off";
    if (this.scale() <= 1) return "scale"; // 같은 크기거나 줄여 보는 중: 세울 것이 없다
    if (!this.mod) {
      if (!this.loading) {
        this.loading = true;
        this.load().then((m) => { this.mod = m; this.refresh(); }, (e) => { this.kill("load", e); this.refresh(); });
      }
      return "loading";
    }
    if (!this.up) try { this.up = new this.mod.Upscaler(this.canvas); } catch (e) { return this.kill("init", e); }
    if (this.up.lost) return this.kill("context_lost", "");
    return "";
  }

  private scale(): number { return Math.max(this.bw / this.fw, this.bh / this.fh); }

  private kill(why: string, err: unknown): string {
    this.dead = why;
    this.log(`hq auto_off why=${why}${err ? ` err="${String(err).slice(0, 60).replace(/"/g, "'")}"` : ""}`);
    return "auto_off";
  }

  /** 켬, 또는 꺼진 까닭이 바뀔 때만 알린다. */
  private report(): void {
    const why = this.why || "-";
    if (why === this.told) return;
    this.told = why;
    this.tell({ on: this.on, why, scale: this.scale(), box: `${this.bw}x${this.bh}`, video: `${this.fw}x${this.fh}` });
  }
}
