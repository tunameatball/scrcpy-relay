// 소리 받기(receiver.ts·regulator.ts·tuning.ts, gzip 약 8KB)는 처음 받는 JS 에서 뺀 나중 조각이다. 이 파일은 그 조각을 기다리는 동안의 줄이다.
// 소리 꼴(채널 2)·설정·패킷은 붙자마자 온다. 조각이 오기 전에 온 것을 차례대로 두었다가 그대로 넣는다: 설정 패킷이 빠지면 opus·flac 디코더를
// 열 수 없고, 도착 시각·앞을 잃음은 받은 때의 값이어야 한다(도착 간격으로 버퍼 목표를, 잃음으로 채울 자리를 정한다).
import type { AudioReceiver } from "./receiver";
import type { AudioShared } from "./shared";

export type AudioMod = Pick<typeof import("./receiver"), "AudioReceiver">;

/** 조각 받기. 한 번 받으면 mod 에 두어 다음 세션은 기다리지 않는다. 실패하면 다음 load() 가 다시 받는다: 브라우저는 import() 가 실패한 주소를
 *  기억해 같은 주소로는 다시 요청하지 않으므로(Chrome), 실패한 수 [failN] 을 넘겨 부르는 쪽이 주소를 바꾸게 한다. */
export class AudioChunk {
  mod: AudioMod | null = null;
  private p: Promise<AudioMod> | null = null;
  private failN = 0;
  constructor(private readonly imp: (failN: number) => Promise<AudioMod>) {}
  load(): Promise<AudioMod> {
    return this.p ??= this.imp(this.failN).then((m) => (this.mod = m), (e) => { this.p = null; this.failN++; throw e; });
  }
}

/** 세션 하나의 소리. 받는 쪽(r)이 생기기 전 것은 줄에 둔다. */
export class AudioGate {
  /** 이보다 오래 기다린 소리 패킷은 버린다(꼴·설정은 둔다). 재생을 시작하는 목표(50~70ms, tuning.ts)를 채울 만큼만 남긴다:
   *  조절기(regulator.ts)는 목표+150ms 까지는 버리지 않아, 많이 넣으면 그만큼 소리가 늦은 채로 간다. */
  static readonly KEEP_MS = 100;
  /** 조각 받기가 실패하면 이 간격으로 이만큼 해 본다. 끝내 안 되면 이 세션은 소리 없이 본다(영상은 그대로). */
  static readonly RETRY_MS = 2_000;
  static readonly TRIES = 5;

  r: AudioReceiver | null = null;
  /** at: 소리 패킷의 도착 시각, −1 이면 버리지 않는 것(꼴·설정). */
  private q: { at: number; run: (r: AudioReceiver) => void }[] = [];
  private dropN = 0;
  private tries = 0;
  private dead = false; // 닫힘, 또는 조각을 끝내 못 받음
  private timer: ReturnType<typeof setTimeout> | undefined;

  constructor(private readonly chunk: AudioChunk, private readonly shared: AudioShared,
    private readonly log: (tag: string, msg: string) => void, private readonly netType: string | undefined) {
    if (chunk.mod) this.r = new chunk.mod.AudioReceiver(shared, log, netType);
    else this.load(performance.now());
  }

  private load(t0: number): void {
    this.chunk.load().then((m) => {
      if (this.dead) return; // 그사이 끊겼거나 새 세션이 시작됐다
      const q = this.q;
      this.q = [];
      const r = new m.AudioReceiver(this.shared, this.log, this.netType);
      this.log("Audio", `chunk ms=${Math.round(performance.now() - t0)} queued_n=${q.length} drop_n=${this.dropN} fail_n=${this.tries}`);
      this.r = r;
      for (const x of q) x.run(r);
    }, (e) => {
      if (this.dead) return;
      this.dead = ++this.tries >= AudioGate.TRIES;
      this.log("Audio", `chunk_fail n=${this.tries} retry=${this.dead ? 0 : 1} ${String(e).slice(0, 80)}`);
      if (this.dead) this.q = [];
      else this.timer = setTimeout(() => this.load(t0), AudioGate.RETRY_MS);
    });
  }

  private put(at: number, run: (r: AudioReceiver) => void): void {
    if (this.r) { run(this.r); return; }
    if (this.dead) return;
    this.q.push({ at, run });
    if (at < 0) return;
    const n = this.q.length;
    this.q = this.q.filter((x) => x.at < 0 || at - x.at <= AudioGate.KEEP_MS);
    this.dropN += n - this.q.length;
  }

  onCodec(c: number): void { this.put(-1, (r) => r.onCodec(c)); }
  onPacket(config: boolean, ptsUs: number, data: Uint8Array, arrival: number, loss: boolean): void {
    this.put(config ? -1 : arrival, (r) => r.onPacket(config, ptsUs, data, arrival, loss));
  }
  onDeviceChange(now: number, why: string): void { this.put(-1, (r) => r.onDeviceChange(now, why)); }
  /** 멈췄다 이어짐: 줄에 있던 소리도 옛 소리다. */
  flush(): void {
    this.q = this.q.filter((x) => x.at < 0);
    this.r?.flush();
  }
  summary(): string { return this.r?.summary() ?? `audio=${this.dead ? "chunk_fail" : "loading"}`; }
  close(): void {
    this.dead = true;
    this.q = [];
    clearTimeout(this.timer);
    this.r?.close();
  }
}
