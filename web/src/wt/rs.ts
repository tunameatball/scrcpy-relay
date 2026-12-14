// 리드-솔로몬 GF(2^8), 다항식 0x11D, Backblaze 행렬(방데르몽드 × 위 data 행 역행렬) — 중계기 klauspost/reedsolomon 기본·앱 ReedSolomon.kt 와 같다.
// 데이터 샤드 뒤에 패리티 샤드가 온다. 시험: web/test/wt.test.ts(중계기와 같은 표·바이트).

const LOG = new Int32Array(256);
const EXP = new Int32Array(512);
let MUL: Uint8Array[] | null = null; // MUL[a][b] = a·b, 처음 쓸 때 만든다(64KiB)

{
  let x = 1;
  for (let i = 0; i < 255; i++) {
    EXP[i] = x; LOG[x] = i;
    x <<= 1;
    if (x & 0x100) x ^= 0x11d;
  }
  for (let i = 255; i < 512; i++) EXP[i] = EXP[i - 255]!;
}

const mul = (a: number, b: number): number => (a === 0 || b === 0 ? 0 : EXP[LOG[a]! + LOG[b]!]!);
const div = (a: number, b: number): number => (a === 0 ? 0 : EXP[(LOG[a]! - LOG[b]! + 255) % 255]!);
/** a^n (0^0 = 1, Backblaze 와 같다). */
const gexp = (a: number, n: number): number => (n === 0 ? 1 : a === 0 ? 0 : EXP[(LOG[a]! * n) % 255]!);

function mulTable(): Uint8Array[] {
  if (!MUL) {
    MUL = [];
    for (let a = 0; a < 256; a++) {
      const r = new Uint8Array(256);
      for (let b = 0; b < 256; b++) r[b] = mul(a, b);
      MUL.push(r);
    }
  }
  return MUL;
}

function times(a: number[][], b: number[][]): number[][] {
  return a.map((row) => b[0]!.map((_, c) => {
    let v = 0;
    for (let k = 0; k < b.length; k++) v ^= mul(row[k]!, b[k]![c]!);
    return v;
  }));
}

/** 가우스-요르단 역행렬. 특이하면 예외. */
function invert(m: number[][]): number[][] {
  const n = m.length;
  const w = m.map((row, r) => [...row, ...Array.from({ length: n }, (_, c) => (c === r ? 1 : 0))]);
  for (let r = 0; r < n; r++) {
    if (w[r]![r] === 0) {
      let s = r + 1;
      while (s < n && w[s]![r] === 0) s++;
      if (s === n) throw new Error("singular matrix");
      [w[r], w[s]] = [w[s]!, w[r]!];
    }
    const rr = w[r]!;
    if (rr[r] !== 1) {
      const k = div(1, rr[r]!);
      for (let c = 0; c < 2 * n; c++) rr[c] = mul(rr[c]!, k);
    }
    for (let o = 0; o < n; o++) {
      const ro = w[o]!;
      if (o === r || ro[r] === 0) continue;
      const k = ro[r]!;
      for (let c = 0; c < 2 * n; c++) ro[c] = ro[c]! ^ mul(k, rr[c]!);
    }
  }
  return w.map((row) => row.slice(n));
}

const cache = new Map<number, ReedSolomon>();

export class ReedSolomon {
  readonly total: number;
  private readonly matrix: number[][];

  /** 같은 (data, parity) 는 행렬을 한 번만 만든다. */
  static of(data: number, parity: number): ReedSolomon {
    const k = data * 256 + parity;
    let r = cache.get(k);
    if (!r) {
      r = new ReedSolomon(data, parity);
      if (cache.size > 64) cache.clear();
      cache.set(k, r);
    }
    return r;
  }

  constructor(readonly data: number, readonly parity: number) {
    if (data < 1 || data > 255 || parity < 0 || data + parity > 256) throw new Error(`bad rs ${data}+${parity}`);
    this.total = data + parity;
    const vand = Array.from({ length: this.total }, (_, r) => Array.from({ length: data }, (_, c) => gexp(r, c)));
    this.matrix = times(vand, invert(vand.slice(0, data).map((row) => [...row])));
  }

  /** 데이터 샤드로 패리티 샤드를 채운다(같은 크기). 시험용. */
  encode(shards: Uint8Array[]): void {
    const size = shards[0]!.length;
    for (let p = 0; p < this.parity; p++) {
      const out = shards[this.data + p]!;
      out.fill(0);
      for (let j = 0; j < this.data; j++) mulAdd(this.matrix[this.data + p]![j]!, shards[j]!, out, size);
    }
  }

  /** 빠진 데이터 샤드(null)를 채운다. 있는 샤드가 data 개 이상이어야 한다. 되살린 데이터 샤드 수. 패리티 자리는 채우지 않는다. */
  reconstructData(shards: (Uint8Array | null)[], size: number): number {
    const missing: number[] = [];
    for (let i = 0; i < this.data; i++) if (!shards[i]) missing.push(i);
    if (!missing.length) return 0;
    const present: number[] = [];
    for (let i = 0; i < this.total && present.length < this.data; i++) if (shards[i]) present.push(i);
    if (present.length < this.data) throw new Error(`not enough shards ${present.length}/${this.data}`);
    const inv = invert(present.map((i) => [...this.matrix[i]!]));
    for (const m of missing) {
      const out = new Uint8Array(size);
      for (let j = 0; j < this.data; j++) mulAdd(inv[m]![j]!, shards[present[j]!]!, out, size);
      shards[m] = out;
    }
    return missing.length;
  }
}

function mulAdd(c: number, src: Uint8Array, dst: Uint8Array, size: number): void {
  if (c === 0) return;
  const t = mulTable()[c]!;
  for (let k = 0; k < size; k++) dst[k] = dst[k]! ^ t[src[k]!]!;
}
