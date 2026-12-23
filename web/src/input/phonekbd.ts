// 폰 화면 키보드의 셈(브라우저 없이 시험한다): 앱 입력칸 종류에 맞는 키보드 모양, 키보드가 가린 만큼 영상 옮기기.
import type { ImeInfo } from "../proto";

export interface Box { left: number; top: number; width: number; height: number }

const INPUTMODE: Record<string, string> = { number: "numeric", decimal: "decimal", phone: "tel", email: "email", uri: "url" };
/** 안드로이드 IME_ACTION: 2 go · 3 search · 4 send · 5 next · 6 done */
const ENTER: Record<number, string> = { 2: "go", 3: "search", 4: "send", 5: "next", 6: "done" };

/** 숨은 입력칸의 속성(null 이면 뗀다). autocomplete=off 는 키보드에 "추천하지 말라"(NO_SUGGESTIONS)로 전해져 한글 조합이 되지 않을 수 있으므로
 *  비밀번호일 때만 둔다: 그때는 키보드가 글을 배우거나 추천하지 않는 쪽이 중요하고, 조합 보이기도 하지 않는다. */
export function kbdShape(i: Pick<ImeInfo, "kind" | "action">): { inputmode: string; enterkeyhint: string | null; autocomplete: string | null } {
  return { inputmode: INPUTMODE[i.kind] ?? "text", enterkeyhint: ENTER[i.action] ?? null, autocomplete: i.kind === "password" ? "off" : null };
}

/** 기기 화면 높이에서 입력기 띠 윗변의 자리(0~1). 안드로이드는 앱의 입력창을 이 선 바로 위에 붙인다. 모르면 1(영상 아랫변). */
export function stripRatio(i: Pick<ImeInfo, "imeTop" | "dispH">): number {
  return i.imeTop > 0 && i.imeTop < i.dispH ? i.imeTop / i.dispH : 1;
}

const GAP = 12;        // 영상과 키보드 사이(CSS px)
const GAP_OVER = 28;   // 가로: 앱 입력창 아래로 이만큼 더 보인다
const MIN_H = 80;      // 세로에서 이보다 작게 줄이지 않는다

/** 키보드 윗변(kbTop)에 가리지 않게 영상 칸을 옮긴다. 세로는 가리는 만큼만 줄이고, 가로는 줄이면 글자를 읽을 수 없어 크기를 두고 위로 민다. */
export function aboveKeyboard(b: Box, portrait: boolean, kbTop: number, strip: number): Box {
  if (!portrait) return { ...b, top: b.top - Math.min(b.height, Math.max(0, b.top + strip * b.height - (kbTop - GAP_OVER))) };
  if (b.top + b.height <= kbTop - GAP) return b;
  const height = Math.min(b.height, Math.max(MIN_H, kbTop - GAP - b.top)), width = b.height ? b.width * height / b.height : 0;
  return { left: b.left + (b.width - width) / 2, top: b.top, width, height };
}
