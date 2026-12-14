// PC 키보드 글자 종류별 시험 표(특수문자도 놓치지 않게).
import { test } from "node:test";
import assert from "node:assert/strict";
import { planKey, planText, META_SHIFT, type KeyLike } from "../src/input/keys";
import { textMessage, clipboardMessage, keyMessage } from "../src/coords";

const k = (code: string, key: string, mod: Partial<KeyLike> = {}): KeyLike =>
  ({ code, key, shiftKey: false, ctrlKey: false, altKey: false, metaKey: false, ...mod });

test("keys: 글자·공백은 키코드(Shift 메타), 이름 있는 키는 키코드, Esc 는 뒤로", () => {
  assert.deepEqual(planKey(k("KeyA", "a")), { kind: "keycode", keycode: 29, meta: 0 });
  assert.deepEqual(planKey(k("KeyZ", "Z", { shiftKey: true })), { kind: "keycode", keycode: 54, meta: META_SHIFT });
  assert.deepEqual(planKey(k("Space", " ")), { kind: "keycode", keycode: 62, meta: 0 });
  assert.deepEqual(planKey(k("Enter", "Enter")), { kind: "keycode", keycode: 66, meta: 0 });
  assert.deepEqual(planKey(k("NumpadEnter", "Enter")), { kind: "keycode", keycode: 66, meta: 0 });
  assert.deepEqual(planKey(k("Backspace", "Backspace")), { kind: "keycode", keycode: 67, meta: 0 });
  assert.deepEqual(planKey(k("Delete", "Delete")), { kind: "keycode", keycode: 112, meta: 0 });
  assert.deepEqual(planKey(k("Tab", "Tab", { shiftKey: true })), { kind: "keycode", keycode: 61, meta: META_SHIFT });
  assert.deepEqual(planKey(k("ArrowLeft", "ArrowLeft")), { kind: "keycode", keycode: 21, meta: 0 });
  assert.deepEqual(planKey(k("PageDown", "PageDown")), { kind: "keycode", keycode: 93, meta: 0 });
  assert.deepEqual(planKey(k("Escape", "Escape")), { kind: "back" });
});

test("keys: 숫자·문장부호·Shift 글자는 글(INJECT_TEXT 길)", () => {
  for (const [code, key, shift] of [["Digit1", "1", false], ["Digit1", "!", true], ["Minus", "-", false], ["Slash", "?", true],
    ["Quote", "\"", true], ["Backquote", "`", false], ["Backslash", "\\", false], ["BracketLeft", "{", true], ["Numpad7", "7", false]] as const) {
    assert.deepEqual(planKey(k(code, key, { shiftKey: shift })), { kind: "text", text: key }, `${code} ${key}`);
  }
});

test("keys: 맥 Option 글자·죽은 키 뒤 악센트는 글(클립보드 길)", () => {
  assert.deepEqual(planKey(k("KeyE", "é", { altKey: true })), { kind: "text", text: "é" });
  assert.deepEqual(planKey(k("KeyG", "©", { altKey: true })), { kind: "text", text: "©" });
});

test("keys: 단축키는 Ctrl+Alt(⌃⌥)+글자, Alt 만·Ctrl 만·⌘ 는 아니다", () => {
  assert.deepEqual(planKey(k("KeyB", "b", { ctrlKey: true, altKey: true })), { kind: "shortcut", act: "back" });
  assert.deepEqual(planKey(k("KeyF", "ƒ", { ctrlKey: true, altKey: true })), { kind: "shortcut", act: "full" });
  assert.deepEqual(planKey(k("Comma", ",", { ctrlKey: true, altKey: true })), { kind: "shortcut", act: "settings" });
  assert.deepEqual(planKey(k("KeyX", "x", { ctrlKey: true, altKey: true })), { kind: "browser" });
  assert.deepEqual(planKey(k("KeyC", "c", { ctrlKey: true })), { kind: "browser" });
  assert.deepEqual(planKey(k("KeyW", "w", { metaKey: true })), { kind: "browser" });
  assert.deepEqual(planKey(k("KeyB", "b", { ctrlKey: true, altKey: true, metaKey: true })), { kind: "browser" });
  assert.deepEqual(planKey(k("F5", "F5")), { kind: "browser" });
  assert.deepEqual(planKey(k("KeyK", "k", { ctrlKey: true, altKey: true })), { kind: "shortcut", act: "focus" });
  // AltGr(독일 자판 AltGr+Q = @): 단축키가 아니다
  assert.deepEqual(planKey(k("KeyQ", "@", { ctrlKey: true, altKey: true, altGraph: true })), { kind: "browser" });
  assert.deepEqual(planKey(k("ShiftLeft", "Shift", { shiftKey: true })), { kind: "browser" });
});

