// 중계기 틀(protocol/PROTOCOL.md "TCP frames")과 scrcpy 패킷 머리. 정수는 모두 빅엔디언.

// 값의 원본은 protocol/constants.json(웹 시험 protocol.test.ts 가 같은지 본다).
export const T = {
  HELLO: 0x01, OK: 0x02, ERR: 0x03, ATTACH: 0x04, HEALTH: 0x05, HEALTH_OK: 0x06,
  W_HELLO: 0x07, W_OK: 0x08,
  CTRL: 0x10, PING: 0x11, PONG: 0x12, STATS: 0x13, W_LOG: 0x14, EVENT: 0x15,
  IME_SET: 0x16, IME_STATE: 0x17, LOG_INFO: 0x19, IME_EDIT: 0x1d, IME_INFO: 0x1e,
} as const;

export const ATTACH_WEB_MEDIA = 2;
export const CHANNEL = { VIDEO: 0, AUDIO: 1, AUDIO_CODEC: 2 } as const;
export const CODEC = { H264: 0x68323634, H265: 0x68323635, AAC: 0x00616163, RAW: 0x00726177, FLAC: 0x666c6163, OPUS: 0x6f707573 } as const;
export const MAX_FRAME = 1 << 20;

export type AudioWant = "raw" | "flac" | "opus" | "off";

/** W_HELLO(protocol/PROTOCOL.md "Web"). 모르는 칸은 중계기가 무시한다. */
export interface WHello {
  ver: 1; prefix: number; maxFps: 30 | 60; maxSize: 0 | 1280 | 960; audio: AudioWant; apply: boolean;
  want: "ws" | "wt"; maxDatagram: number; client: string;
  /** 따라잡기 그리기 규칙을 지킨다(앱 HELLO bit6 과 같은 뜻). 옛 중계기는 모르는 칸을 버린다. */
  resync?: boolean;
  /** 설정 꼬리(앱 HELLO bit7 과 같은 뜻): 0 = 중계기 기본값. 이 칸이 있어야 중계기가 아래 셋도 보고, W_OK 에 답 칸을 붙인다. */
  bitrateKbps?: number;
  /** 받을 수 있는 코덱 비트(SETTINGS.CODEC_*, H.264 는 꼭). */
  codecs?: number;
  /** SETTINGS.PREF_*. */
  codecPref?: number;
  /** 실은 설정을 혼자일 때만 적용한다. */
  ownIfAlone?: boolean;
}

export type Pick = "own" | "follow" | "recent_change" | "apply";

/** 설정 꼬리(protocol/constants.json settings). */
export const SETTINGS = { OK_BITRATE: 2, OK_CODEC: 8, OK_PICK: 32, DEFAULT_KBPS: 8000, MIN_KBPS: 2000, MAX_KBPS: 25000, CODEC_H264: 1, CODEC_H265: 2,
  PREF_AUTO: 0, PREF_H264: 1, PREF_H265: 2, WHY_AUTO: 0, WHY_USER: 1, WHY_FALLBACK: 2 } as const;

/** W_OK. */
export interface WOk {
  session: number; token: number; name: string; codec: number; maxFps: number; maxSize: number;
  audio: AudioWant; viewers: number; shardSize: number;
  /** WebTransport 길: want "wt" 이고 중계기 WT 입구가 켜졌을 때만. */
  wt?: WtInfo;
  /** bit0(RESYNC.FEATURE) = 중계기가 RESYNC 를 받는다. 옛 중계기는 보내지 않는다(없음 = 0). */
  features?: number;
  /** 아래는 bitrateKbps 를 보냈고 중계기가 0.3.0 이상일 때만: 떠 있는 서버의 비트레이트, 그 인코더가 지키는지, 이름("" 은 기기의 기본). */
  bitrateKbps?: number; capSupported?: boolean; encoder?: string;
  /** 지금 코덱 바람, 중계기가 낼 수 있는 코덱 비트, 지금 코덱(codec)을 고른 까닭(SETTINGS.WHY_*). */
  codecPref?: number; codecAvail?: number; codecWhy?: number;
  /** ownIfAlone 을 보냈을 때만: 누구의 설정을 썼나. 모르는 값은 follow 로 본다. */
  pick?: Pick;
}

/** W_OK wt: WebTransport 주소, 인증서 DER 의 SHA-256(base64), 한 번 쓰는 token(hex). */
export interface WtInfo { url: string; hash: string; token: string }

const enc = new TextEncoder();
const dec = new TextDecoder();

export const wHelloFrame = (h: WHello): Uint8Array<ArrayBuffer> => encodeFrame(T.W_HELLO, enc.encode(JSON.stringify(h)));

