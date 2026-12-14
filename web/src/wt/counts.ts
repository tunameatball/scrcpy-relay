// WT 받기 셈(앱 FrameAssembler Counts·Stats 칸). 메인은 이 파일만 가져온다(RS 표가 메인 묶음에 들어가지 않게).

/** 창 셈(앱 FrameAssembler 의 Counts). 메인이 1초 창들을 더해 5초 Stats 줄을 만든다(udpLine). */
export class Counts {
  shards = 0; expected = 0; fec = 0; nackSent = 0; nackRecovered = 0; dropIncomplete = 0; frozenMs = 0; reorder = 0; gapMaxMs = 0; frames = 0; late = 0;
  add(o: Counts): void {
    this.shards += o.shards; this.expected += o.expected; this.fec += o.fec; this.nackSent += o.nackSent; this.nackRecovered += o.nackRecovered;
    this.dropIncomplete += o.dropIncomplete; this.frozenMs += o.frozenMs; this.reorder += o.reorder; this.gapMaxMs = Math.max(this.gapMaxMs, o.gapMaxMs);
    this.frames += o.frames; this.late += o.late;
  }
}

export const FRAME_FIELDS = ["udp_loss_pct", "fec_recovered_n", "nack_n", "nack_recovered_n", "frame_drop_incomplete_n", "frozen_loss_ms",
  "reorder_n", "late_shard_n", "shard_gap_max_ms"];

/** 칸 차례는 FRAME_FIELDS(앱 Stats 와 같은 이름). */
export function udpLine(c: Counts): string {
  const loss = c.expected > 0 ? Math.min(100, Math.max(0, (100 * (c.expected - c.shards)) / c.expected)).toFixed(2) : "-";
  return `udp_loss_pct=${loss} fec_recovered_n=${c.fec} nack_n=${c.nackSent} nack_recovered_n=${c.nackRecovered} ` +
    `frame_drop_incomplete_n=${c.dropIncomplete} frozen_loss_ms=${Math.round(c.frozenMs)} reorder_n=${c.reorder} late_shard_n=${c.late} ` +
    `shard_gap_max_ms=${Math.round(c.gapMaxMs)}`;
}

