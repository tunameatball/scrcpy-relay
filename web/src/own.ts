// 이 브라우저의 설정과 지금 걸린 설정(PROTOCOL.md "Whose settings are used" 의 시청자 쪽, 공용 표 protocol/own_vectors.json — 앱 OwnSettings.kt 와 같다).
// 기억(mem)은 사용자가 고를 때만 바뀐다. 걸린 값(live)은 마지막 OK 의 값이다. 사용자가 연 연결은 기억을, 저절로 되붙기는 걸린 값을 싣는다.
import { CODEC, SETTINGS, type WOk } from "./proto";

/** kbps 0 = 자동(중계기에 정해 둔 값). codec 은 SETTINGS.PREF_*: 0 = 자동, 1 = H.264. */
export interface Vals { fps: 30 | 60; kbps: number; codec: number }
/** 비트레이트 칸: 고를 수 있음 · 인코더가 무시함 · 0.2.x 중계기. */
export type RateState = "ok" | "ignored" | "old";
export interface Own { live: Vals | null; /** 다른 기기의 설정을 따르는 중(pick=follow·recent_change). */ other: boolean; rate: RateState; /** 떠 있는 서버의 비트레이트, 모르면 0. */ nowKbps: number;
  /** 지금 H.265 인지, 기기가 H.265 를 낼 수 있는지, 쓸 수 있을 때가 아니라 H.264 로 내려왔는지. */ h265: boolean; avail: boolean; fell: boolean }

export const RATES = [0, 4000, 8000, 15000, 25000];
export const NONE: Own = { live: null, other: false, rate: "ok", nowKbps: 0, h265: false, avail: true, fell: false };

export function onOk(mem: Vals, sent: Vals, s: Pick<WOk, "maxFps" | "bitrateKbps" | "capSupported" | "pick" | "codec" | "codecPref" | "codecAvail" | "codecWhy">): Own {
  const now = s.bitrateKbps;
  if (now === undefined) return { ...NONE, rate: "old" }; // 0.2.x: 늘 기억을 싣고 보인다
  const mine = s.pick === "own" || s.pick === "apply", cap = s.capSupported === true, h265 = s.codec === CODEC.H265, pref = s.codecPref ?? 0;
  const live: Vals = { fps: s.maxFps === 30 ? 30 : 60, kbps: !cap ? mem.kbps : mine ? sent.kbps : now,
    codec: mine ? sent.codec : h265 ? pref : mem.codec || pref }; // 지금 H.264 면 "H.264" 라는 바람은 이미 이루어졌다
  return { live, other: !mine, rate: cap ? "ok" : "ignored", nowKbps: cap ? now : 0,
    h265, avail: ((s.codecAvail ?? 0) & SETTINGS.CODEC_H265) !== 0, fell: s.codecWhy === SETTINGS.WHY_FALLBACK };
}

export const toSend = (o: Own, mem: Vals): Vals => o.live ?? mem;
export const shown = (o: Own, mem: Vals): Vals => (o.live ? { fps: o.live.fps, kbps: mem.kbps && o.live.kbps, codec: mem.codec && o.live.codec === 1 ? 1 : 0 } : mem);
/** 다른 기기의 설정이 내 것과 다르다. 자동은 바람이 없다는 뜻이라 비트레이트·코덱의 자동은 세지 않는다. */
export const follows = (o: Own, mem: Vals): boolean =>
  o.other && !!o.live && (o.live.fps !== mem.fps || (o.rate === "ok" && mem.kbps !== 0 && o.nowKbps !== mem.kbps) || (mem.codec === 1 && o.h265));
/** 사용자가 골랐다: 걸린 값에서 그 값만 바꿔 싣는다. */
export const changed = (o: Own, v: Partial<Vals>): Own => (o.live ? { ...o, live: { ...o.live, ...v } } : o);
/** "8" · "7.5". */
export const mbps = (kbps: number): string => String(Math.round(kbps / 100) / 10);
/** 저장한 글에서: 목록에 없으면 자동. */
export const rateOf = (v: string | null): number => (RATES.includes(Number(v)) ? Number(v) : 0);
