// 미디어 워커: /ws/media 받기 → VideoDecoder(Annex B, description 없이) → OffscreenCanvas.
// 그리기는 기본으로 디코더가 내자마자(밀려 있으면 가장 최근 하나만, 앞 것은 close — 앱의 render=latest). ?draw=raf 면 rAF 마다. 멈춤 판정도 여기서 하고 바뀔 때만 메인에 알린다.
// 미디어 길이 끊기면 10초 안에서 다시 ATTACH 한다(중계기가 기다린다). 그래도 안 되면 media_failed → 메인이 세션을 새로 연다.

import { attachFrame, parseMedia, errReason, T, RESYNC } from "./proto";
import { ResyncGate, resyncTarget } from "./resync";
import { codecString, hasType, NAL_IDR } from "./avc";
import { hevcCodecString, hevcIsKey } from "./hevc";
import { GopCatchup, HeldOutput } from "./catchup";
import type { FromWorker, ToWorker, WtStatsSnap } from "./msgs";
import { AudioChunk, AudioGate } from "./audio/gate";
import { HqView } from "./hq";
import type { WtInfo } from "./proto";
import { FrameAssembler, AudioAssembler, Counts, dgram, nackDgram, U } from "./wt/assembler";

declare const self: DedicatedWorkerGlobalScope;

const STALL_MS = 700;
const STALL_LONG_MS = 2500; // 키프레임 간격
const REATTACH_WINDOW_MS = 9000; // 중계기는 10초 기다린다
const SRC_GAP_MS = 100;
const GAP_MS = 200; // 끊김으로 셀 도착·그리기 틈

const post = (m: FromWorker, transfer: Transferable[] = []) => self.postMessage(m, transfer);
const log = (tag: string, msg: string) => post({ t: "log", tag, msg });
// 잡히지 않은 오류: 메인 로그로(막지 않는다), 같은 글 1분 3번까지
const errSeen = new Map<string, { n: number; at: number }>();
function jsError(kind: string, msg: string, src: string): void {
  const now = performance.now(), e = errSeen.get(msg);
  if (e && now - e.at < 60_000) { if (++e.n > 3) return; } else errSeen.set(msg, { n: 1, at: now });
  log("Worker", `${kind} msg="${msg.replace(/"/g, "'").slice(0, 120)}" src=${src}`);
}
self.addEventListener("error", (e) => jsError("js_error", String((e as ErrorEvent).message), `${String((e as ErrorEvent).filename).split("/").pop()}:${(e as ErrorEvent).lineno}:${(e as ErrorEvent).colno}`));
self.addEventListener("unhandledrejection", (e) => {
  const r = (e as PromiseRejectionEvent).reason as { name?: string; message?: string; stack?: string } | undefined;
  const at = /(\w+-[\w-]+\.js):(\d+):(\d+)/.exec(r?.stack ?? "");
  jsError("unhandled_rejection", `${r?.name ?? ""} ${r?.message ?? String(r)}`.trim(), at ? `${at[1]}:${at[2]}:${at[3]}` : "-");
});

let canvas: OffscreenCanvas | null = null;
let ctx: OffscreenCanvasRenderingContext2D | null = null;
let url = "";
let session = 0, token = 0;
let ws: WebSocket | null = null;
let attached = false; // 메인이 붙으라고 했다(detach 전까지)
let attachAt = 0;
let lostAt = 0; // 미디어 길이 끊긴 때(0 이면 살아 있음)
let retry: ReturnType<typeof setTimeout> | undefined;
let audio: AudioGate | null = null; // 세션마다(소리를 켰을 때만)
declare const AUDIO_RECEIVER_URL: string; // build.mjs 가 넣는다
// 나중 조각(audio/receiver.ts). 받는 동안 온 소리는 AudioGate 의 줄에. 실패 뒤에는 주소를 바꿔 다시 받는다(gate.ts AudioChunk)
const audioChunk = new AudioChunk((failN) => import(failN ? `${AUDIO_RECEIVER_URL}?retry=${failN}` : AUDIO_RECEIVER_URL));

declare const UPSCALE_URL: string; // build.mjs 가 넣는다
let hq: HqView | null = null; // 선명하게 키우기(PC). 그리는 조각(upscale.ts)은 처음 켤 때만 받는다