test("keys: IME 조합 중은 보내지 않는다", () => {
  assert.deepEqual(planKey(k("KeyG", "Process", { keyCode: 229 })), { kind: "compose" });
  assert.deepEqual(planKey(k("KeyG", "ㅎ", { isComposing: true })), { kind: "compose" });
});

// 글자 종류별 표: [이름, 글, 길]
const TABLE: [string, string, "text" | "clipboard"][] = [
  ["영문", "Hello", "text"],
  ["숫자", "0123456789", "text"],
  ["ASCII 특수문자 전부", " !\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~", "text"],
  ["한글 완성형", "안녕하세요", "clipboard"],
  ["한글 자모", "ㅋㅋㅠㅠ", "clipboard"],
  ["한글+영문 섞임", "a한b", "clipboard"],
  ["일본어", "こんにちは", "clipboard"],
  ["중국어", "你好", "clipboard"],
  ["전각", "ＡＢＣ１２３！", "clipboard"],
  ["악센트 라틴", "café naïve", "clipboard"],
  ["통화·기호", "₩€£¥©®™★♥→", "clipboard"],
  ["이모지", "😀", "clipboard"],
  ["이모지 ZWJ·피부색", "👨‍👩‍👧‍👦👍🏽", "clipboard"],
  ["국기", "🇰🇷", "clipboard"],
  ["줄바꿈 섞인 붙여넣기", "a\nb", "clipboard"],
  ["탭 섞임", "a\tb", "clipboard"],
];

test("text: 글자 종류별 길(표)", () => {
  for (const [name, text, via] of TABLE) assert.equal(planText(text)!.via, via, name);
  assert.equal(planText(""), null);
  const long = "x".repeat(650);
  const p = planText(long)!;
  assert.equal(p.via, "text");
  assert.deepEqual(p.via === "text" && p.parts.map((s) => s.length), [300, 300, 50]);
  assert.deepEqual(planText("a\r\nb"), { via: "clipboard", text: "a\nb" });
});

test("text: 메시지 바이트(scrcpy 5.0.1 control_msg)", () => {
  assert.deepEqual([...textMessage("Hi")], [1, 0, 0, 0, 2, 0x48, 0x69]);
  const c = clipboardMessage("한");
  assert.deepEqual([...c], [9, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 3, 0xed, 0x95, 0x9c]);
  const e = clipboardMessage("👍🏽");
  assert.equal(new DataView(e.buffer).getUint32(10), 8);
  assert.deepEqual([...keyMessage(0, 29, 2, META_SHIFT)], [0, 0, 0, 0, 0, 29, 0, 0, 0, 2, 0, 0, 0, 0x41]);
});

import { SendQueue, TEXT_QUIET_MS, PASTE_GAP_MS } from "../src/input/queue";

/** 손으로 돌리는 시계. */
function fakeClock() {
  let t = 0; const timers: { at: number; fn: () => void; id: number }[] = []; let id = 0;
  return {
    now: () => t,
    later: (fn: () => void, ms: number) => { timers.push({ at: t + ms, fn, id: ++id }); return id; },
    cancel: (h: unknown) => { const i = timers.findIndex((x) => x.id === h); if (i >= 0) timers.splice(i, 1); },
    advance(ms: number) {
      const end = t + ms;
      for (;;) {
        timers.sort((a, b) => a.at - b.at);
        const n = timers[0];
        if (!n || n.at > end) break;
        timers.shift(); t = n.at; n.fn();
      }
      t = end;
    },
  };
}
const kind = (m: Uint8Array) => (m[0] === 0 ? `key${m[1]}:${m[5]}${new DataView(m.buffer, m.byteOffset).getInt32(10) & 0x1000 ? "^" : ""}` : m[0] === 1 ? `text:${new TextDecoder().decode(m.subarray(5))}` : `clip${m[9]}:${new TextDecoder().decode(m.subarray(14))}`);

