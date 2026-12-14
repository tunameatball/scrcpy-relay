// PC 키보드 → scrcpy 조작. DOM 없이 돌아 단위 시험이 된다(web/test/keys.test.ts).
//
// 규칙(scrcpy 의 "mixed" 넣기 방식, 앱과 같은 규약):
// - 글자 A~Z 와 공백: INJECT_KEYCODE(Shift 메타). 앱이 키 이벤트를 받는다.
// - 이름 있는 키(Enter·Backspace·Delete·방향키·Tab·Home·End·PageUp/Down): 키코드. Esc 는 뒤로.
// - 그 밖의 인쇄 글자: ASCII 인쇄 글자(0x20~0x7E)는 INJECT_TEXT, 그 밖(한글·이모지·전각·악센트·기호)은 SET_CLIPBOARD(paste).
//   한 덩어리에 못 넣는 글자가 하나라도 있으면 덩어리 전체를 클립보드로 보낸다(INJECT_TEXT 와 붙여넣기의 차례가 섞이지 않게).
// - 단축키: Ctrl+Alt(맥 ⌃⌥) + 글자. Chrome·Edge(Win·Mac)·Windows 11·macOS 공식 단축키 목록에 겹침 없음.
//   F6 은 Windows Chrome·Edge 가 주소창·창 요소로 초점을 옮겨 페이지가 못 받는다 → 영상↔막대 초점도 Ctrl+Alt+K.
//   AltGr(유럽 자판 = Ctrl+Alt)은 단축키로 보지 않는다. 맥 VoiceOver 를 켜면 ⌃⌥H·M·I·F·Q 는 VoiceOver 가 먼저 쓴다.
// - Ctrl·⌘ 조합(Ctrl+C·⌘W 등)은 브라우저 것이라 보내지 않는다. 붙여넣기(Ctrl+V)는 paste 이벤트로 받는다.
// - IME 조합 중(isComposing·keyCode 229)은 보내지 않는다. 확정 글(compositionend)은 글로.
// - 글·붙여넣기가 실제로 어느 길로 가는지(INJECT_TEXT·클립보드, 원격 입력기가 있으면 COMMIT·PASTE)는 queue.ts 가 정한다.
//   앱 입력칸에 쓰는 중(원격 입력기 포커스 알림 typing)에는 planKey 대신 아래 planImeKey 를 쓴다.

import { TEXT_MAX } from "../coords";

export type Shortcut = "back" | "home" | "recent" | "sound" | "info" | "full" | "settings" | "quit" | "focus";

export type KeyPlan =
  | { kind: "shortcut"; act: Shortcut }
  | { kind: "keycode"; keycode: number; meta: number }
  | { kind: "text"; text: string }
  | { kind: "back" }
  | { kind: "compose" } // IME 가 다룬다: 아무것도 하지 않고 기본 동작을 막지 않는다
  | { kind: "browser" }; // 브라우저 것: 보내지 않고 막지도 않는다

export interface KeyLike {
  code: string; key: string; shiftKey: boolean; ctrlKey: boolean; altKey: boolean; metaKey: boolean;
  isComposing?: boolean; keyCode?: number;
  /** AltGr(유럽 자판): Windows 는 Ctrl+Alt 로 온다. getModifierState("AltGraph"). */
  altGraph?: boolean;
}

export const SHORTCUTS: Record<string, Shortcut> = {
  KeyB: "back", KeyH: "home", KeyS: "recent", KeyM: "sound", KeyI: "info", KeyF: "full", Comma: "settings", KeyQ: "quit", KeyK: "focus",
};

/** 설정 패널에 보일 목록(차례대로). 이름은 i18n 의 key.<동작>. */
export const SHORTCUT_LIST: [Shortcut, string][] = [
  ["back", "B"], ["home", "H"], ["recent", "S"], ["sound", "M"],
  ["info", "I"], ["full", "F"], ["settings", ","], ["quit", "Q"],
  ["focus", "K"],
];

/** 안드로이드 KeyEvent 키코드. */
export const KEYCODE: Record<string, number> = {
  Enter: 66, NumpadEnter: 66, Backspace: 67, Delete: 112, Tab: 61, Space: 62,
  ArrowUp: 19, ArrowDown: 20, ArrowLeft: 21, ArrowRight: 22,
  Home: 122, End: 123, PageUp: 92, PageDown: 93, Insert: 124,
};
for (let i = 0; i < 26; i++) KEYCODE[`Key${String.fromCharCode(65 + i)}`] = 29 + i;

