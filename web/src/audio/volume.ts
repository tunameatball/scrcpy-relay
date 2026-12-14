// 웹 자체 소리 크기(앱과 같은 규칙). 받는 쪽에서만 줄인다(0~100%, 기본 100%). 서버·중계기는 그대로.
// 곡선: 0% 는 소리 없음, 그 밖은 dB 로 고르게 — 100% 0dB, 50% −20dB, 10% −36dB(VOLUME_RANGE_DB 범위). 사람 귀는 크기를 로그로 느껴
// 직선(gain = p/100)이면 위쪽 절반이 거의 같게 들린다.
export const VOLUME_DEFAULT = 100;
export const VOLUME_STEP = 5;
export const VOLUME_RANGE_DB = 40;

/** 저장값·입력값 → 0~100 의 STEP 배수. 틀리면 기본값. */
export function clampVolume(v: unknown): number {
  const n = typeof v === "string" ? Number(v) : typeof v === "number" ? v : NaN;
  if (!Number.isFinite(n)) return VOLUME_DEFAULT;
  return Math.min(100, Math.max(0, Math.round(n / VOLUME_STEP) * VOLUME_STEP));
}

/** 소리 크기(%) → dB(0% 는 −Infinity). */
export function volumeDb(pct: number): number {
  return pct <= 0 ? -Infinity : ((pct - 100) * VOLUME_RANGE_DB) / 100;
}

/** 소리 크기(%) → 곱할 이득(0~1). */
export function volumeGain(pct: number): number {
  return pct <= 0 ? 0 : Math.pow(10, volumeDb(pct) / 20);
}