// ── WebTransport 미디어 길(PROTOCOL.md "WebTransport media path") ──
// 데이터그램을 앱 UDP 받기 규칙으로 모아 `/ws/media` 와 같은 메시지로 바꿔 onMessage 에 넣는다(디코드·소리는 그대로).
// 내려가기(→ /ws/media): 3초 안에 ready 가 안 되거나, ready 뒤 3초 안에 데이터그램이 없거나, 보던 중 닫히면.
// 보던 중: 1초마다 U_PING(앱과 같다), 3초 동안 아무 데이터그램도 없으면(UDP 길이 죽음) 내려간다. QUIC 쉼 15초를 기다리지 않는다.
const WT_READY_MS = 3000, WT_DATA_MS = 3000, WT_SILENT_MS = 3000;
// 보던 중 WT 가 WS 보다 크게 나쁘면(최근 5초 가운데 3초 넘게 영상이 멈춤: 버린 프레임 뒤 키프레임 기다림) 내려간다.
// netem 에서 패킷 순서가 크게 바뀌면(지연 40±20ms 정규분포) quic-go 혼잡 제어가 손실로 보고 보내기를 줄여 0.8fps 가 됐다(WS 는 59fps).
const WT_POOR_FROZEN_MS = 3000, WT_POOR_WINDOW = 5;
let tr: "ws" | "wt" = "ws";
let wt: WebTransport | null = null;
let wtWriter: WritableStreamDefaultWriter<Uint8Array> | null = null;
let wtTimer: ReturnType<typeof setTimeout> | undefined;
let wtGot = false;
let wtLastRx = 0;
let frames: FrameAssembler | null = null;
let sound: AudioAssembler | null = null;
let audSeen = { lost: 0, rec: 0, whole: 0, part: 0 };
let frozenHist: number[] = []; // 1초 창마다 frozen_loss_ms

let decoder: VideoDecoder | null = null;
let curCodec = "";
let h265 = false;
let hwPref: HardwareAcceleration = "prefer-hardware";
// ?lat=off: optimizeForLatency 끔(디코드 지연 A/B). Chrome 안드로이드는 이 값을 MediaCodec 에 넘기지 않는다(소스 확인).
let lowLatency = true;
// 그리기: 기본은 디코더가 밀린 것이 없을 때(decodeQueueSize 0) 나오자마자 그린다. 합성기가 vsync 마다 최신을 가져가니 rAF 를 기다릴
// 까닭이 없고, rAF 를 기다리면 프레임이 rAF 틈에 둘씩 몰려 일부를 버리게 된다.
// 밀린 것이 있으면(붙을 때 GOP 따라잡기) 최신 하나만 들고 있다가 다음 출력·rAF 에 그린다. ?draw=raf 면 rAF 마다.
let drawNow = true;
let needKey = true;
// 키프레임 기다림 재기(다시 맞추기 전후 견주기): needKey 를 세운 까닭·때, 키가 온 때, 그동안 버린 프레임. 첫 그림에서 한 줄
// `Video key_wait why= ms=(세운 때→그림) key_ms=(세운 때→키) dropped=`. 이미 기다리는 중이면 처음 까닭을 둔다.
let keyWait: { why: string; at: number; keyAt: number; dropped: number } | null = null;
// 다시 맞추기(PROTOCOL.md "다시 맞추기"): 중계기가 RESYNC 를 받으면(W_OK features bit0) 미디어 길을 다시 붙였을 때·디코더를 새로 만들었을 때
// GOP 를 다시 보내 달라고 하고, 그 GOP 를 따라잡는 동안은 디코드만 하고 그리지 않는다(마지막 화면 유지). 그리기 규칙은 옛 중계기에도 그대로 건다.
let resyncOK = false;
const gate = new ResyncGate(RESYNC.CATCHUP_TIMEOUT_MS);
let maxRecvPts = -1; // 받은 가장 늦은 영상 pts(디코드 못 한 것 포함) — RESYNC 목표
let resync: { why: string; at: number } | null = null;
let resyncPending: string | null = null; // 다시 붙은 미디어 길이 첫 세션 머리를 줄 때 보낸다(중계기가 새 길에 붙인 뒤)
let mediaRepeat = false; // 다시 붙은 길의 세션 머리는 같은 영상의 되풀이(새 영상 아님)
let resyncN = 0;
let resyncAt = -Infinity; // 마지막으로 청한(또는 목표를 세운) 때
let oldRun = 0;
/** 따라잡기 목표를 세우고(그리지 않기 시작), send 면 중계기에 RESYNC 를 보낸다. 미디어 길 다시 붙기는 중계기가 스스로 다시 맞추므로
 *  (media_ws.use → Hub.Resync "request:reattach") 목표만 세운다 — 두 번 보내면 중계기가 busy 로 한 번 더 판단할 뿐이다. */