/** Redroid 의 화면 키보드(LatinIME) 상태(PROTOCOL.md "On-screen keyboard"). 모르는 키는 버린다. */
export interface ImeState { state: "on" | "off" | "unknown"; want: "on" | "off"; by: string; err: string }
export function parseImeState(p: Uint8Array): ImeState {
  const kv: Record<string, string> = {};
  for (const m of new TextDecoder().decode(p).matchAll(/(\w+)=(\S*)/g)) kv[m[1]!] = m[2]!;
  const state = kv.state === "on" || kv.state === "off" ? kv.state : "unknown";
  return { state, want: kv.want === "on" ? "on" : "off", by: kv.by ?? "-", err: kv.err ?? "-" };
}

/** 원격 입력기 IME_INFO 한 줄 `ime=up focus=0|1 show=0|1 kind= action= sid= … comp=0|1`(focus·show 는 포커스 알림, down 이면 `ime=down` 만). 모르는 칸은 버린다. */
export interface ImeInfo { up: boolean; focus: boolean; show: boolean; kind: string; action: number; sid: number; comp: boolean;
  /** 입력기 띠 윗변과 화면 높이(기기 px, 모르면 0). */ imeTop: number; dispH: number }
export function parseImeInfo(p: Uint8Array): ImeInfo {
  const kv: Record<string, string> = {};
  for (const m of new TextDecoder().decode(p).matchAll(/(\w+)=(\S*)/g)) kv[m[1]!] = m[2]!;
  const up = kv.ime === "up";
  const num = (v: string | undefined) => { const n = Number(v); return Number.isInteger(n) && n >= 0 ? n : 0; };
  return { up, focus: up && kv.focus === "1", show: up && kv.show === "1", kind: up ? kv.kind ?? "none" : "none", action: num(kv.action), sid: num(kv.sid),
    comp: up && kv.comp === "1", imeTop: up ? num(kv.ime_top) : 0, dispH: up ? num(kv.disp_h) : 0 };
}

/** IME_EDIT payload(`op u8 · sid u32 · …`, protocol/ime_vectors.json). 포커스 알림 없이는 sid 0(지금 칸). */
export const IME_OP = { COMMIT: 1, COMPOSE: 2, FINISH: 3, DELETE: 4, KEY: 5, ACTION: 6, SELECT_ALL: 7, PASTE: 8, HIDE: 9 } as const;
function imeHead(op: number, sid: number, extra: number): [Uint8Array<ArrayBuffer>, DataView] {
  const out = new Uint8Array(5 + extra);
  const v = new DataView(out.buffer);
  v.setUint8(0, op); v.setUint32(1, sid);
  return [out, v];
}
export function imeText(op: typeof IME_OP.COMMIT | typeof IME_OP.COMPOSE | typeof IME_OP.PASTE, text: string, sid = 0): Uint8Array<ArrayBuffer> {
  const b = new TextEncoder().encode(text);
  const [out, v] = imeHead(op, sid, 4 + b.length);
  v.setUint32(5, b.length); out.set(b, 9);
  return out;
}
export function imeDelete(before: number, after: number, sid = 0): Uint8Array<ArrayBuffer> {
  const [out, v] = imeHead(IME_OP.DELETE, sid, 4);
  v.setUint16(5, before); v.setUint16(7, after);
  return out;
}
export function imeKey(keycode: number, meta: number, sid = 0): Uint8Array<ArrayBuffer> {
  const [out, v] = imeHead(IME_OP.KEY, sid, 6);
  v.setUint16(5, keycode); v.setUint32(7, meta);
  return out;
}
export const imeAction = (sid = 0): Uint8Array<ArrayBuffer> => imeHead(IME_OP.ACTION, sid, 0)[0];
export const imeSelectAll = (sid = 0): Uint8Array<ArrayBuffer> => imeHead(IME_OP.SELECT_ALL, sid, 0)[0];
/** 조합 보이기: 지금 칸(sid)의 조합 글(빈 글 = 조합 지우기). 입력기는 sid 가 다르면 버린다. */
export const imeCompose = (text: string, sid: number): Uint8Array<ArrayBuffer> => imeText(IME_OP.COMPOSE, text, sid);
export const imeFinish = (sid: number): Uint8Array<ArrayBuffer> => imeHead(IME_OP.FINISH, sid, 0)[0];
/** 입력기 창 내리기(op 9, 앱이 키보드를 닫을 때). 웹 PC 는 쓰지 않는다(데스크톱은 다른 곳을 눌러도 글칸을 닫지 않는 게 자연스럽다) — 규약만 맞춘다. */
export const imeHide = (sid: number): Uint8Array<ArrayBuffer> => imeHead(IME_OP.HIDE, sid, 0)[0];

export function parseWOk(payload: Uint8Array): WOk {
  const o = JSON.parse(dec.decode(payload)) as Partial<WOk>;
  for (const k of ["session", "token", "codec", "maxFps", "maxSize", "viewers"] as const) {
    if (typeof o[k] !== "number") throw new Error(`W_OK: ${k}`);
  }
  if (typeof o.name !== "string" || typeof o.audio !== "string") throw new Error("W_OK: name/audio");
  return { shardSize: 0, ...o } as WOk;
}

