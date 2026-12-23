// H.265 Annex B 도우미. NAL 머리는 2바이트, 종류는 (b0 >> 1) & 0x3f. 키는 IRAP(16~21: BLA·IDR·CRA)이고, VPS·SPS·PPS 는 키 앞에 붙여 그대로 디코더에 넣는다(description 없음).
import { nalUnits } from "./avc";

const SPS = 33;
const type = (b: Uint8Array, s: number): number => ((b[s] ?? 0) >> 1) & 0x3f;

export const hevcIsKey = (b: Uint8Array): boolean => nalUnits(b).some(([s]) => type(b, s) >= 16 && type(b, s) <= 21);

/** 첫 SPS 의 profile_tier_level 로 WebCodecs 코덱 글(hev1.<profile>.<compat 뒤집음>.<L|H><level>[.<constraint>…]). SPS 가 없으면 null. */
export function hevcCodecString(b: Uint8Array): string | null {
  const u = nalUnits(b).find(([s]) => type(b, s) === SPS);
  if (!u) return null;
  const r: number[] = []; // 막음 바이트(00 00 03 의 03)를 뺀 앞 13바이트
  for (let i = u[0] + 2, z = 0; i < u[1] && r.length < 13; i++) {
    const v = b[i]!;
    if (z >= 2 && v === 3) { z = 0; continue; }
    z = v === 0 ? z + 1 : 0;
    r.push(v);
  }
  if (r.length < 13) return null;
  // r[0]: vps_id(4) max_sub_layers_minus1(3) nesting(1), r[1]: profile_space(2) tier(1) profile_idc(5), r[2..5]: compat, r[6..11]: constraint, r[12]: level
  let compat = ((r[2]! << 24) | (r[3]! << 16) | (r[4]! << 8) | r[5]!) >>> 0, rev = 0;
  for (let i = 0; i < 32; i++) { rev = ((rev << 1) | (compat & 1)) >>> 0; compat >>>= 1; }
  const cons = r.slice(6, 12);
  while (cons.length && cons[cons.length - 1] === 0) cons.pop();
  return `hev1.${["", "A", "B", "C"][r[1]! >> 6]}${r[1]! & 0x1f}.${rev.toString(16)}.${(r[1]! >> 5) & 1 ? "H" : "L"}${r[12]!}` + cons.map((c) => `.${c.toString(16).toUpperCase()}`).join("");
}