test("queue: 음절마다 확정된 한글은 이어 붙여 붙여넣기 하나로", () => {
  const c = fakeClock(); const sent: string[] = [];
  const q = new SendQueue((m) => sent.push(kind(m)), c);
  q.text("안"); c.advance(10); q.text("녕"); c.advance(10); q.text("하세요");
  assert.deepEqual(sent, []);
  c.advance(TEXT_QUIET_MS);
  assert.deepEqual(sent, ["clip1:안녕하세요"]);
});

test("queue: 붙여넣기 사이는 PASTE_GAP_MS, 뒤의 키는 글 뒤에", () => {
  const c = fakeClock(); const sent: string[] = [];
  const q = new SendQueue((m) => sent.push(kind(m)), c);
  q.text("한"); c.advance(TEXT_QUIET_MS);          // 0+30: 첫 붙여넣기
  q.text("글"); c.advance(TEXT_QUIET_MS);          // 60: 아직 120 안 됨 → 기다림
  q.key(new Uint8Array([0, 0, 0, 0, 0, 66, 0, 0, 0, 0, 0, 0, 0, 0])); // Enter 누름은 '글' 뒤로
  assert.deepEqual(sent, ["clip1:한"]);
  c.advance(PASTE_GAP_MS);
  assert.deepEqual(sent, ["clip1:한", "clip1:글", "key0:66"]);
});

test("queue: 기다리는 것이 없으면 키는 바로, ASCII 글은 INJECT_TEXT", () => {
  const c = fakeClock(); const sent: string[] = [];
  const q = new SendQueue((m) => sent.push(kind(m)), c);
  q.key(new Uint8Array([0, 0, 0, 0, 0, 29, 0, 0, 0, 0, 0, 0, 0, 0]));
  q.text("!"); q.key(new Uint8Array([0, 0, 0, 0, 0, 30, 0, 0, 0, 0, 0, 0, 0, 0]));
  assert.deepEqual(sent, ["key0:29"]);
  c.advance(TEXT_QUIET_MS);
  assert.deepEqual(sent, ["key0:29", "text:!", "key0:30"]);
  assert.equal(q.pending, 0);
});

import { KEY_AFTER_EDIT_MS, EDIT_MAX_CP } from "../src/input/queue";

/** 원격 입력기 길 흉내: up 이면 IME_EDIT 를 받아 op·글로 적는다. */
function editPath(up: boolean, sent: string[]) {
  return {
    up: () => up,
    send: (p: Uint8Array) => {
      const op = p[0] === 1 ? "commit" : p[0] === 8 ? "paste" : `op${p[0]}`;
      sent.push(`${op}:${new TextDecoder().decode(p.subarray(9))}`);
    },
  };
}

test("queue 입력기: 입력기 up 이면 한글은 COMMIT 하나, ASCII 글은 그대로 INJECT_TEXT, 붙여넣기는 PASTE", () => {
  const c = fakeClock(); const sent: string[] = [];
  const q = new SendQueue((m) => sent.push(kind(m)), c, () => {}, editPath(true, sent));
  q.text("안"); c.advance(10); q.text("녕"); c.advance(TEXT_QUIET_MS);
  q.text("!1"); c.advance(TEXT_QUIET_MS);
  q.text("abc", true); c.advance(TEXT_QUIET_MS);
  q.text("붙여", true); q.text("넣기", true); c.advance(TEXT_QUIET_MS);
  assert.deepEqual(sent, ["commit:안녕", "text:!1", "paste:abc", "paste:붙여", "paste:넣기"]);
  assert.equal(q.edits, 4);
});

test("queue 입력기: COMMIT 바로 뒤 키코드는 KEY_AFTER_EDIT_MS 뒤에(길이 달라 앞지르지 않게)", () => {
  const c = fakeClock(); const sent: string[] = [];
  const q = new SendQueue((m) => sent.push(kind(m)), c, () => {}, editPath(true, sent));
  q.text("한글"); c.advance(TEXT_QUIET_MS);
  assert.deepEqual(sent, ["commit:한글"]);
  q.key(new Uint8Array([0, 0, 0, 0, 0, 67, 0, 0, 0, 0, 0, 0, 0, 0])); // Backspace
  assert.deepEqual(sent, ["commit:한글"]);
  c.advance(KEY_AFTER_EDIT_MS - 1);
  assert.deepEqual(sent, ["commit:한글"]);
  c.advance(1);
  assert.deepEqual(sent, ["commit:한글", "key0:67"]);
  q.key(new Uint8Array([0, 1, 0, 0, 0, 67, 0, 0, 0, 0, 0, 0, 0, 0]));
  assert.deepEqual(sent, ["commit:한글", "key0:67", "key1:67"]); // 틈이 지났으면 바로
});