function requestResync(whyCode: number, why: string, send = true, latestPts = -1): void {
  const now = performance.now();
  const target = resyncTarget(resyncOK && attached, maxRecvPts, latestPts, whyCode === RESYNC.WHY_UDP_LOSS, now - resyncAt);
  if (target < 0) return;
  gate.catchup(target, now);
  resync = { why, at: now };
  resyncAt = now;
  if (!send) return;
  resyncN++;
  post({ t: "resync", why: whyCode });
}
function resyncEnd(result: string, now: number): void {
  if (!resync) return;
  log("Video", `resync why=${resync.why} ms=${Math.round(now - resync.at)} catchup_n=${gate.catchupN} old_n=${gate.oldN} result=${result}`);
  resync = null;
}
function wantKey(why: string): void {
  needKey = true;
  if (!keyWait) keyWait = { why, at: performance.now(), keyAt: 0, dropped: 0 };
}
let pendingConfig: Uint8Array | null = null;
let vw = 0, vh = 0;
let gotFirst = false;
const catchup = new GopCatchup();
// 따라잡는 동안 그리지 않은 마지막 프레임. 화면이 멈춰 더 올 것이 없으면 이것을 그린다(catchup.ts 규칙 4)
const HOLD_CHECK_MS = 20; // 쉼을 보는 간격(IDLE_MS 80 을 조금 넘겨 알아챈다)
const held = new HeldOutput<VideoFrame>((f) => f.close());
let holdTimer: ReturnType<typeof setTimeout> | undefined;
function checkHeld(): void {
  holdTimer = undefined;
  if (held.empty) return;
  const now = performance.now();
  if (catchup.idle(now)) present(held.take()!, now);
  else holdTimer = setTimeout(checkHeld, HOLD_CHECK_MS);
}
/** 새 영상: 따라잡기를 처음부터. 붙든 것은 앞 영상의 것이라 그리지 않고 놓는다. */
function restartCatchup(): void { catchup.reset(); held.drop(); }
// pts → [decode() 부른 시각, 그때 decodeQueueSize]. 큐가 비어 있던 프레임만 따로 센다(dec_q0): 몰려 와 큐에서 기다린 시간을 뺀 디코더 지연.
const decStart = new Map<number, [number, number]>();

let latest: VideoFrame | null = null;
let drawScheduled = false;
let lastRenderAt = 0;
let stallLevel: 0 | 1 | 2 = 0;
let recvSinceRender = 0; // 마지막 그림 뒤 받은 영상 패킷

// 1초 셈
let recvN = 0, renderN = 0, bytesN = 0, dropN = 0, canvasDropN = 0, decQueueMax = 0, srcGapN = 0, srcMaxMs = 0, netMaxMs = 0;
let lastPts = -1, lastArrive = 0;
let netGapN = 0, stallN = 0, stallMs = 0, renderMaxMs = 0;
let decMs: number[] = [];
let decQ0Ms: number[] = [];

const raf: (cb: () => void) => void = typeof self.requestAnimationFrame === "function"
  ? (cb) => self.requestAnimationFrame(cb)
  : (cb) => setTimeout(cb, 4);

self.onmessage = (e: MessageEvent<ToWorker>) => {
  const m = e.data;
  switch (m.t) {
    case "init":
      canvas = m.canvas; url = m.url; drawNow = m.drawNow; hwPref = m.hw; lowLatency = m.lowLatency;
      ctx = canvas.getContext("2d", { alpha: false, desynchronized: true }) as OffscreenCanvasRenderingContext2D | null;
      if (m.hq && ctx) hq = new HqView(m.hq, canvas, ctx, () => import(UPSCALE_URL), (s) => post({ t: "hq", ...s }), (s) => log("Video", s));
      if (self.crossOriginIsolated) audioChunk.load().catch(() => {}); // 붙는 동안 미리. 실패는 소리를 시작할 때 다시 받고 남긴다
      if (m.testDecResetS && m.testDecResetS > 0) {
        // 시험 길: decode 예외와 같은 회복 길(디코더 버림 → 키 기다림, 다시 맞추기 why=decoder)
        setInterval(() => {
          if (!attached || !decoder) return;
          log("Decoder", "test_reset");
          resetDecoder("decode_throw");
          requestResync(RESYNC.WHY_DECODER, "decoder");
        }, m.testDecResetS * 1000);
      }
      break;
    case "attach":
      session = m.session; token = m.token; h265 = m.h265 === true; attached = true; attachAt = performance.now(); gotFirst = false; lostAt = 0;
      keyWait = null; wantKey("attach"); restartCatchup();
      resyncOK = m.resync === true; gate.session(); maxRecvPts = -1; resync = null; resyncPending = null; mediaRepeat = false;
      if (m.wt && typeof WebTransport === "function" && "datagrams" in WebTransport.prototype) openWT(m.wt);
      else open();
      break;
    case "audio":
      audio?.close();
      audio = new AudioGate(audioChunk, m.shared, log, m.netType);
      break;
    case "hq":
      hq?.set(m.want, m.why, m.w, m.h);
      break;
    case "audio_device":
      audio?.onDeviceChange(performance.now(), m.why);
      break;
    case "hw":
      if (m.hw !== hwPref) { hwPref = m.hw; log("Decoder", `pref=${m.hw} (다음 configure 부터)`); }
      break;
    case "audio_flush":
      if (audio) { audio.flush(); log("Audio", "flush why=context_resumed"); }
      break;
    case "detach":
      attached = false;
      if (audio) { log("Audio", `summary ${audio.summary()}`); audio.close(); audio = null; }
      clearTimeout(retry);
      closeWS();
      closeWT("detach");
      resetDecoder(null);
      keyWait = null;
      break;
    case "snapshot":
      void snapshot();
      break;
  }
};

