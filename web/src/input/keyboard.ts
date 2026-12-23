// 키보드: 숨은 textarea 가 키를 받는다(IME 조합 이벤트는 편집 가능한 곳에만 온다).
// PC: 영상을 누르면 이 textarea 로 초점이 오고, 그동안만 키를 Redroid 로 보낸다. 규칙은 keys.ts.
// 폰(setPhone): 화면 키보드는 키 코드를 거의 주지 않는다(229). 글은 조합·input 으로, 지우기·엔터는 beforeinput/input 의 inputType 으로 받는다.
// 빈 칸에서는 안드로이드 Chrome 이 지우기 사건을 내지 않을 수 있어 보초 글자(ZWSP) 하나를 늘 두고, 그것이 지워지면 DELETE 를 보낸 뒤 되살린다.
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
  /** 비밀번호 칸: 글자 수도 로그에 남기지 않는다. */
  secret?: () => boolean;
  /** 폰: 앱 입력칸이 방금 닫혔다. 그 뒤 화면 키보드가 털어내는 조합 확정은 버린다(앱은 COMPOSE 로 이미 보였고 입력칸과 함께 확정했다). */
  staleCommit?: () => boolean;
}

/** 입력 사건 수(글은 세지 않는다). 앱 입력칸 하나를 쓰는 동안의 것을 main 이 한 줄(`phone_input`·`pc_input`)로 남긴다. */
export interface InputStats {
  keydown: number; key229: number; compUpdate: number; compEnd: number; beforeinput: number; input: number;
  sent: number; staleDrop: number; dupDelete: number;
}
const zeroStats = (): InputStats => ({ keydown: 0, key229: 0, compUpdate: 0, compEnd: 0, beforeinput: 0, input: 0, sent: 0, staleDrop: 0, dupDelete: 0 });
const hasDocument = typeof document !== "undefined";

/** 폰 화면 키보드에서 우리가 직접 보내는 편집(지우기·엔터). */
const isEditType = (t: string): boolean =>
  t === "deleteContentBackward" || t === "deleteWordBackward" || t === "deleteContentForward" || t === "insertLineBreak" || t === "insertParagraph";

export class Keyboard {
  private readonly down = new Map<string, { keycode: number; meta: number; repeat: number }>();
  private readonly out: SendQueue;
  /** 이번 조합에서 COMPOSE 를 보냈다(취소되면 지운다). */
  private composing = false;
  /** 폰 모드: 보초 글자·inputType 길. */
  private phone = false;
  /** beforeinput 에서 막고 보낸 편집. 안드로이드 Chrome 은 막아도 지우고 input 을 또 낼 수 있어, 뒤따르는 input 에서 두 번 보내지 않게 한다.
   *  다음 keydown·beforeinput 에서 지운다(막으면 input 이 오지 않는 브라우저). */
  private prevented = false;
  private st: InputStats = zeroStats();
  static readonly SENTINEL = "\u200b";

