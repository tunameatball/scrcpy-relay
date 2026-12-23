// 메인 ↔ 미디어 워커 메시지.
import type { AudioShared } from "./audio/shared";
import type { AudioTick } from "./audio/receiver";
import type { WtInfo } from "./proto";
import type { Counts } from "./wt/counts";

/** WT 받기 1초 창(transport=wt 일 때). 소리는 앱 aud_udp_* 칸. */
export interface UdpTick { v: Counts; audLost: number; audRec: number; audLostWhole: number; audLostPartial: number }

export type ToWorker =
  | { t: "init"; canvas: OffscreenCanvas; url: string; drawNow: boolean; hw: HardwareAcceleration; lowLatency: boolean; /** 선명하게 키우기 캔버스(WebGL2) */ hq?: OffscreenCanvas; /** 시험: n 초마다 디코더를 버린다 */ testDecResetS?: number }
  | { t: "attach"; session: number; token: number; wt?: WtInfo; /** 중계기가 RESYNC 를 받는다(W_OK features bit0). */ resync?: boolean; /** 이 영상은 H.265(W_OK codec) */ h265?: boolean }
  | { t: "audio"; shared: AudioShared; netType: string | undefined }
  | { t: "audio_flush" }
  | { t: "audio_device"; why: string }
  | { t: "hw"; hw: HardwareAcceleration }
  | { t: "hq"; want: boolean; /** want=false 의 까닭: setting|phone */ why: string; /** 영상 칸(창 픽셀) */ w: number; h: number }
  | { t: "detach" }
  | { t: "snapshot" };

/** WT 브라우저 쪽 망 지표(getStats, 누계·지금 값, 모르면 −1). */
export interface WtStatsSnap { rttMs: number; rttVarMs: number; minRttMs: number; pktLost: number; dgInDrop: number; dgOutLost: number; dgOutExpired: number; bytesIn: number }

/** 선명하게 키우기 1초 창: 그린 수, 그리기 호출 시간, GPU 가 밀린 프레임 수. */
export interface HqTick { on: boolean; n: number; msSum: number; msMax: number; behindN: number }

/** 1초마다 지표(겹침 표시·Stats 줄). */
export interface WorkerTick {
  recvFps: number; renderFps: number; mbps: number; decAvgMs: number; decP95Ms: number;
  decN: number; decQ0N: number; decQ0AvgMs: number; decQ0P95Ms: number;
  srcGapN: number; srcMaxMs: number; netMaxMs: number; drops: number; canvasDropN: number; decQueueMax: number; bytes: number;
  /** 도착 틈이 200ms 넘은 수, 그리기 틈이 200ms 넘은 수와 그 합, 가장 긴 그리기 틈. */
  netGapN: number; stallN: number; stallMs: number; renderMaxMs: number;
  /** 소리 1초 창(소리를 켠 세션만). */
  aud: AudioTick | null;
  /** 미디어 길: ws(/ws/media) 또는 wt(WebTransport). wt 면 udp 셈. */
  tr: "ws" | "wt";
  udp: UdpTick | null;
  /** 워커 1초 타이머가 늦은 ms(워커가 막혔는지). */
  workerLagMs: number;
  /** 이 1초에 보낸 RESYNC 수. */
  resyncN: number;
  /** WT getStats 마지막 값(wt 이고 브라우저가 지원할 때). */
  wt: WtStatsSnap | null;
  /** 선명하게 키우기(캔버스를 받은 적이 없으면 null). */
  hq: HqTick | null;
}

export type FromWorker =
  | { t: "size"; w: number; h: number }
  | { t: "resync"; why: number } // 메인이 조작 길로 RESYNC 를 보낸다
  | { t: "first_frame"; ms: number }
  | { t: "stall"; level: 0 | 1 | 2; recv: boolean } // recv: 멈춘 사이 영상 패킷은 왔다(못 그림). 아니면 아무것도 안 옴(정지 화면일 수도)
  | { t: "media"; up: boolean }
  | { t: "media_failed" }
  | { t: "fatal"; why: string }
  | { t: "h265_fail"; why: string } // 이 탭은 H.264 로 되붙는다
  | { t: "tick"; s: WorkerTick }
  | { t: "log"; tag: string; msg: string }
  | { t: "snapshot"; blob: Blob | null }
  | { t: "dec_hw"; hw: boolean }
  | { t: "hq"; on: boolean; why: string; scale: number; box: string; video: string }
  | { t: "transport"; tr: "ws" | "wt"; why: string };