export const parseEvent = (payload: Uint8Array): { event: string; [k: string]: unknown } => JSON.parse(dec.decode(payload));
export const errReason = (payload: Uint8Array): string => dec.decode(payload);

/** 다시 맞추기(protocol/constants.json resync). RESYNC 는 조작 길 TCP 틀 0x1F, payload why u8. */
export const RESYNC = { T: 0x1f, HELLO_FLAG: 64, FEATURE: 1, WHY_OTHER: 0, WHY_UDP_LOSS: 1, WHY_DECODER: 2, WHY_REATTACH: 3, CATCHUP_TIMEOUT_MS: 5000 } as const;
export const resyncFrame = (why: number): Uint8Array<ArrayBuffer> => encodeFrame(RESYNC.T, new Uint8Array([why]));

/** 미디어 길 ATTACH: session u32 · token u32 · stream u8 = 2. */
export function attachFrame(session: number, token: number): Uint8Array<ArrayBuffer> {
  const p = new Uint8Array(9);
  const v = new DataView(p.buffer);
  v.setUint32(0, session); v.setUint32(4, token); v.setUint8(8, ATTACH_WEB_MEDIA);
  return encodeFrame(T.ATTACH, p);
}

/** PING: t u64 ms. */
export function pingFrame(tMs: number): Uint8Array<ArrayBuffer> {
  const p = new Uint8Array(8);
  new DataView(p.buffer).setBigUint64(0, BigInt(Math.floor(tMs)));
  return encodeFrame(T.PING, p);
}

export type MediaMsg =
  | { channel: 0 | 1; packet: Packet; data: Uint8Array }
  | { channel: 2; codec: number };

/** 미디어 길 메시지 하나: 채널 u8 + (12B 머리 + 데이터 | codec u32). */
export function parseMedia(m: Uint8Array): MediaMsg {
  const ch = m[0];
  if (ch === CHANNEL.AUDIO_CODEC) {
    if (m.length !== 5) throw new Error("audio codec message");
    return { channel: 2, codec: new DataView(m.buffer, m.byteOffset + 1, 4).getUint32(0) };
  }
  if ((ch !== CHANNEL.VIDEO && ch !== CHANNEL.AUDIO) || m.length < 13) throw new Error(`media message ch=${ch} len=${m.length}`);
  const packet = parseHeader(m.subarray(1, 13));
  return { channel: ch, packet, data: m.subarray(13) };
}

/** 틀 하나: type u8 | len u32 | payload. */
export function encodeFrame(type: number, payload: Uint8Array = new Uint8Array(0)): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(5 + payload.length);
  const v = new DataView(out.buffer);
  v.setUint8(0, type);
  v.setUint32(1, payload.length);
  out.set(payload, 5);
  return out;
}

/** 조각나 들어오는 바이트에서 틀을 꺼낸다(WS 메시지 하나 = 틀 하나가 원칙이지만, 이어 붙여 와도 된다). */
export class FrameReader {
  private buf = new Uint8Array(0);
  push(chunk: Uint8Array): { type: number; payload: Uint8Array }[] {
    const merged = new Uint8Array(this.buf.length + chunk.length);
    merged.set(this.buf); merged.set(chunk, this.buf.length);
    const out: { type: number; payload: Uint8Array }[] = [];
    let off = 0;
    while (merged.length - off >= 5) {
      const v = new DataView(merged.buffer, merged.byteOffset + off);
      const len = v.getUint32(1);
      if (len > MAX_FRAME) throw new Error(`frame too big: ${len}`);
      if (merged.length - off < 5 + len) break;
      out.push({ type: v.getUint8(0), payload: merged.slice(off + 5, off + 5 + len) });
      off += 5 + len;
    }
    this.buf = merged.slice(off);
    return out;
  }
}

const FLAG_SESSION = 1n << 63n;
const FLAG_CONFIG = 1n << 62n;
const FLAG_KEY = 1n << 61n;
const PTS_MASK = FLAG_KEY - 1n;

export type Packet =
  | { kind: "session"; width: number; height: number }
  | { kind: "frame"; ptsUs: bigint; config: boolean; keyFrame: boolean; size: number };

/** scrcpy 12바이트 머리(첫 8바이트 = 플래그·pts 또는 세션 비트·폭, 뒤 4바이트 = 크기 또는 높이). */
export function parseHeader(h: Uint8Array): Packet {
  const v = new DataView(h.buffer, h.byteOffset, 12);
  const head = v.getBigUint64(0);
  const tail = v.getUint32(8);
  if (head & FLAG_SESSION) return { kind: "session", width: Number(head & 0xffffffffn), height: tail };
  return { kind: "frame", ptsUs: head & PTS_MASK, config: (head & FLAG_CONFIG) !== 0n, keyFrame: (head & FLAG_KEY) !== 0n, size: tail };
}
