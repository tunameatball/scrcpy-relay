// 키보드 보내기 차례. 기기 클립보드는 하나라서 붙여넣기를 잇달아 보내면 뒤 것이 앞 것을 덮을 수 있다(한글 IME 는
// 음절마다 확정한다). 그래서 모든 키·글을 한 줄로 세우고:
// - 글은 TEXT_QUIET_MS 동안 더 오는 것을 이어 붙인 뒤 한 덩어리로 보낸다(INJECT_TEXT 또는 붙여넣기 하나).
// - 붙여넣기 사이는 PASTE_GAP_MS 를 둔다(앞 붙여넣기가 들어간 뒤). 기기 답(ACK)은 공유 서버가 버려 쓸 수 없다.
// - 키(누름·뗌)는 앞에 기다리는 글이 있으면 그 뒤에 보낸다(차례를 지킨다).
// 시계·타이머는 주입한다(시험).
//
// 원격 입력기: 중계기가 IME_INFO ime=up 을 알리면 클립보드로 가던 글(한글·이모지 등 ASCII 아닌 글)은 IME_EDIT COMMIT 으로,
// 붙여넣기는 PASTE 로 보낸다(4000 코드 포인트씩, 붙여넣기 사이 간격 없음). ASCII 글(숫자·문장부호)·글자 키·Enter·지우기·방향키는 그대로
// INJECT_TEXT·키코드다: 포커스 알림이 없으면 입력칸인지 앱 조작인지 모르고, 입력기 길은 입력칸이 없으면 아무 데도 가지 않는다(포커스 알림으로 가른다).
// COMMIT 은 중계기 → adb → 입력기, 키코드는 scrcpy 조작 소켓으로 길이 달라, COMMIT 뒤 키는 KEY_AFTER_EDIT_MS 를 두고 보낸다(앞지르지 않게).
// 포커스 알림이 있으면: 앱 입력칸에 쓰는 중(typing)에는 키도 입력기 길이라 이 틈이 쓰이지 않는다. typing 밖(입력칸에 초점은 있는데 창이 안 보임 focus=1 show=0,
// 닫기 기다림 300ms, 붙여넣기)에는 COMMIT·PASTE 와 키코드가 섞일 수 있어 남긴다.
import { clipboardMessage, textMessage } from "../coords";
import { IME_OP, imeText } from "../proto";
import { injectable, planText } from "./keys";

export const TEXT_QUIET_MS = 30;
/** 붙여넣기 사이 최소 간격. [Redroid Viewer] 가 에뮬레이터에서 재면 그 값으로 맞춘다(아직 안 잼). */
export const PASTE_GAP_MS = 120;
/** 입력기 길(COMMIT·PASTE) 뒤 키코드를 보내기까지 둘 틈. */
export const KEY_AFTER_EDIT_MS = 60;
/** COMMIT·PASTE 한 번의 최대 코드 포인트(앱과 같음). */
export const EDIT_MAX_CP = 4000;
// 붙여넣기는 scrcpy SET_CLIPBOARD paste=1(서버가 KEYCODE_PASTE 를 누름, 앱과 같은 규약). 에뮬레이터에서: 앱 입력칸(EditText, 메시지 작성칸)은
// KEYCODE_PASTE·Ctrl+V 둘 다 받고 16가지 글이 한 글자도 다르지 않았다. Chrome 웹 textarea 는 둘 다 받지 않았다(Chrome 쪽 한계, 앱 입력칸과 무관).

type Item = { kind: "msg"; msg: Uint8Array } | { kind: "edit"; payload: Uint8Array } | { kind: "text"; text: string; at: number; paste: boolean };

/** 원격 입력기 길: up() 이면 send(IME_EDIT payload). typing() 이면(입력칸 포커스) ASCII 글도 COMMIT 으로. */
export interface EditPath { up(): boolean; typing?(): boolean; send(payload: Uint8Array): void }

export type TextVia = "text" | "clipboard" | "commit" | "paste";

export interface Clock { now(): number; later(fn: () => void, ms: number): unknown; cancel(h: unknown): void }

