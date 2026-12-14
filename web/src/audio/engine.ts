// 소리 재생 쪽(메인 스레드): AudioContext 와 워클릿 노드. 디코드·판단은 미디어 워커(receiver.ts), 재생은 워클릿(worklet.ts).
// AudioContext 는 사용자 제스처([연결] 탭) 안에서 만든다(자동 재생 규칙). 세션마다 새 SAB·새 노드(셈이 0 부터).
import { createAudioShared, type AudioShared } from "./shared";

declare const AUDIO_WORKLET_URL: string;

export class AudioEngine {
  private ctx: AudioContext | null = null;
  private loaded: Promise<boolean> | null = null;
  private node: AudioWorkletNode | null = null;
  private gain: GainNode | null = null;
  private muted = false;
  /** 소리 크기 이득(0~1). 소리 끄기와 곱한다. */
  private volume = 1;
  private wasSuspended = false;

  constructor(private readonly log: (tag: string, msg: string) => void, private readonly onResumeAfterStop: () => void,
    private readonly onDevice: (why: string) => void = () => {}) {}

  /** 이 브라우저에서 소리를 낼 수 있는지(AudioWorklet·SharedArrayBuffer·AudioDecoder 는 opus/flac 만 필요). */
  static supported(): boolean {
    return typeof AudioContext !== "undefined" && typeof AudioWorkletNode !== "undefined" && self.crossOriginIsolated === true;
  }

  /** 사용자 제스처 안에서 부른다. 처음이면 만들고 워클릿을 올린다. */
  unlock(): void {
    if (!AudioEngine.supported()) return;
    if (!this.ctx) {
      let ctx: AudioContext;
      try {
        ctx = new AudioContext({ latencyHint: "interactive", sampleRate: 48_000 });
      } catch (e) {
        this.log("Audio", `context fail ${(e as Error).name}`);
        return;
      }
      this.ctx = ctx;
      ctx.onstatechange = () => this.onState();
      // PC: 헤드폰 꽂기·BT 전환. Chrome 은 기본 출력 장치를 따라가 소리는 이어지지만 출력 지연이 바뀐다. 바뀐 값을 남기고, 멈췄으면 다시 켠다.
      navigator.mediaDevices?.addEventListener?.("devicechange", () => this.onDeviceChange());
      this.loaded = ctx.audioWorklet.addModule(AUDIO_WORKLET_URL).then(() => true, (e: Error) => {
        this.log("Audio", `worklet fail ${e.name} ${e.message.slice(0, 80)}`);
        return false;
      });
      this.log("Audio", `context sr=${ctx.sampleRate} base_latency_ms=${ms(ctx.baseLatency)} state=${ctx.state}`);
    }
    if (this.ctx.state !== "running") void this.ctx.resume().catch(() => {});
  }

  private onState(): void {
    const ctx = this.ctx!;
    this.log("Audio", `context state=${ctx.state} out_latency_ms=${ms(ctx.outputLatency)}`);
    if (ctx.state !== "running") { if (this.node) this.wasSuspended = true; return; }
    // 멈췄다 이어짐(탭 숨김·화면 꺼짐·다른 앱 소리): 고리에 쌓인 옛 소리를 비운다.
    if (this.wasSuspended) { this.wasSuspended = false; this.onResumeAfterStop(); }
  }

  private onDeviceChange(): void {
    const ctx = this.ctx;
    if (!ctx) return;
    const before = ms(ctx.outputLatency);
    this.log("Audio", `device_change state=${ctx.state} out_latency_ms=${before} base_latency_ms=${ms(ctx.baseLatency)}`);
    if (ctx.state === "suspended") void ctx.resume().catch(() => {});
    if (this.node) this.onDevice("devicechange");
    // 출력 지연은 장치가 바뀐 뒤 조금 있다 바뀐다
    setTimeout(() => {
      if (this.ctx === ctx) this.log("Audio", `device_settled state=${ctx.state} out_latency_ms=${ms(ctx.outputLatency)} from_ms=${before}`);
    }, 1500);
  }

  /** 탭이 다시 보이면: 멈춰 있으면 다시 켠다(제스처 없이 될 때가 많다, 안 되면 다음 탭에서). */
  resumeIfNeeded(): void {
    if (this.ctx && this.ctx.state === "suspended") void this.ctx.resume().catch(() => {});
  }

  /** 세션을 시작한다: 새 SAB·노드. 소리를 못 내면 null. */
  async startSession(): Promise<AudioShared | null> {
    this.stopSession();
    if (!this.ctx || !this.loaded || !(await this.loaded)) return null;
    const sh = createAudioShared();
    try {
      const node = new AudioWorkletNode(this.ctx, "redroid-player", {
        numberOfInputs: 0, numberOfOutputs: 1, outputChannelCount: [2], processorOptions: sh,
      });
      node.onprocessorerror = () => this.log("Audio", "worklet processor_error");
      // 소리 끄기는 이득 0(흐름은 그대로 받아 다시 켜면 바로 들린다)
      if (!this.gain) { this.gain = this.ctx.createGain(); this.gain.connect(this.ctx.destination); }
      this.gain.gain.value = this.target();
      node.connect(this.gain);
      this.node = node;
    } catch (e) {
      this.log("Audio", `node fail ${(e as Error).name}`);
      return null;
    }
    return sh;
  }

  setMuted(m: boolean): void {
    this.muted = m;
    this.apply();
  }

  /** 소리 크기 이득(0~1). 바꿀 때 짧은 램프로(딸깍 없게). */
  setVolume(g: number): void {
    this.volume = Math.min(1, Math.max(0, g));
    this.apply();
  }

  private target(): number { return this.muted ? 0 : this.volume; }

  /** 출력 이득의 지금 값(시험·상태용). 노드가 없으면 −1. */
  gainNow(): number { return this.gain ? this.gain.gain.value : -1; }

  /** 지금 이득으로 옮긴다: 20ms 선형 램프(앱과 같음, 딸깍 없게). 컨텍스트가 멈춰 있으면 바로 값. */
  private apply(): void {
    const g = this.gain, ctx = this.ctx;
    if (!g || !ctx) return;
    const v = this.target();
    if (ctx.state !== "running") { g.gain.value = v; return; }
    const now = ctx.currentTime;
    g.gain.cancelScheduledValues(now);
    g.gain.setValueAtTime(g.gain.value, now);
    g.gain.linearRampToValueAtTime(v, now + 0.02);
  }

  stopSession(): void {
    if (!this.node) return;
    this.node.disconnect();
    this.node.port.close();
    this.node = null;
  }

  /** aud_out_latency_ms(outputLatency)·base(baseLatency). 모르면 −1. */
  latency(): { outMs: number; baseMs: number; state: string } {
    const c = this.ctx;
    if (!c) return { outMs: -1, baseMs: -1, state: "none" };
    return { outMs: ms(c.outputLatency), baseMs: ms(c.baseLatency), state: c.state };
  }
}

function ms(s: number | undefined): number {
  return typeof s === "number" && isFinite(s) ? Math.round(s * 1000) : -1;
}