function closeWS(): void {
  if (!ws) return;
  ws.onclose = ws.onmessage = ws.onerror = null;
  ws.close();
  ws = null;
}

function open(): void {
  closeWS();
  clearTimeout(retry);
  const s = new WebSocket(url);
  s.binaryType = "arraybuffer";
  ws = s;
  let openAt = 0;
  s.onopen = () => {
    openAt = performance.now();
    s.send(attachFrame(session, token));
    if (lostAt) log("Media", `reattach gap_ms=${Math.round(performance.now() - lostAt)}`);
    lostAt = 0;
    // 이미 그린 적이 있으면 다시 붙은 것(끊김 뒤·WT→WS): 세션 머리는 같은 영상의 되풀이이고, 그것이 오면 RESYNC
    if (gotFirst) { mediaRepeat = true; resyncPending = "reattach"; }
    post({ t: "media", up: true });
  };
  s.onmessage = (ev) => onMessage(new Uint8Array(ev.data as ArrayBuffer));
  s.onclose = (ev) => {
    if (ws !== s) return;
    ws = null;
    if (!attached) return;
    const now = performance.now();
    if (!lostAt) {
      lostAt = now;
      log("Media", `lost code=${ev.code} reason="${ev.reason.slice(0, 60)}" clean=${ev.wasClean ? 1 : 0} alive_ms=${openAt ? Math.round(now - openAt) : -1}`);
      post({ t: "media", up: false });
    }
    wantKey("media_lost");
    if (now - lostAt > REATTACH_WINDOW_MS) {
      post({ t: "media_failed" });
      return;
    }
    retry = setTimeout(open, Math.min(2000, 250 + (now - lostAt) / 2));
  };
}

function openWT(info: WtInfo): void {
  closeWS();
  const t0 = performance.now();
  let t: WebTransport;
  try {
    const hash = Uint8Array.from(atob(info.hash), (c) => c.charCodeAt(0));
    t = new WebTransport(`${info.url}?s=${session}&t=${info.token}`, { serverCertificateHashes: [{ algorithm: "sha-256", value: hash }] });
  } catch (err) {
    fallbackWS(`wt_error name=${(err as Error).name}`); // 글에 URL(token)이 들어갈 수 있어 이름만
    return;
  }
  wt = t; tr = "wt"; wtGot = false; frozenHist = [];
  audSeen = { lost: 0, rec: 0, whole: 0, part: 0 };
  frames = new FrameAssembler((f, b, s) => wtSend(nackDgram(session, f, b, s)), onMessage);
  frames.onLoss = (pts) => requestResync(RESYNC.WHY_UDP_LOSS, "udp_loss", true, pts);
  sound = new AudioAssembler(onMessage);
  clearTimeout(wtTimer);
  wtTimer = setTimeout(() => { if (wt === t) fallbackWS("wt_timeout"); }, WT_READY_MS);
  t.ready.then(() => {
    if (wt !== t) return;
    if (!t.datagrams || !t.datagrams.readable) { fallbackWS("wt_no_datagrams"); return; }
    const ms = Math.round(performance.now() - t0);
    // 받는 데이터그램 줄: 기본값이 작으면 워커가 잠깐 바쁠 때(키프레임 RS 되살리기 등) 브라우저가 데이터그램을 버린다.
    const d = t.datagrams as WebTransportDatagramDuplexStream & { incomingHighWaterMark?: number };
    const hwm0 = d.incomingHighWaterMark;
    try { d.incomingHighWaterMark = 4096; } catch { /* 없는 브라우저 */ }
    log("Media", `wt_ready ms=${ms} max_datagram=${t.datagrams.maxDatagramSize ?? "-"} in_hwm=${hwm0 ?? "-"}→${d.incomingHighWaterMark ?? "-"}`);
    // 맥 Safari 27.2 는 datagrams.writable 이 없고 createWritable() 만 있다.
    const dd = t.datagrams as WebTransportDatagramDuplexStream & { createWritable?: () => WritableStream<Uint8Array> };
    wtWriter = (dd.createWritable ? dd.createWritable() : dd.writable).getWriter();
    const tok = new Uint8Array(4);
    new DataView(tok.buffer).setUint32(0, token);
    wtSend(dgram(U.HELLO, session, tok));
    clearTimeout(wtTimer);
    wtTimer = setTimeout(() => { if (wt === t && !wtGot) fallbackWS("wt_no_data"); }, WT_DATA_MS);
    void readWT(t);
  }, (err) => { if (wt === t) fallbackWS(`wt_failed name=${(err as Error).name} source=${(err as { source?: string }).source ?? "-"}`); });
  // 닫힌 까닭: 정상 닫힘이면 closeCode·reason, 오류면 이름·source·streamErrorCode
  t.closed.then((info) => { if (wt === t) fallbackWS(`wt_closed close_code=${info?.closeCode ?? "-"} reason="${(info?.reason ?? "").slice(0, 40)}"`); },
    (err) => { const e = err as Error & { source?: string; streamErrorCode?: number | null }; if (wt === t) fallbackWS(`wt_closed err=${e.name} source=${e.source ?? "-"} stream_code=${e.streamErrorCode ?? "-"}`); });
}

