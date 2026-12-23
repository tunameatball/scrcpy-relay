import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { Keyboard } from "../src/input/keyboard";
import { aboveKeyboard, kbdShape, stripRatio } from "../src/input/phonekbd";
import { parseImeInfo } from "../src/proto";

// 폰 화면 키보드: 안드로이드 Chrome 이 내는 사건 차례를 숨은 입력칸에 되풀이해 앱으로 가는 것(IME_EDIT·키·글)을 보고, 키보드 모양과 영상 자리의 셈을 본다.
// 차례와 기대 바이트는 protocol/phone_kbd_vectors.json.

type Ev = { type: string; key?: string; keyCode?: number; inputType?: string; data?: string; isComposing?: boolean; cancelable?: boolean; value?: string };
const SENT = { 1: "COMMIT", 2: "COMPOSE", 3: "FINISH", 4: "DELETE", 5: "KEY", 6: "ACTION", 8: "PASTE" } as Record<number, string>;
const dec = new TextDecoder();

class FakeArea extends EventTarget {
  value = "";
  focus(): void {}
  blur(): void {}
  setSelectionRange(): void {}
}

function harness(opts: { typing: () => boolean; compose?: () => boolean; stale?: () => boolean; phone?: boolean; secret?: boolean; onEdit?: (p: Uint8Array) => void }) {
  const el = new FakeArea();
  const out: string[] = [], logs: string[] = [];
  const kb = new Keyboard(el as unknown as HTMLTextAreaElement, {
    send: (m) => out.push(m[0] === 0 ? `KEYMSG ${m[1] === 0 ? "down" : "up"} ${new DataView(m.buffer, m.byteOffset).getUint32(2)}` : m[0] === 1 ? `INJECT ${dec.decode(m.subarray(5))}` : `CTRL ${m[0]}`),
    back: () => out.push("BACK"), shortcut: (a) => out.push(`SHORTCUT ${a}`), log: (_t, m) => logs.push(m), onFocus: () => {},
    edit: { up: () => true, typing: opts.typing, send: (p) => {
      opts.onEdit?.(p);
      const op = SENT[p[0]!] ?? String(p[0]);
      if (p[0] === 1 || p[0] === 2 || p[0] === 8) out.push(`${op} ${dec.decode(p.subarray(9))}`);
      else if (p[0] === 4) out.push(`${op} ${new DataView(p.buffer, p.byteOffset).getUint16(5)},${new DataView(p.buffer, p.byteOffset).getUint16(7)}`);
      else out.push(op);
    } },
    sid: () => 3, compose: opts.compose ?? (() => true), staleCommit: opts.stale, secret: () => opts.secret ?? false,
  });
  kb.setPhone(opts.phone ?? true);
  const play = (evs: Ev[]) => {
    for (const e of evs) {
      if (e.value !== undefined) el.value = e.value; // 그 사건 때 브라우저가 가진 값
      const ev = new Event(e.type, { cancelable: e.cancelable ?? false });
      Object.assign(ev, { key: e.key ?? "", code: "", keyCode: e.keyCode ?? 0, inputType: e.inputType ?? "", data: e.data ?? null, isComposing: e.isComposing ?? false,
        shiftKey: false, ctrlKey: false, altKey: false, metaKey: false, repeat: false, getModifierState: () => false });
      el.dispatchEvent(ev);
    }
  };
  return { el, out, logs, kb, play };
}
const settle = () => new Promise((r) => setTimeout(r, 400)); // 보내기 줄(queue.ts)의 틈

const vec = JSON.parse(readFileSync("../protocol/phone_kbd_vectors.json", "utf8")) as {
  cases: { name: string; typing: boolean; compose: boolean; events: Ev[]; typing_off_at?: number; expect: string[] }[];
};
for (const c of vec.cases) {
  test(`폰 키보드 벡터 ${c.name}`, async () => {
    let typing = c.typing;
    const hex: string[] = [];
    const h = harness({ typing: () => typing, compose: () => c.compose && typing, stale: () => !typing, onEdit: (p) => hex.push(Buffer.from(p).toString("hex")) });
    const cut = c.typing_off_at ?? c.events.length;
    h.play(c.events.slice(0, cut));
    typing = c.typing_off_at === undefined ? typing : false;
    h.play(c.events.slice(cut));
    await settle();
    assert.deepEqual(hex, c.expect);
    assert.deepEqual(h.out.filter((x) => /^(INJECT|KEYMSG)/.test(x)), [], "앱의 키로 새지 않는다");
    assert.equal(h.el.value, Keyboard.SENTINEL);
  });
}

test("Gboard 차례의 사건 수(요약 줄 phone_input 의 값)", async () => {
  const gb = vec.cases.find((c) => c.name.startsWith("gboard_en"))!;
  const h = harness({ typing: () => true });
  h.play(gb.events);
  await settle();
  const s = h.kb.takeStats();
  assert.deepEqual([s.keydown, s.key229, s.compUpdate, s.compEnd, s.sent, s.dupDelete], [7, 6, 5, 2, 9, 1]);
  assert.equal(h.kb.takeStats().keydown, 0, "가져가면 0 으로");
});

test("앱 입력칸이 아닐 때 폰 지우기·엔터는 안드로이드 키(DEL 67·ENTER 66)", async () => {
  const h = harness({ typing: () => false });
  const Z = Keyboard.SENTINEL;
  h.play([{ type: "beforeinput", inputType: "deleteContentBackward", cancelable: true, value: Z }, { type: "beforeinput", inputType: "insertLineBreak", cancelable: true, value: Z }]);
  await settle();
  assert.deepEqual(h.out, ["KEYMSG down 67", "KEYMSG up 67", "KEYMSG down 66", "KEYMSG up 66"]);
});