test("queue 입력기: 입력기 down 이면 예전 길(클립보드), 긴 글은 4000 코드 포인트씩", () => {
  const c = fakeClock(); const sent: string[] = [];
  const q = new SendQueue((m) => sent.push(kind(m)), c, () => {}, editPath(false, sent));
  q.text("한글"); c.advance(TEXT_QUIET_MS);
  assert.deepEqual(sent, ["clip1:한글"]);
  const s2: string[] = [];
  const q2 = new SendQueue((m) => s2.push(kind(m)), c, () => {}, editPath(true, s2));
  q2.text("가".repeat(EDIT_MAX_CP) + "😀😀"); c.advance(TEXT_QUIET_MS);
  assert.equal(s2.length, 2);
  assert.equal([...s2[0]!.slice(7)].length, EDIT_MAX_CP);
  assert.equal(s2[1], "commit:😀😀");
});

import { planImeKey } from "../src/input/keys";

test("keys 입력칸 포커스: 입력칸 포커스면 글자·숫자는 글, 지우기·Enter·방향키는 입력기 편집, 단축키·Esc·조합은 그대로", () => {
  const k = (code: string, key: string, mods: Partial<{ shiftKey: boolean; ctrlKey: boolean; altKey: boolean; metaKey: boolean; isComposing: boolean }> = {}) =>
    planImeKey({ code, key, shiftKey: false, ctrlKey: false, altKey: false, metaKey: false, ...mods });
  assert.deepEqual(k("KeyA", "a"), { kind: "text", text: "a" });
  assert.deepEqual(k("KeyA", "A", { shiftKey: true }), { kind: "text", text: "A" });
  assert.deepEqual(k("Space", " "), { kind: "text", text: " " });
  assert.deepEqual(k("Digit1", "1"), { kind: "text", text: "1" });
  assert.deepEqual(k("Backspace", "Backspace"), { kind: "delete", before: 1, after: 0 });
  assert.deepEqual(k("Delete", "Delete"), { kind: "delete", before: 0, after: 1 });
  assert.deepEqual(k("Enter", "Enter"), { kind: "action" });
  assert.deepEqual(k("NumpadEnter", "Enter"), { kind: "action" });
  assert.deepEqual(k("ArrowLeft", "ArrowLeft"), { kind: "imekey", keycode: 21, meta: 0 });
  assert.deepEqual(k("Tab", "Tab", { shiftKey: true }), { kind: "imekey", keycode: 61, meta: META_SHIFT });
  assert.deepEqual(k("Escape", "Escape"), { kind: "back" });
  assert.deepEqual(k("KeyB", "b", { ctrlKey: true, altKey: true }), { kind: "shortcut", act: "back" });
  assert.deepEqual(k("KeyC", "c", { ctrlKey: true }), { kind: "browser" });
  assert.deepEqual(k("KeyA", "Process", { isComposing: true }), { kind: "compose" });
  assert.deepEqual(k("Insert", "Insert"), { kind: "browser" });
});

test("queue 입력칸 포커스: 입력칸 포커스면 ASCII 글도 COMMIT, 편집은 앞의 글 뒤에 틈 없이", () => {
  const c = fakeClock(); const sent: string[] = [];
  const path = { up: () => true, typing: () => true, send: (p: Uint8Array) => sent.push(p[0] === 1 ? `commit:${new TextDecoder().decode(p.subarray(9))}` : `op${p[0]}`) };
  const q = new SendQueue((m) => sent.push(kind(m)), c, () => {}, path);
  q.text("hi"); q.editOp(new Uint8Array([4, 0, 0, 0, 0, 0, 1, 0, 0])); q.text("!");
  assert.deepEqual(sent, []);
  c.advance(TEXT_QUIET_MS);
  assert.deepEqual(sent, ["commit:hi", "op4", "commit:!"]);
  q.editOp(new Uint8Array([6, 0, 0, 0, 0]));
  assert.deepEqual(sent, ["commit:hi", "op4", "commit:!", "op6"]); // 기다리는 것이 없으면 바로
});