async function readWT(t: WebTransport): Promise<void> {
  const r = t.datagrams.readable.getReader();
  try {
    for (;;) {
      const { value, done } = await r.read();
      if (done || wt !== t) return;
      onDatagram(value as Uint8Array);
    }
  } catch {
    // 닫힘은 t.closed 가 처리한다
  }
}

function onDatagram(b: Uint8Array): void {
  if (b.length < 8 || b[0] !== 1) return;
  wtLastRx = performance.now();
  if (!wtGot) {
    wtGot = true;
    clearTimeout(wtTimer);
    log("Media", `wt_up ms=${Math.round(performance.now() - attachAt)}`);
    post({ t: "media", up: true });
  }
  const now = performance.now();
  switch (b[1]) {
    case U.VIDEO: frames?.onPacket(b, now); break;
    case U.AUDIO: sound?.onAudio(b); break;
    case U.PIECE: sound?.onPiece(b); break;
  }
}

function wtSend(b: Uint8Array): void {
  wtWriter?.write(b).catch(() => {});
}

function closeWT(why: string): void {
  clearTimeout(wtTimer);
  const t = wt;
  if (!t) return;
  if (frames) {
    const c = frames.totals();
    log("Media", `wt_summary why=${why} fec_recovered_n=${c.fec} nack_n=${c.nackSent} nack_recovered_n=${c.nackRecovered} frame_drop_incomplete_n=${c.dropIncomplete}` +
      ` frozen_loss_ms=${Math.round(c.frozenMs)} aud_udp_lost_n=${sound?.lost ?? 0} aud_udp_recovered_n=${sound?.recovered ?? 0}` +
      ` aud_lost_runs=${sound?.lostRuns ?? 0} aud_lost_run_max=${sound?.lostRunMax ?? 0}`);
  }
  wt = null; wtWriter = null; frames = null; sound = null;
  // 까닭을 실어 닫는다: 중계기 wt end why=client_close(코드 0) — 없으면 브라우저에 따라 why=err 로 남는다
  try { t.close({ closeCode: 0, reason: why.slice(0, 40) }); } catch { /* 이미 닫힘 */ }
}

/** WT 를 버리고 /ws/media 로(같은 세션). 중계기는 WS 가 붙으면 메타·설정부터, 영상은 다음 키프레임부터 보낸다. */
function fallbackWS(why: string): void {
  log("Media", `wt_fallback why=${why}`);
  post({ t: "transport", tr: "ws", why: why.split(" ")[0]! });
  closeWT(why);
  tr = "ws";
  if (!attached) return;
  wantKey("fallback");
  open();
}