test("PC 길은 그대로: 글자 키는 키코드(앱 단축키), 앱 입력칸이면 COMMIT", async () => {
  const pc = harness({ typing: () => false, phone: false });
  const key = (k: string, code: string, kc: number): Ev[] => [{ type: "keydown", key: k, keyCode: kc, cancelable: true }, { type: "keyup", key: k, keyCode: kc, cancelable: true }];
  // code 가 있는 진짜 PC 키
  const play = (h: ReturnType<typeof harness>, evs: Ev[], code: string) => {
    for (const e of evs) {
      const ev = new Event(e.type, { cancelable: true });
      Object.assign(ev, { key: e.key, code, keyCode: e.keyCode, isComposing: false, shiftKey: false, ctrlKey: false, altKey: false, metaKey: false, repeat: false, getModifierState: () => false });
      h.el.dispatchEvent(ev);
    }
  };
  play(pc, key("a", "KeyA", 65), "KeyA");
  await settle();
  assert.deepEqual(pc.out, ["KEYMSG down 29", "KEYMSG up 29"]);
  const typing = harness({ typing: () => true, phone: false });
  play(typing, key("a", "KeyA", 65), "KeyA");
  await settle();
  assert.deepEqual(typing.out, ["COMMIT a"]);
});

test("PC 앱 입력칸 요약 수(pc_input): 글·지우기·엔터를 보낸 수를 센다", async () => {
  const h = harness({ typing: () => true, phone: false });
  const key = (k: string, code: string, kc: number) => {
    for (const type of ["keydown", "keyup"]) {
      const ev = new Event(type, { cancelable: true });
      Object.assign(ev, { key: k, code, keyCode: kc, isComposing: false, shiftKey: false, ctrlKey: false, altKey: false, metaKey: false, repeat: false, getModifierState: () => false });
      h.el.dispatchEvent(ev);
    }
  };
  key("a", "KeyA", 65); key("Backspace", "Backspace", 8); key("Enter", "Enter", 13);
  await settle();
  assert.deepEqual(h.out, ["COMMIT a", "DELETE 1,0", "ACTION"]);
  const s = h.kb.takeStats();
  assert.deepEqual([s.keydown, s.sent], [3, 3]);
});

test("비밀번호 칸: 글자 수도 로그에 남기지 않는다", async () => {
  for (const secret of [false, true]) {
    const h = harness({ typing: () => true, compose: () => false, secret });
    h.play([{ type: "input", inputType: "insertText", data: "pw1", value: Keyboard.SENTINEL + "pw1" }]);
    await settle();
    assert.deepEqual(h.out, ["COMMIT pw1"]);
    assert.equal(h.logs.length, secret ? 0 : 1);
  }
});

test("PC 로 돌아가면 보초 글자를 치운다", () => {
  const h = harness({ typing: () => false });
  assert.equal(h.el.value, Keyboard.SENTINEL);
  h.kb.setPhone(false);
  assert.equal(h.el.value, "");
});

test("키보드 모양: 칸의 종류와 동작을 따르고, 비밀번호면 추천을 끈다", () => {
  assert.deepEqual(kbdShape({ kind: "text", action: 6 }), { inputmode: "text", enterkeyhint: "done", autocomplete: null });
  assert.deepEqual(kbdShape({ kind: "number", action: 5 }), { inputmode: "numeric", enterkeyhint: "next", autocomplete: null });
  assert.deepEqual(kbdShape({ kind: "password", action: 0 }), { inputmode: "text", enterkeyhint: null, autocomplete: "off" });
});

test("IME_INFO 의 입력기 띠 자리: 모르거나 말이 안 되면 영상 아랫변", () => {
  const info = (s: string) => parseImeInfo(new TextEncoder().encode(s));
  assert.equal(stripRatio(info("ime=up focus=1 show=1 kind=text action=6 sid=3 ime_top=650 disp_h=720 comp=1")), 650 / 720);
  for (const s of ["ime=down", "ime=up focus=1 show=1", "ime=up ime_top=0 disp_h=720", "ime=up ime_top=720 disp_h=720"]) assert.equal(stripRatio(info(s)), 1, s);
});

test("영상 자리: 세로는 가리는 만큼만 줄이고 가운데에 둔다", () => {
  const b = { left: 0, top: 40, width: 400, height: 600 };
  assert.deepEqual(aboveKeyboard(b, true, 700, 1), b, "가리지 않으면 그대로");
  assert.deepEqual(aboveKeyboard(b, true, 352, 1), { left: 100, top: 40, width: 200, height: 300 });
  assert.equal(aboveKeyboard(b, true, 60, 1).height, 80, "너무 작아지지 않는다");
  assert.equal(aboveKeyboard({ ...b, height: 50, width: 33 }, true, 60, 1).height, 50, "본래보다 커지지 않는다");
});

test("영상 자리: 가로는 크기를 두고 입력기 띠가 키보드 위에 오게 민다", () => {
  const b = { left: 50, top: 0, width: 700, height: 360 };
  assert.deepEqual(aboveKeyboard(b, false, 180, 1), { ...b, top: -208 });
  assert.deepEqual(aboveKeyboard(b, false, 180, 0.9), { ...b, top: -172 });
  assert.equal(aboveKeyboard(b, false, 500, 1).top, 0, "가리지 않으면 그대로");
  assert.equal(aboveKeyboard(b, false, -300, 1).top, -360, "화면 밖으로는 밀지 않는다");
});
