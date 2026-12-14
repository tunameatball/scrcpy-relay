// 화면(캔버스) 좌표 → 영상 좌표와 scrcpy 터치 메시지. 좌표는 지금 영상 크기 기준이어야 한다(아니면 서버가 버린다).

export interface Box { left: number; top: number; width: number; height: number }

/** 비율을 지켜 [box] 안에 들어가는 영상 자리(레터박스). */
export function fit(box: Box, vw: number, vh: number): Box {
  const s = Math.min(box.width / vw, box.height / vh);
  const w = vw * s, h = vh * s;
  return { left: box.left + (box.width - w) / 2, top: box.top + (box.height - h) / 2, width: w, height: h };
}

/** 화면 점 → 영상 점(영상 밖이면 가장자리로 붙인다). */
export function toVideo(box: Box, vw: number, vh: number, x: number, y: number): [number, number] {
  return mapToVideo(fit(box, vw, vh), vw, vh, x, y);
}

/** 화면 위 영상 자리 [r](fit 결과) 안의 점 → 영상 좌표(가장자리로 묶음). */
export function mapToVideo(r: Box, vw: number, vh: number, x: number, y: number): [number, number] {
  const vx = Math.round(((x - r.left) / r.width) * vw);
  const vy = Math.round(((y - r.top) / r.height) * vh);
  return [Math.min(Math.max(vx, 0), vw - 1), Math.min(Math.max(vy, 0), vh - 1)];
}

export const ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2;

/** scrcpy 마우스 pointerId(control_msg.h). 브라우저 손가락은 PointerEvent.pointerId 를 그대로 쓴다. */
export const POINTER_MOUSE = -1n;
/** 안드로이드 MotionEvent 버튼: 마우스 왼쪽. */
export const BUTTON_PRIMARY = 1;

/** scrcpy 터치(type 2): u8 2 · u8 action · i64 pointerId · i32 x · i32 y · u16 w · u16 h · u16 pressure · i32 actionButton · i32 buttons = 32바이트. */
export function touchMessage(action: number, pointerId: bigint, x: number, y: number, vw: number, vh: number, pressure: number,
  actionButton = 0, buttons = 0): Uint8Array {
  const out = new Uint8Array(32);
  const v = new DataView(out.buffer);
  v.setUint8(0, 2); v.setUint8(1, action);
  v.setBigInt64(2, pointerId);
  v.setInt32(10, x); v.setInt32(14, y);
  v.setUint16(18, vw); v.setUint16(20, vh);
  v.setUint16(22, Math.round(Math.min(Math.max(pressure, 0), 1) * 0xffff));
  v.setInt32(24, actionButton); v.setInt32(28, buttons);
  return out;
}

/** -1..1 을 scrcpy 고정소수 i16 으로(sc_float_to_i16fp). */
function i16fp(f: number): number {
  const x = Math.round(Math.min(Math.max(f, -1), 1) * 0x8000);
  return Math.min(x, 0x7fff);
}

/**
 * scrcpy 휠(type 3): u8 3 · i32 x · i32 y · u16 w · u16 h · i16 hscroll · i16 vscroll · i32 buttons = 21바이트.
 * hscroll·vscroll 은 칸 수(위·왼쪽이 +)를 16 으로 나눠 [-1,1] 고정소수로 싣는다(서버가 16 을 곱한다).
 */
export function scrollMessage(x: number, y: number, vw: number, vh: number, hScroll: number, vScroll: number): Uint8Array {
  const out = new Uint8Array(21);
  const v = new DataView(out.buffer);
  v.setUint8(0, 3);
  v.setInt32(1, x); v.setInt32(5, y);
  v.setUint16(9, vw); v.setUint16(11, vh);
  v.setInt16(13, i16fp(hScroll / 16)); v.setInt16(15, i16fp(vScroll / 16));
  v.setInt32(17, 0);
  return out;
}

/** 키(type 0): u8 0 · u8 action · i32 keycode · i32 repeat · i32 meta = 14바이트. 홈 3, 최근 앱 187. */
export function keyMessage(action: 0 | 1, keycode: number, repeat = 0, meta = 0): Uint8Array {
  const out = new Uint8Array(14);
  const v = new DataView(out.buffer);
  v.setUint8(0, 0); v.setUint8(1, action); v.setInt32(2, keycode); v.setInt32(6, repeat); v.setInt32(10, meta);
  return out;
}

const utf8 = new TextEncoder();

/** 글(type 1 INJECT_TEXT): u8 1 · u32 len · UTF-8. 서버가 KeyCharacterMap 으로 키 이벤트로 바꾼다 — 그래서 ASCII 인쇄 글자만 넣는다. 300바이트까지. */
export const TEXT_MAX = 300;
export function textMessage(text: string): Uint8Array {
  const b = utf8.encode(text);
  const out = new Uint8Array(5 + b.length);
  const v = new DataView(out.buffer);
  v.setUint8(0, 1); v.setUint32(1, b.length);
  out.set(b, 5);
  return out;
}

/**
 * 클립보드(type 9 SET_CLIPBOARD): u8 9 · u64 sequence · u8 paste · u32 len · UTF-8. paste=1 이면 기기가 붙여넣기까지 한다.
 * sequence 0 = 답(ACK) 없음(공유 서버는 기기 → 앱 메시지를 버린다). INJECT_TEXT 로 못 넣는 글자(한글·이모지·전각 등)에 쓴다.
 */
export function clipboardMessage(text: string, paste = true): Uint8Array {
  const b = utf8.encode(text);
  const out = new Uint8Array(14 + b.length);
  const v = new DataView(out.buffer);
  v.setUint8(0, 9); v.setBigUint64(1, 0n); v.setUint8(9, paste ? 1 : 0); v.setUint32(10, b.length);
  out.set(b, 14);
  return out;
}

/** 뒤로(type 4 BACK_OR_SCREEN_ON): u8 4 · u8 action. */
export const backMessage = (action: 0 | 1): Uint8Array => new Uint8Array([4, action]);