function onMessage(m: Uint8Array): void {
  if (m[0] === T.ERR) {
    // ERR 틀(no such session): 이 세션으로는 다시 붙을 수 없다
    log("Media", `err ${errReason(m.subarray(5))}`);
    attached = false;
    closeWS();
    post({ t: "media_failed" });
    return;
  }
  let msg;
  try { msg = parseMedia(m); } catch (err) { log("Media", `bad message ${String(err)}`); return; }
  bytesN += m.length;
  if (msg.channel === 2) { audio?.onCodec(msg.codec); return; }
  const p = msg.packet;
  if (msg.channel === 1) {
    // WT 조립기가 이 패킷 바로 앞을 잃었다고 했으면 조절기가 그 자리를 채운다(WS 는 잃음이 없어 늘 false)
    if (audio && p.kind === "frame") audio.onPacket(p.config, Number(p.ptsUs), msg.data, performance.now(), sound?.takeLoss() ?? false);
    return;
  }
  recvSinceRender++;
  if (p.kind === "session") {
    const resized = p.width !== vw || p.height !== vh;
    if (resized) {
      vw = p.width; vh = p.height;
      post({ t: "size", w: vw, h: vh });
    }
    restartCatchup();
    wantKey(resized ? "size" : "session_header");
    if (mediaRepeat && !resized) {
      // 같은 영상: 그린 화면·목표를 두고, 새 길에 붙었으니 GOP 를 다시 달라고 한다
      mediaRepeat = false;
      if (resyncPending) { requestResync(RESYNC.WHY_REATTACH, resyncPending, false); resyncPending = null; }
    } else {
      mediaRepeat = false; resyncPending = null;
      if (resync) resyncEnd("new_video", performance.now());
      gate.session(); maxRecvPts = -1;
    }
    lastPts = -1;
    return;
  }
  if (p.config) { pendingConfig = msg.data.slice(); return; }
  let d = msg.data;
  if (pendingConfig) {
    const j = new Uint8Array(pendingConfig.length + d.length);
    j.set(pendingConfig); j.set(d, pendingConfig.length);
    d = j; pendingConfig = null;
  }
  const now = performance.now();
  recvN++;
  const pts = Number(p.ptsUs);
  audio?.r?.av.onVideoPacket(pts, Math.trunc(now * 1000));
  if (lastPts >= 0) {
    const g = (pts - lastPts) / 1000;
    if (g > SRC_GAP_MS) srcGapN++;
    if (g > srcMaxMs) srcMaxMs = g;
    const a = now - lastArrive;
    if (a > netMaxMs) netMaxMs = a;
    if (a > GAP_MS) netGapN++;
  }
  lastPts = pts; lastArrive = now;
  if (pts > maxRecvPts) maxRecvPts = pts;
  const key = p.keyFrame || (h265 ? hevcIsKey(d) : hasType(d, NAL_IDR));
  if (needKey && !key) { dropN++; if (keyWait) keyWait.dropped++; return; }
  if (key) {
    const c = h265 ? hevcCodecString(d) : codecString(d);
    if (!decoder || decoder.state === "closed" || (c && c !== curCodec)) {
      if (!c) { dropN++; return; } // SPS 없는 키프레임으로는 시작할 수 없다
      configure(c);
    }
    needKey = false;
    if (keyWait && !keyWait.keyAt) keyWait.keyAt = now;
  }
  if (!decoder || decoder.state !== "configured") return;
  decStart.set(pts, [now, decoder.decodeQueueSize]);
  if (decStart.size > 240) decStart.delete(decStart.keys().next().value!);
  catchup.onInput(pts, now);
  try {
    decoder.decode(new EncodedVideoChunk({ type: key ? "key" : "delta", timestamp: pts, data: d }));
  } catch (err) {
    log("Decoder", `decode throw ${String(err)}`);
    resetDecoder("decode_throw");
    requestResync(RESYNC.WHY_DECODER, "decoder");
    return;
  }
  if (decoder.decodeQueueSize > decQueueMax) decQueueMax = decoder.decodeQueueSize;
}

function configure(codec: string): void {
  resetDecoder(null); // 키프레임을 받아 새로 여는 것: 기다림이 아니다
  curCodec = codec;
  const pref = h265 ? "prefer-hardware" : hwPref; // H.265 는 하드웨어로 될 때만 받겠다고 했다
  const dec = new VideoDecoder({
    output: onFrame,
    error: (e) => {
      log("Decoder", `error ${e.name} ${e.message} hw=${pref}`);
      if (decoder === dec) { decoder = null; held.drop(); }
      if (codec.startsWith("hev1")) { post({ t: "h265_fail", why: e.name }); return; }
      wantKey("decoder_error");
      requestResync(RESYNC.WHY_DECODER, "decoder");
      if (pref !== "no-preference") {
        hwPref = "no-preference"; // 고른 쪽(하드웨어·소프트웨어)이 거절하면 한 번만 아무거나로 내려간다
        post({ t: "dec_hw", hw: false });
      } else {
        post({ t: "fatal", why: "decoder" });
      }
    },
  });
  try {
    dec.configure({ codec, hardwareAcceleration: pref, optimizeForLatency: lowLatency });
  } catch (err) {
    log("Decoder", `configure throw ${String(err)}`);
    post(h265 ? { t: "h265_fail", why: "configure" } : { t: "fatal", why: "decoder" });
    return;
  }
  decoder = dec;
  log("Decoder", `configure codec=${codec} hw=${pref} low_latency=${lowLatency} size=${vw}x${vh}`);
  if (pref === "prefer-hardware") {
    void VideoDecoder.isConfigSupported({ codec, hardwareAcceleration: "prefer-hardware", optimizeForLatency: true })
      .then((r) => post({ t: "dec_hw", hw: !!r.supported }), () => {});
  }
}

/** why 가 있으면 키프레임 기다림으로 센다(null 이면 세지 않는다: 끊기·키를 받아 새로 열기). */
function resetDecoder(why: string | null): void {
  if (decoder && decoder.state !== "closed") decoder.close();
  decoder = null;
  if (why) wantKey(why); else needKey = true;
  decStart.clear();
  if (latest) { latest.close(); latest = null; }
  held.drop();
}

