// 화면 모습 판정("한 엔진, 두 모습"). UA 문자열은 보지 않는다.
// 먼저 입력 장치 미디어 쿼리(pointer·hover), 화면 크기는 보조. 수동 선택(설정 "화면 모습", 주소 ?mode=)이 이긴다.

export type Mode = "phone" | "pc";
export type ModePref = "auto" | Mode;

export interface ModeInput {
  coarse: boolean; // (pointer: coarse)
  noHover: boolean; // (hover: none)
  shortSide: number; // 화면 짧은 변(CSS px)
  pref: ModePref;
  query: string | null; // ?mode=
}

export function decideMode(i: ModeInput): { mode: Mode; why: string } {
  if (i.query === "phone" || i.query === "pc") return { mode: i.query, why: "query" };
  if (i.pref === "phone" || i.pref === "pc") return { mode: i.pref, why: "manual" };
  if (i.coarse && i.noHover) return { mode: "phone", why: "coarse+no_hover" };
  if (i.coarse) return i.shortSide <= 500 ? { mode: "phone", why: "coarse+hover+small" } : { mode: "pc", why: "coarse+hover" };
  return { mode: "pc", why: i.noHover ? "fine_pointer+no_hover" : "fine_pointer+hover" };
}

/** 지금 브라우저 값으로. */
export function readModeInput(pref: ModePref): ModeInput {
  return {
    coarse: matchMedia("(pointer: coarse)").matches,
    noHover: matchMedia("(hover: none)").matches,
    shortSide: Math.min(screen.width, screen.height),
    pref,
    query: new URLSearchParams(location.search).get("mode"),
  };
}

/**
 * 입력 장치가 바뀌면(마우스를 꽂음·태블릿 모드) 다시 판정한다. 창 크기로는 모습을 바꾸지 않는다.
 * 보는 중이면 3초 동안 같은 결과가 이어질 때만 바꾼다(흔들림 없게).
 */
export function watchMode(onChange: () => void): void {
  for (const q of ["(pointer: coarse)", "(hover: none)"]) matchMedia(q).addEventListener("change", onChange);
}