export class SendQueue {
  private q: Item[] = [];
  private timer: unknown = null;
  private lastPaste = -1e9;
  private lastEdit = -1e9;
  pastes = 0;
  injects = 0;
  edits = 0;

  constructor(private readonly send: (m: Uint8Array) => void, private readonly clock: Clock,
    private readonly onText: (via: TextVia, chars: number) => void = () => {},
    private readonly edit: EditPath | null = null) {}

  /** 키 메시지. 앞에 기다리는 것이 없고 입력기 길 바로 뒤가 아니면 바로. */
  key(msg: Uint8Array): void {
    if (!this.q.length && this.clock.now() - this.lastEdit >= KEY_AFTER_EDIT_MS) { this.send(msg); return; }
    this.q.push({ kind: "msg", msg });
    if (this.q.length === 1) this.arm(this.lastEdit + KEY_AFTER_EDIT_MS - this.clock.now());
  }

  /** 입력기 편집(DELETE·ACTION·KEY). 앞에 기다리는 글이 있으면 그 뒤에(같은 길이라 틈은 두지 않는다). */
  editOp(payload: Uint8Array): void {
    if (!this.q.length) { this.edit?.send(payload); this.lastEdit = this.clock.now(); return; }
    this.q.push({ kind: "edit", payload });
  }

  /** 글 조각. 바로 앞이 같은 종류의 글이면 이어 붙인다(붙여넣기는 따로). */
  text(t: string, paste = false): void {
    if (!t) return;
    const last = this.q[this.q.length - 1];
    const now = this.clock.now();
    if (last && last.kind === "text" && !paste && !last.paste) { last.text += t; last.at = now; }
    else this.q.push({ kind: "text", text: t, at: now, paste });
    this.arm(TEXT_QUIET_MS);
  }

  private arm(ms: number): void {
    if (this.timer !== null) this.clock.cancel(this.timer);
    this.timer = this.clock.later(() => { this.timer = null; this.pump(); }, ms);
  }

  /** 줄 앞에서부터 보낼 수 있는 만큼 보낸다. */
  pump(): void {
    const now = this.clock.now();
    while (this.q.length) {
      const it = this.q[0]!;
      if (it.kind === "edit") { this.q.shift(); this.edit?.send(it.payload); this.lastEdit = now; continue; }
      if (it.kind === "msg") {
        const wait = this.lastEdit + KEY_AFTER_EDIT_MS - now;
        if (wait > 0) { this.arm(wait); return; }
        this.q.shift(); this.send(it.msg); continue;
      }
      const quiet = now - it.at;
      if (quiet < TEXT_QUIET_MS && this.q.length === 1) { this.arm(TEXT_QUIET_MS - quiet); return; }
      if (this.edit?.up()) {
        const t = it.text.replace(/\r\n?/g, "\n");
        if (t && (it.paste || this.edit.typing?.() || !injectable(t))) {
          this.q.shift();
          const cps = [...t];
          for (let i = 0; i < cps.length; i += EDIT_MAX_CP) this.edit.send(imeText(it.paste ? IME_OP.PASTE : IME_OP.COMMIT, cps.slice(i, i + EDIT_MAX_CP).join("")));
          this.lastEdit = now;
          this.edits++;
          this.onText(it.paste ? "paste" : "commit", cps.length);
          continue;
        }
      }
      const p = planText(it.text);
      if (!p) { this.q.shift(); continue; }
      if (p.via === "clipboard") {
        const wait = this.lastPaste + PASTE_GAP_MS - now;
        if (wait > 0) { this.arm(wait); return; }
        this.q.shift();
        this.send(clipboardMessage(p.text, true));
        this.lastPaste = now;
        this.pastes++;
        this.onText("clipboard", [...p.text].length);
      } else {
        this.q.shift();
        for (const part of p.parts) this.send(textMessage(part));
        this.injects++;
        this.onText("text", it.text.length);
      }
    }
  }

  get pending(): number { return this.q.length; }
}