export const META_SHIFT = 0x1 | 0x40; // META_SHIFT_ON | META_SHIFT_LEFT_ON

const PRINTABLE_ASCII = /^[\x20-\x7e]+$/;

/** INJECT_TEXT 로 넣을 수 있는 글인지(ASCII 인쇄 글자만). */
export function injectable(text: string): boolean {
  return PRINTABLE_ASCII.test(text);
}

export function planKey(e: KeyLike): KeyPlan {
  if (e.isComposing || e.keyCode === 229 || e.key === "Process") return { kind: "compose" };
  // AltGr 글자(독일 자판 AltGr+Q = @ 등)는 단축키가 아니라 글이다: 막지 않으면 input 이벤트로 들어와 글로 보낸다.
  if (e.altGraph) return { kind: "browser" };
  // 단축키: Ctrl+Alt(맥 ⌃⌥), ⌘ 없이. code 로 보니 자판 배치·Option 특수문자와 상관없다.
  if (e.ctrlKey && e.altKey && !e.metaKey) {
    const act = SHORTCUTS[e.code];
    return act ? { kind: "shortcut", act } : { kind: "browser" };
  }
  if (e.ctrlKey || e.metaKey) return { kind: "browser" };
  if (e.code === "Escape" || e.key === "Escape") return { kind: "back" };
  // 글자·공백: 키코드(앱 조작용). Alt 만 눌렸으면(맥 Option 특수문자) 글로 넘긴다.
  if (!e.altKey && (/^Key[A-Z]$/.test(e.code) || e.code === "Space") && /^[A-Za-z ]$/.test(e.key)) {
    return { kind: "keycode", keycode: KEYCODE[e.code]!, meta: e.shiftKey ? META_SHIFT : 0 };
  }
  const named = KEYCODE[e.code];
  if (named !== undefined && !/^Key[A-Z]$/.test(e.code) && e.code !== "Space") {
    return { kind: "keycode", keycode: named, meta: e.shiftKey ? META_SHIFT : 0 };
  }
  // 그 밖의 인쇄 글자 하나(문장부호·숫자·Option 글자·죽은 키 뒤 글자)
  if ([...e.key].length === 1) return { kind: "text", text: e.key };
  return { kind: "browser" }; // F1~F12·CapsLock·Shift 혼자 등
}

// ---- 원격 입력기 포커스 알림: 앱 입력칸에 포커스가 있을 때(IME_INFO focus=1 show=1) PC 키의 길 ----
// 글자·숫자·문장부호·공백은 글(COMMIT), 지우기 → DELETE(1,0), 앞지우기 → DELETE(0,1), Enter → ACTION, 방향키·Tab·Home/End·PgUp/Dn → KEY(누름만).
// 단축키·Esc(뒤로)·IME 조합·Ctrl/⌘ 조합은 planKey 와 같다. 입력칸이 아니면 planKey(앱 키코드)를 쓴다.
export type ImeKeyPlan =
  | KeyPlan
  | { kind: "delete"; before: number; after: number }
  | { kind: "action" }
  | { kind: "imekey"; keycode: number; meta: number };

const IME_NAV = new Set(["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "Tab", "Home", "End", "PageUp", "PageDown"]);

export function planImeKey(e: KeyLike): ImeKeyPlan {
  const p = planKey(e);
  if (p.kind !== "keycode") return p;
  if (e.code === "Backspace") return { kind: "delete", before: 1, after: 0 };
  if (e.code === "Delete") return { kind: "delete", before: 0, after: 1 };
  if (e.code === "Enter" || e.code === "NumpadEnter") return { kind: "action" };
  if (IME_NAV.has(e.code)) return { kind: "imekey", keycode: p.keycode, meta: p.meta };
  if (/^[A-Za-z ]$/.test(e.key)) return { kind: "text", text: e.key }; // 글자·공백 키는 글로
  return { kind: "browser" }; // Insert 등: 입력칸에서는 보내지 않는다
}

/** 글 한 덩어리 → 보낼 메시지 종류. ASCII 인쇄 글자만이면 INJECT_TEXT(300바이트씩), 아니면 통째로 클립보드 붙여넣기. */
export function planText(text: string): { via: "text"; parts: string[] } | { via: "clipboard"; text: string } | null {
  const t = text.replace(/\r\n?/g, "\n");
  if (!t) return null;
  if (injectable(t)) {
    const parts: string[] = [];
    for (let i = 0; i < t.length; i += TEXT_MAX) parts.push(t.slice(i, i + TEXT_MAX));
    return { via: "text", parts };
  }
  return { via: "clipboard", text: t };
}
