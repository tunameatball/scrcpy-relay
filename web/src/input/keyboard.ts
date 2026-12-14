// PC 모드 키보드: 화면 밖 textarea 가 키를 받는다(IME 조합 이벤트는 편집 가능한 곳에만 온다).
// 영상을 누르면 이 textarea 로 초점이 오고, 그동안만 키를 Redroid 로 보낸다. 규칙은 keys.ts.
import { keyMessage } from "../coords";
import { imeAction, imeCompose, imeDelete, imeKey } from "../proto";
import { planImeKey, planKey, type ImeKeyPlan, type Shortcut } from "./keys";
import { SendQueue, type EditPath } from "./queue";

export interface KeyboardHooks {
  send: (msg: Uint8Array) => void;
  back: () => void;
  shortcut: (act: Shortcut) => void;
  log: (tag: string, msg: string) => void;
  onFocus: (on: boolean) => void;
  /** 원격 입력기 길(IME_INFO ime=up 일 때). */
  edit?: EditPath;
  /** 마지막으로 받은 입력칸 sid(포커스 알림의 입력기는 보지 않는다, COMPOSE 는 다르면 버린다). */
  sid?: () => number;
  /** 조합 보이기: 지금 조합 글을 COMPOSE 로 보낼지(typing·comp=1·설정 켬·password 아님). */
  compose?: () => boolean;
}

export class Keyboard {
  private readonly down = new Map<string, { keycode: number; meta: number; repeat: number }>();
  private readonly out: SendQueue;
  /** 이번 조합에서 COMPOSE 를 보냈다(취소되면 지운다). */
  private composing = false;

  constructor(private readonly el: HTMLTextAreaElement, private readonly h: KeyboardHooks) {
    // 키·글을 한 줄로: 글은 이어 붙이고 붙여넣기 사이를 띄운다(queue.ts)
    this.out = new SendQueue((m) => h.send(m), { now: () => performance.now(), later: (f, ms) => setTimeout(f, ms), cancel: (t) => clearTimeout(t as number) },
      (via, chars) => { if (via !== "text" || this.out.injects <= 3 || this.out.injects % 50 === 0) h.log("Input", `text via=${via === "text" ? "inject" : via} chars=${chars} injects=${this.out.injects} pastes=${this.out.pastes} edits=${this.out.edits}`); },
      h.edit ?? null);
    el.addEventListener("keydown", (e) => this.onKeyDown(e));
    el.addEventListener("keyup", (e) => this.onKeyUp(e));
    // 조합 보이기: OS IME 가 조합 중인 글을 앱 입력칸에 보인다(COMPOSE). 확정은 그대로 COMMIT(조합을 바꿔 넣는다), 취소는 빈 COMPOSE.
    el.addEventListener("compositionupdate", (e) => {
      if (this.h.compose?.()) { this.out.editOp(imeCompose(e.data ?? "", this.h.sid?.() ?? 0)); this.composing = true; }
    });
    el.addEventListener("compositionend", (e) => {
      if (e.data) this.sendText(e.data, "ime");
      else if (this.composing) this.out.editOp(imeCompose("", this.h.sid?.() ?? 0));
      this.composing = false;
      el.value = "";
    });
    el.addEventListener("input", (e) => {
      const ie = e as InputEvent;
      // 조합 글은 compositionend 에서 보낸다. 조합 아닌 넣기(이모지 고르개 등)만 여기서.
      if (!ie.isComposing && ie.inputType === "insertText" && ie.data) this.sendText(ie.data, "input");
      if (!ie.isComposing) el.value = "";
    });
    el.addEventListener("paste", (e) => {
      e.preventDefault();
      const t = e.clipboardData?.getData("text/plain") ?? "";
      if (t) this.out.text(t, true);
    });
    el.addEventListener("focus", () => h.onFocus(true));
    el.addEventListener("blur", () => { this.releaseAll(); h.onFocus(false); });
  }

  focus(): void {
    if (document.activeElement !== this.el) this.el.focus({ preventScroll: true });
  }

  blur(): void { this.el.blur(); }

  get focused(): boolean { return document.activeElement === this.el; }

  private onKeyDown(e: KeyboardEvent): void {
    const k = { code: e.code, key: e.key, shiftKey: e.shiftKey, ctrlKey: e.ctrlKey, altKey: e.altKey, metaKey: e.metaKey,
      isComposing: e.isComposing, keyCode: e.keyCode, altGraph: e.getModifierState("AltGraph") };
    // 앱 입력칸에 포커스(focus=1 show=1): 모든 글·편집 키를 입력기 길로(한 길이라 앞지르기가 없다)
    const p: ImeKeyPlan = this.h.edit?.typing?.() ? planImeKey(k) : planKey(k);
    switch (p.kind) {
      case "delete":
        e.preventDefault();
        this.out.editOp(imeDelete(p.before, p.after, this.h.sid?.() ?? 0));
        return;
      case "action":
        e.preventDefault();
        if (!e.repeat) this.out.editOp(imeAction(this.h.sid?.() ?? 0));
        return;
      case "imekey":
        e.preventDefault();
        this.out.editOp(imeKey(p.keycode, p.meta, this.h.sid?.() ?? 0));
        return;
      case "compose":
      case "browser":
        return; // 막지 않는다
      case "shortcut":
        e.preventDefault();
        if (!e.repeat) this.h.shortcut(p.act);
        return;
      case "back":
        e.preventDefault();
        if (!e.repeat) this.h.back();
        return;
      case "keycode": {
        e.preventDefault();
        const prev = this.down.get(e.code);
        const repeat = prev ? prev.repeat + 1 : 0;
        this.down.set(e.code, { keycode: p.keycode, meta: p.meta, repeat });
        this.out.key(keyMessage(0, p.keycode, repeat, p.meta));
        return;
      }
      case "text":
        e.preventDefault();
        this.sendText(p.text, "key");
        return;
    }
  }

  private onKeyUp(e: KeyboardEvent): void {
    const d = this.down.get(e.code);
    if (!d) return;
    e.preventDefault();
    this.down.delete(e.code);
    this.out.key(keyMessage(1, d.keycode, 0, d.meta));
  }

  /** 초점을 잃으면 눌린 키를 모두 뗀다(안 그러면 기기 쪽에서 키가 눌린 채 남는다). */
  releaseAll(): void {
    for (const d of this.down.values()) this.out.key(keyMessage(1, d.keycode, 0, d.meta));
    this.down.clear();
  }

  /** 글 조각(키·IME 확정·붙여넣기·고르개). 로그에는 글을 남기지 않고 길이·길만(앱과 같음). */
  sendText(text: string, _from: string): void {
    this.out.text(text);
  }
}