function onFrame(f: VideoFrame): void {
  if (!attached) { f.close(); return; }
  const now = performance.now();
  const ts = f.timestamp;
  const t0 = decStart.get(ts);
  if (t0 !== undefined) {
    const ms = now - t0[0];
    decMs.push(ms);
    if (t0[1] === 0) decQ0Ms.push(ms);
    decStart.delete(ts);
  }
  // 처음 붙을 때: 첫 키는 그리고, 따라잡기 전 GOP 출력은 디코드만(빨리감기처럼 보이지 않게), 따라잡은 출력부터 그린다(catchup.ts)
  const was = catchup.result;
  const show = catchup.draw(ts, now);
  const r = was ? null : catchup.result;
  if (r) log("Decoder", `catchup ms=${r.ms} frames=${r.frames} span_ms=${r.spanMs} backlog_max_ms=${r.backlogMaxMs} skip_n=${catchup.skipN} why=${catchup.why}`);
  if (!show) {
    lastRenderAt = now; recvSinceRender = 0; // 일부러 첫 키 화면을 두는 동안은 멈춤으로 세지 않는다
    held.hold(f);
    holdTimer ??= setTimeout(checkHeld, HOLD_CHECK_MS);
    return;
  }
  held.drop();
  present(f, now);
}

/** 그리기로 한 프레임: 다시 맞추기 규칙을 거쳐 그린다. f 는 여기서(또는 그린 뒤) 놓는다. */
function present(f: VideoFrame, now: number): void {
  const ts = f.timestamp;
  // 그리기 규칙: 따라잡는 중(목표 전)·이미 그린 것보다 이른 프레임은 그리지 않는다 — 마지막 화면을 둔다
  if (gate.expired(now)) resyncEnd("timeout", now);
  let verdict = gate.out(ts);
  // 받침: 'old' 가 1.5초(90 프레임) 넘게 이어지면 pts 가 처음부터 다시 센 새 영상이다(되풀이로 잘못 본 세션 머리) — 규칙을 비우고 다시 판단
  oldRun = verdict === "old" ? oldRun + 1 : 0;
  if (oldRun > 90) { log("Video", `resync_old_reset n=${oldRun}`); oldRun = 0; gate.session(); verdict = gate.out(ts); }
  if (verdict === "catchup" || verdict === "old") { f.close(); return; }
  if (verdict === "render_done") resyncEnd("done", now);
  if (latest) { latest.close(); canvasDropN++; }
  latest = f;
  if (drawNow && (!decoder || decoder.decodeQueueSize === 0)) { draw(); return; }
  if (!drawScheduled) { drawScheduled = true; raf(onRaf); }
}

function onRaf(): void {
  drawScheduled = false;
  draw();
}

function draw(): void {
  const f = latest;
  if (!f || !canvas || !ctx) return;
  latest = null;
  const w = f.displayWidth, h = f.displayHeight;
  if (canvas.width !== w || canvas.height !== h) {
    canvas.width = w; canvas.height = h;
    if (!vw) { vw = w; vh = h; post({ t: "size", w, h }); }
  }
  if (!hq?.draw(f, w, h)) ctx.drawImage(f, 0, 0, w, h);
  const ts = f.timestamp;
  f.close();
  const now = performance.now();
  audio?.r?.av.onVideoDrawn(ts, Math.trunc(now * 1000));
  renderN++;
  if (gotFirst) {
    const g = now - lastRenderAt;
    if (g > renderMaxMs) renderMaxMs = g;
    if (g > GAP_MS) { stallN++; stallMs += g; }
  }
  lastRenderAt = now;
  recvSinceRender = 0;
  if (keyWait && keyWait.keyAt) {
    log("Video", `key_wait why=${keyWait.why} ms=${Math.round(now - keyWait.at)} key_ms=${Math.round(keyWait.keyAt - keyWait.at)} dropped=${keyWait.dropped}`);
    keyWait = null;
  }
  if (!gotFirst) {
    gotFirst = true;
    post({ t: "first_frame", ms: Math.round(now - attachAt) });
  }
  if (stallLevel) { stallLevel = 0; post({ t: "stall", level: 0, recv: true }); }
}

setInterval(() => {
  if (!attached || !gotFirst) return;
  const gap = performance.now() - lastRenderAt;
  const level = gap > STALL_LONG_MS ? 2 : gap > STALL_MS ? 1 : 0;
  if (level > stallLevel) { stallLevel = level; post({ t: "stall", level, recv: recvSinceRender > 0 }); }
}, 100);

// 워커 늦음: 1초 타이머가 얼마나 늦었나 — 워커가 막히면 디코드·WT·소리가 다 멈춘다
let tickDue = performance.now() + 1000;
// WT getStats: 1초마다 물어 마지막 값을 tick 에 싣는다(누계는 메인이 5초 차로)
let wtStats: WtStatsSnap | null = null;
function pollWtStats(): void {
  const t = wt as (WebTransport & { getStats?: () => Promise<Record<string, unknown>> }) | null;
  if (!t || tr !== "wt" || typeof t.getStats !== "function") { wtStats = null; return; }
  t.getStats().then((s) => {
    const n = (v: unknown) => (typeof v === "number" && isFinite(v) ? v : -1); // rtt 는 DOMHighResTimeStamp(ms)
    const dg = (s.datagrams ?? {}) as Record<string, unknown>;
    wtStats = { rttMs: n(s.smoothedRtt), rttVarMs: n(s.rttVariation), minRttMs: n(s.minRtt), pktLost: n(s.packetsLost), dgInDrop: n(dg.droppedIncoming),
      dgOutLost: n(dg.lostOutgoing), dgOutExpired: n(dg.expiredOutgoing), bytesIn: n(s.bytesReceived) };
  }, () => { wtStats = null; });
}

