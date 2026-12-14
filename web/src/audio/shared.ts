// 워커(받기·디코드) ↔ 워클릿(재생) 사이 SharedArrayBuffer 배치. 메인이 만들어 둘에 건넨다(COOP/COEP 로 crossOriginIsolated).
//
// PCM 고리: Float32 채널 섞어 늘어놓음(스테레오), 프레임 수 PCM_FRAMES(2의 거듭제곱이라 i32 셈이 넘쳐 돌아도 자리가 맞다).
// 블록 고리: 워커가 넣은 덩어리마다 (PCM 시작 프레임 셈, 프레임 수, pts µs, 앞을 잃음 0|1). 워클릿은 블록 단위로 꺼내 조절기에 넣는다.
// 워커만 쓰는 칸과 워클릿만 쓰는 칸이 나뉘어 있어(한 쪽 쓰기) Atomics.load/store 로 충분하다.

export const SR = 48_000;
export const CH = 2;
export const PCM_FRAMES = 1 << 17; // 2.73초
export const BLOCKS = 512;
/** 워클릿이 블록 하나를 옮겨 담는 자리 크기. 워커는 이보다 큰 덩어리를 나눠 넣는다. */
export const MAX_BLOCK_FRAMES = 8192;
/** 재생 쪽이 한 번에 꺼내는 양(5ms, 앱 CHUNK_FRAMES). */
export const CHUNK_FRAMES = 240;

/** Int32 칸. W = 워커가 씀, P = 워클릿이 씀. */
export const I = {
  BLOCK_W: 0, // W 넣은 블록 수
  BLOCK_R: 1, // P 꺼낸 블록 수
  PCM_W: 2, // W 넣은 프레임 수
  PCM_R: 3, // P 꺼낸 프레임 수(PCM_W 와의 차 = 고리에 남은 양)
  TARGET_MS: 4, // W 목표 버퍼
  SYNC_SEQ: 5, // W 소리·영상 맞추기 명령 번호
  SYNC_MS: 6, // W +면 버림 ms, −면 조용함 끼움 ms
  SYNC_DONE_SEQ: 7, // P 마지막으로 한 명령 번호
  SYNC_DONE_MS: 8, // P 실제로 한 ms
  FLUSH_SEQ: 9, // W 조절기·고리 비우기(디코더를 다시 만들었거나 오래 멈춘 뒤)
  REG_UNDERRUNS: 10, // P 조절기 underrun(셈)
  TRACK_UNDERRUNS: 11, // P 출력 고리 underrun(셈)
  PLAYING: 12, // P 1 = 재생 중
  LEVEL_FRAMES: 13, // P 조절기에 있는 양
  OUT_FRAMES: 14, // P 출력 고리에 있는 양
  BUF_FRAMES: 15, // P 출력 고리 쓰는 크기
  BURST_FRAMES: 16, // P 잰 burst(오디오 스레드가 몰아 부르는 양), 모르면 0
  HOLD_QUANTA: 17, // P hold 로 건너뛴 렌더 수(셈)
  HOLD_MIN_FRAMES: 18, // P hold 문턱
  QUANTA: 19, // P process() 부른 수(셈)
  DROP_FRAMES: 20, // P 조절기가 버린 프레임(셈)
  DRIFT_FRAMES: 21, // P 흘림 고침(셈, 부호)
  INSERT_FRAMES: 22, // P 끼운 조용함(셈)
  SHORT_TRACK_Q: 23, // P 조절기 underrun 때 출력 고리에 있던 양
  AVG_MS: 24, // P 조절기 1초 평균(ms, 모르면 −1)
  RING_DROP_FRAMES: 25, // W 고리가 차서 못 넣은 프레임(셈)
  TRACK_GROW: 26, // P 출력 고리 쓰는 크기를 늘린 수(셈)
  FILL_FRAMES: 27, // P 잃은 패킷 자리에 채운 조용함(셈)
  PTS_JUMP_N: 28, // P 채우지 않고 닻을 둔 pts 뜀(셈)
  PTS_JUMP_MS: 29, // P 마지막 pts 뜀(ms, +면 앞으로)
  SIZE: 32,
} as const;

/** Float64 칸(모두 워클릿이 씀). 시각은 벽시계 ms(Date.now). */
export const F = {
  UNDERRUN_AT: 0, // 마지막 조절기 underrun 시각
  HEAD_PTS_US: 1, // HEAD_AT 때 조절기 맨 앞 pts(−1 모름)
  HEAD_AT: 2,
  OUT_TOTAL: 3, // 장치로 낸 프레임(셈)
  RMS_SUM: 4, // 재생 덩어리 RMS 합(0~1)
  RMS_N: 5,
  SIZE: 8,
} as const;

export interface AudioShared {
  pcm: SharedArrayBuffer;
  blocks: SharedArrayBuffer; // Float64 [start, frames, pts, loss] × BLOCKS
  ctl: SharedArrayBuffer; // Int32 × I.SIZE
  stat: SharedArrayBuffer; // Float64 × F.SIZE
}