  constructor(private readonly el: HTMLTextAreaElement, private readonly h: KeyboardHooks) {
    // 키·글을 한 줄로: 글은 이어 붙이고 붙여넣기 사이를 띄운다(queue.ts)
    this.out = new SendQueue((m) => h.send(m), { now: () => performance.now(), later: (f, ms) => setTimeout(f, ms), cancel: (t) => clearTimeout(t as number) },
      (via, chars) => { if (!h.secret?.() && (via !== "text" || this.out.injects <= 3 || this.out.injects % 50 === 0)) h.log("Input", `text via=${via === "text" ? "inject" : via} chars=${chars} injects=${this.out.injects} pastes=${this.out.pastes} edits=${this.out.edits}`); },
      h.edit ?? null);
    el.addEventListener("keydown", (e) => {
      this.st.keydown++;
      if (e.keyCode === 229) this.st.key229++;
      this.prevented = false;
      this.onKeyDown(e);
    });
    el.addEventListener("keyup", (e) => this.onKeyUp(e));
    // 조합 보이기: OS IME 가 조합 중인 글을 앱 입력칸에 보인다(COMPOSE). 확정은 그대로 COMMIT(조합을 바꿔 넣는다), 취소는 빈 COMPOSE.
    el.addEventListener("compositionupdate", (e) => {
      this.st.compUpdate++;
      if (this.h.compose?.()) { this.out.editOp(imeCompose(e.data ?? "", this.h.sid?.() ?? 0)); this.composing = true; this.st.sent++; }
    });
    el.addEventListener("compositionend", (e) => {
      this.st.compEnd++;
      if (e.data && this.phone && this.h.staleCommit?.()) this.st.staleDrop++; // 닫힌 입력칸의 글이 앱의 키로 새지 않게
      else if (e.data) this.sendText(e.data, "ime");
      else if (this.composing) { this.out.editOp(imeCompose("", this.h.sid?.() ?? 0)); this.st.sent++; }
      this.composing = false;
      this.resetValue();
    });
    // 폰: 화면 키보드의 지우기·엔터. 막을 수 있으면 여기서 보내고 막는다. 못 막으면 input 에서.
    el.addEventListener("beforeinput", (e) => {
      this.st.beforeinput++;
      this.prevented = false;
      if (!this.phone || e.isComposing || !e.cancelable || !isEditType(e.inputType)) return;
      e.preventDefault();
      this.mobileEdit(e.inputType);
      this.prevented = true;
      this.resetValue();
    });
    el.addEventListener("input", (e) => {
      const ie = e as InputEvent;
      this.st.input++;
      if (this.phone && !ie.isComposing && isEditType(ie.inputType)) {
        if (this.prevented) this.st.dupDelete++; // 막았는데도 브라우저가 지웠다: 보낸 것은 한 번
        else this.mobileEdit(ie.inputType);
        this.prevented = false;
        this.resetValue();
        return;
      }
      // 조합 글은 compositionend 에서 보낸다. 조합 아닌 넣기(이모지 고르개 등)만 여기서.
      if (!ie.isComposing && ie.inputType === "insertText" && ie.data) this.sendText(ie.data, "input");
      if (!ie.isComposing) this.resetValue();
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
    if (!hasDocument || document.activeElement !== this.el) this.el.focus({ preventScroll: true });
  }

  /** 입력 연결을 새로 잇는다: 이미 초점이면 focus() 가 아무것도 하지 않아 화면 키보드가 다시 뜨지 않으므로, 놓았다 다시 잡는다. */
  reconnect(): void {
    if (hasDocument && document.activeElement === this.el) this.el.blur();
    this.el.focus({ preventScroll: true });
  }

  /** 입력 사건 수를 가져가고 0 으로. */
  takeStats(): InputStats { const s = this.st; this.st = zeroStats(); return s; }

  /** 폰 모드: 보초 글자를 두고 inputType 으로 지우기·엔터를 받는다. */
  setPhone(on: boolean): void {
    if (this.phone === on) return;
    this.phone = on;
    this.resetValue();
  }

  private resetValue(): void {
    const v = this.phone ? Keyboard.SENTINEL : "";
    if (this.el.value !== v) this.el.value = v;
    if (this.phone && hasDocument && document.activeElement === this.el) this.el.setSelectionRange(v.length, v.length);
  }

  /** 폰 화면 키보드의 편집(지우기·엔터)을 보낸다. 앱 입력칸이면 입력기 길, 아니면 안드로이드 키(DEL 67·FORWARD_DEL 112·ENTER 66). */
  private mobileEdit(inputType: string): void {
    const typing = this.h.edit?.typing?.() ?? false, sid = this.h.sid?.() ?? 0;
    this.st.sent++;
    if (inputType === "deleteContentForward") { if (typing) this.out.editOp(imeDelete(0, 1, sid)); else this.tapKey(112); }
    else if (inputType.startsWith("delete")) { if (typing) this.out.editOp(imeDelete(1, 0, sid)); else this.tapKey(67); }
    else if (typing) this.out.editOp(imeAction(sid));
    else this.tapKey(66);
  }

  private tapKey(keycode: number): void {
    this.out.key(keyMessage(0, keycode, 0, 0));
    this.out.key(keyMessage(1, keycode, 0, 0));
  }

  blur(): void { this.el.blur(); }

  get focused(): boolean { return hasDocument && document.activeElement === this.el; }

  private onKeyDown(e: KeyboardEvent): void {
    const k = { code: e.code, key: e.key, shiftKey: e.shiftKey, ctrlKey: e.ctrlKey, altKey: e.altKey, metaKey: e.metaKey,
      isComposing: e.isComposing, keyCode: e.keyCode, altGraph: e.getModifierState("AltGraph") };
    // 앱 입력칸에 포커스(focus=1 show=1): 모든 글·편집 키를 입력기 길로(한 길이라 앞지르기가 없다)
    const p: ImeKeyPlan = this.h.edit?.typing?.() ? planImeKey(k) : planKey(k);
    switch (p.kind) {
      case "delete":
        e.preventDefault();
        this.st.sent++;
        this.out.editOp(imeDelete(p.before, p.after, this.h.sid?.() ?? 0));
        return;
      case "action":
        e.preventDefault();
        if (!e.repeat) { this.out.editOp(imeAction(this.h.sid?.() ?? 0)); this.st.sent++; }
        return;
      case "imekey":
        e.preventDefault();
        this.st.sent++;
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
    this.st.sent++;
    this.out.text(text);
  }
}
