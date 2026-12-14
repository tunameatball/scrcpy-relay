// H.264 Annex B 도우미. Redroid 는 키프레임 패킷에 [SPS, PPS, SEI, IDR] 을 넣고 플래그를 세우지 않는다(앱 scrcpy/H264.kt 와 같은 판단).

export const NAL_IDR = 5;
export const NAL_SPS = 7;

/** 시작 코드(00 00 01 / 00 00 00 01) 뒤 NAL 들의 [시작, 끝) 자리. */
export function nalUnits(b: Uint8Array): [number, number][] {
  const starts: number[] = [];
  for (let i = 0; i + 2 < b.length; i++) {
    if (b[i] === 0 && b[i + 1] === 0 && b[i + 2] === 1) { starts.push(i + 3); i += 2; }
  }
  return starts.map((s, k) => {
    let e = k + 1 < starts.length ? starts[k + 1]! - 3 : b.length;
    if (e > s && b[e - 1] === 0) e--; // 4바이트 시작 코드의 앞 0
    return [s, e] as [number, number];
  });
}

export function nalTypes(b: Uint8Array): number[] {
  return nalUnits(b).map(([s]) => (b[s] ?? 0) & 0x1f);
}

export const hasType = (b: Uint8Array, t: number): boolean => nalTypes(b).includes(t);

/** 첫 SPS 의 profile_idc·constraint·level_idc 로 WebCodecs 코덱 글(avc1.PPCCLL). SPS 가 없으면 null. */
export function codecString(b: Uint8Array): string | null {
  for (const [s, e] of nalUnits(b)) {
    if (((b[s] ?? 0) & 0x1f) === NAL_SPS && e - s >= 4) {
      const hex = (x: number) => x.toString(16).padStart(2, "0");
      return `avc1.${hex(b[s + 1]!)}${hex(b[s + 2]!)}${hex(b[s + 3]!)}`;
    }
  }
  return null;
}
