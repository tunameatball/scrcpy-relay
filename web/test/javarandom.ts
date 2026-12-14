// java.util.Random 그대로(48비트 LCG). 앱 시험(JitterReplay, AvJudge 시험)과 같은 난수 열을 만들어 Kotlin 결과와 숫자를 맞춰 본다.
const MUL = 0x5deece66dn;
const ADD = 0xbn;
const MASK = (1n << 48n) - 1n;

export class JavaRandom {
  private seed: bigint;

  constructor(seed: number | bigint) {
    this.seed = (BigInt(seed) ^ MUL) & MASK;
  }

  private next(bits: number): number {
    this.seed = (this.seed * MUL + ADD) & MASK;
    const v = Number(this.seed >> BigInt(48 - bits));
    return v | 0; // (int) 로 자름
  }

  nextDouble(): number {
    return (this.next(26) * 2 ** 27 + this.next(27)) * 2 ** -53;
  }

  nextInt(bound: number): number {
    if ((bound & -bound) === bound) return Number((BigInt(bound) * BigInt(this.next(31))) >> 31n);
    for (;;) {
      const bits = this.next(31);
      const val = bits % bound;
      if (((bits - val + (bound - 1)) | 0) >= 0) return val;
    }
  }
}