export function createAudioShared(): AudioShared {
  return {
    pcm: new SharedArrayBuffer(PCM_FRAMES * CH * 4),
    blocks: new SharedArrayBuffer(BLOCKS * 4 * 8),
    ctl: new SharedArrayBuffer(I.SIZE * 4),
    stat: new SharedArrayBuffer(F.SIZE * 8),
  };
}

/** 워커 쪽 쓰기: 블록 하나(채널 섞은 Float32)를 고리에 넣는다. 자리가 없으면 넣지 않고 false. */
export class PcmWriter {
  private readonly pcm: Float32Array;
  private readonly blocks: Float64Array;
  readonly ctl: Int32Array;

  constructor(sh: AudioShared) {
    this.pcm = new Float32Array(sh.pcm);
    this.blocks = new Float64Array(sh.blocks);
    this.ctl = new Int32Array(sh.ctl);
  }

  /** 고리에 남은 프레임(워클릿이 아직 안 꺼낸 것). */
  queued(): number {
    return (Atomics.load(this.ctl, I.PCM_W) - Atomics.load(this.ctl, I.PCM_R)) | 0;
  }

  /** [lossBefore]: 이 덩어리 바로 앞 패킷을 잃었다(WT 조립기가 알림). 조절기는 이때만 잃은 자리를 조용함으로 채운다. */
  write(src: Float32Array, frames: number, ptsUs: number, lossBefore = false): boolean {
    let off = 0;
    while (off < frames) {
      const n = Math.min(MAX_BLOCK_FRAMES, frames - off);
      if (!this.writeOne(src, off, n, ptsUs + Math.trunc((off * 1_000_000) / SR), off === 0 && lossBefore)) {
        Atomics.add(this.ctl, I.RING_DROP_FRAMES, frames - off);
        return false;
      }
      off += n;
    }
    return true;
  }

  private writeOne(src: Float32Array, from: number, n: number, ptsUs: number, loss: boolean): boolean {
    const c = this.ctl;
    const bw = Atomics.load(c, I.BLOCK_W);
    if (((bw - Atomics.load(c, I.BLOCK_R)) | 0) >= BLOCKS) return false;
    const w = Atomics.load(c, I.PCM_W);
    if (this.queued() + n > PCM_FRAMES) return false;
    const mask = PCM_FRAMES - 1;
    for (let f = 0; f < n; f++) {
      const k = ((w + f) & mask) * CH;
      this.pcm[k] = src[(from + f) * CH]!;
      this.pcm[k + 1] = src[(from + f) * CH + 1]!;
    }
    const b = (bw & (BLOCKS - 1)) * 4;
    this.blocks[b] = w; this.blocks[b + 1] = n; this.blocks[b + 2] = ptsUs; this.blocks[b + 3] = loss ? 1 : 0;
    Atomics.store(c, I.PCM_W, (w + n) | 0);
    Atomics.store(c, I.BLOCK_W, (bw + 1) | 0);
    return true;
  }
}

/** 워클릿 쪽 읽기: 블록 하나를 dst 앞에 옮기고 [프레임 수, pts]. 없으면 null. */
export class PcmReader {
  private readonly pcm: Float32Array;
  private readonly blocks: Float64Array;
  readonly ctl: Int32Array;

  constructor(sh: AudioShared) {
    this.pcm = new Float32Array(sh.pcm);
    this.blocks = new Float64Array(sh.blocks);
    this.ctl = new Int32Array(sh.ctl);
  }

  /** [프레임 수, pts, 앞을 잃음]. */
  next(dst: Float32Array): [number, number, boolean] | null {
    const c = this.ctl;
    const br = Atomics.load(c, I.BLOCK_R);
    if (br === Atomics.load(c, I.BLOCK_W)) return null;
    const b = (br & (BLOCKS - 1)) * 4;
    const start = this.blocks[b]! | 0, n = this.blocks[b + 1]!, pts = this.blocks[b + 2]!, loss = this.blocks[b + 3] === 1;
    const mask = PCM_FRAMES - 1;
    for (let f = 0; f < n; f++) {
      const k = ((start + f) & mask) * CH;
      dst[f * CH] = this.pcm[k]!;
      dst[f * CH + 1] = this.pcm[k + 1]!;
    }
    Atomics.store(c, I.PCM_R, (start + n) | 0);
    Atomics.store(c, I.BLOCK_R, (br + 1) | 0);
    return [n, pts, loss];
  }

  /** 남은 것을 모두 버린다(비우기). 버린 프레임. */
  drain(): number {
    const c = this.ctl;
    const w = Atomics.load(c, I.PCM_W);
    const dropped = (w - Atomics.load(c, I.PCM_R)) | 0;
    Atomics.store(c, I.PCM_R, w);
    Atomics.store(c, I.BLOCK_R, Atomics.load(c, I.BLOCK_W));
    return dropped;
  }
}