setInterval(() => {
  const now0 = performance.now();
  const workerLagMs = Math.max(0, Math.round(now0 - tickDue));
  tickDue = now0 + 1000;
  pollWtStats();
  if (!attached) { decMs = []; decQ0Ms = []; return; }
  const [avg, p95] = avgP95(decMs);
  const [q0Avg, q0P95] = avgP95(decQ0Ms);
  post({ t: "tick", s: { recvFps: recvN, renderFps: renderN, mbps: (bytesN * 8) / 1e6, decAvgMs: avg, decP95Ms: p95,
    decN: decMs.length, decQ0N: decQ0Ms.length, decQ0AvgMs: q0Avg, decQ0P95Ms: q0P95,
    srcGapN, srcMaxMs: Math.round(srcMaxMs), netMaxMs: Math.round(netMaxMs), drops: dropN, canvasDropN, decQueueMax, bytes: bytesN,
    netGapN, stallN, stallMs: Math.round(stallMs), renderMaxMs: Math.round(renderMaxMs), aud: audio?.r?.second() ?? null, tr, udp: udpTick(),
    workerLagMs, wt: tr === "wt" ? wtStats : null, resyncN, hq: hq?.tick() ?? null } });
  resyncN = 0;
  netGapN = stallN = stallMs = renderMaxMs = 0;
  recvN = renderN = bytesN = dropN = canvasDropN = decQueueMax = srcGapN = 0;
  srcMaxMs = netMaxMs = 0;
  decMs = [];
  decQ0Ms = [];
}, 1000);

function udpTick() {
  if (tr !== "wt" || !frames || !sound) return null;
  const s = sound;
  const t = { v: { ...frames.window(performance.now()) } as Counts, audLost: s.lost - audSeen.lost, audRec: s.recovered - audSeen.rec,
    audLostWhole: s.lostWhole - audSeen.whole, audLostPartial: s.lostPartial - audSeen.part };
  audSeen = { lost: s.lost, rec: s.recovered, whole: s.lostWhole, part: s.lostPartial };
  frozenHist.push(t.v.frozenMs);
  if (frozenHist.length > WT_POOR_WINDOW) frozenHist.shift();
  const frozen = frozenHist.reduce((a, b) => a + b, 0);
  if (frozen >= WT_POOR_FROZEN_MS) queueMicrotask(() => { if (tr === "wt") fallbackWS(`wt_poor frozen_ms=${Math.round(frozen)}`); });
  return t;
}

// WT 조립기 시계: NACK·버릴 때(앱 10ms).
setInterval(() => { if (tr === "wt") frames?.tick(performance.now()); }, 10);

// WT 살아 있음: 1초마다 U_PING, 3초 조용하면 내려간다.
setInterval(() => {
  if (tr !== "wt" || !wt || !wtGot) return;
  const now = performance.now();
  if (now - wtLastRx > WT_SILENT_MS) { fallbackWS("wt_silent"); return; }
  const t = new Uint8Array(8);
  new DataView(t.buffer).setBigUint64(0, BigInt(Math.trunc(Date.now())));
  wtSend(dgram(U.PING, session, t));
}, 1000);

// 소리: 워클릿 셈 읽기·목표 맞추기·소리 영상 맞추기(앱 재생 스레드의 250ms·100ms 점검). 50ms 마다.
setInterval(() => { if (attached) audio?.r?.poll(performance.now()); }, 50);

function avgP95(v: number[]): [number, number] {
  if (!v.length) return [0, 0];
  v.sort((a, b) => a - b);
  return [v.reduce((a, b) => a + b, 0) / v.length, v[Math.min(v.length - 1, Math.floor(v.length * 0.95))]!];
}

/** 마지막 화면을 320px 폭 JPEG 로(시작 화면 바탕). */
async function snapshot(): Promise<void> {
  if (!canvas || !canvas.width) { post({ t: "snapshot", blob: null }); return; }
  const w = 320, h = Math.round((320 * canvas.height) / canvas.width);
  const small = new OffscreenCanvas(w, h);
  small.getContext("2d")!.drawImage(hq?.shown() ?? canvas, 0, 0, w, h);
  try {
    post({ t: "snapshot", blob: await small.convertToBlob({ type: "image/jpeg", quality: 0.7 }) });
  } catch {
    post({ t: "snapshot", blob: null });
  }
}
