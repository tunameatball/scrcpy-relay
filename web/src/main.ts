// 메인 스레드: 화면 상태·조작 길(/ws)·입력만. 영상은 미디어 워커가 받고 그린다.
// 프레임마다 도는 코드는 없다. DOM 은 상태가 바뀔 때와 지표(1초 1번)에만 고친다.

import { TouchHold, type TouchEv } from "./input/touchhold";
import { CODEC, T, RESYNC, SETTINGS, resyncFrame, wHelloFrame, parseWOk, parseEvent, parseImeState, parseImeInfo, errReason, pingFrame, encodeFrame, FrameReader, type ImeInfo, type ImeState, type WOk } from "./proto";
import { Counts, udpLine } from "./wt/counts";
import { touchMessage, keyMessage, backMessage, scrollMessage, mapToVideo, ACTION_DOWN, ACTION_UP, ACTION_MOVE, POINTER_MOUSE, BUTTON_PRIMARY } from "./coords";
import type { FromWorker, ToWorker, WorkerTick, WtStatsSnap } from "./msgs";
import { AudioEngine } from "./audio/engine";
import { clampVolume, volumeDb, volumeGain } from "./audio/volume";
import { AUDIO_STATS_FIELDS } from "./audio/fields";
import type { AudioTick } from "./audio/receiver";
import type { AudioWant } from "./proto";
import { Keyboard } from "./input/keyboard";
import { aboveKeyboard, kbdShape, stripRatio } from "./input/phonekbd";
import { SHORTCUT_LIST, type Shortcut } from "./input/keys";
import { decideMode, readModeInput, watchMode, type Mode, type ModePref } from "./ui/mode";
import { changed, follows, mbps, NONE, onOk, RATES, rateOf, shown, toSend, type Own, type Vals } from "./own";
import { applyStatic, t, tNodes, TABLES, type Key } from "./i18n";

applyStatic(document); // 첫 그림 전에 정적 글을 채운다(html.i18n-wait 이 그때까지 가린다)

declare const WORKER_URL: string; // build.mjs 가 해시 이름으로 넣는다

type Screen = "start" | "connecting" | "view" | "reconnect" | "error";

const $ = <E extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as E;
const body = document.body;
const canvas = $<HTMLCanvasElement>("screen");
const hqCanvas = $<HTMLCanvasElement>("screen-hq");
const bar = $("bar");
const pill = $("pill");
const quit = $<HTMLButtonElement>("quit");
const statsBox = $("stats");

declare const BUILD: string; // build.mjs: <판>+<커밋 7자>.<src 해시 8자>, 판은 저장소 맨 위 VERSION
const BACKOFF_S = [1, 2, 4, 8, 15];
const RECONNECT_GIVE_UP_MS = 30_000;
const HELLO_TIMEOUT_MS = 20_000;

// ── 로그: 줄은 `2026-01-02T15:04:05.000+00:00 <Tag> <msg>`. W_LOG 로 중계기에 보내고 콘솔에도 ──
const logLines: string[] = [];
let unsent: string[] = []; // 아직 W_LOG 로 안 보낸 줄
let logDropN = 0; // 보내기 줄이 넘쳐 버린 가장 오래된 줄 수
const p2 = (n: number) => String(n).padStart(2, "0");
/** 지역 시각 ISO 8601(밀리초·시간대). */
function isoTs(d: Date): string {
  const off = -d.getTimezoneOffset();
  const tz = `${off >= 0 ? "+" : "-"}${p2(Math.trunc(Math.abs(off) / 60))}:${p2(Math.abs(off) % 60)}`;
  return `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())}T${p2(d.getHours())}:${p2(d.getMinutes())}:${p2(d.getSeconds())}.${String(d.getMilliseconds()).padStart(3, "0")}${tz}`;
}
function log(tag: string, msg: string): void {
  const line = `${isoTs(new Date())} ${tag} ${msg}`;
  logLines.push(line);
  unsent.push(line);
  if (unsent.length > 4000) { logDropN += unsent.length - 4000; unsent.splice(0, unsent.length - 4000); } // 넘치면 가장 오래된 것을(마지막 오류를 지키려고)
  if (logLines.length > 2000) logLines.splice(0, 500);
  console.info(line);
}
// 잡히지 않은 오류: 파일·줄과 함께, 같은 글은 1분에 3번까지
const errSeen = new Map<string, { n: number; at: number }>();
function jsError(where: string, kind: string, msg: string, src: string): void {
  const key = `${where}|${msg}`;
  const now = performance.now();
  const e = errSeen.get(key);
  if (e && now - e.at < 60_000) { if (++e.n > 3) return; } else errSeen.set(key, { n: 1, at: now });
  log(where, `${kind} msg="${msg.replace(/"/g, "'").slice(0, 120)}" src=${src}`);
}
addEventListener("error", (e) => jsError("Page", "js_error", String(e.message), `${String(e.filename).split("/").pop()}:${e.lineno}:${e.colno}`));
addEventListener("unhandledrejection", (e) => {
  const r = e.reason as { name?: string; message?: string; stack?: string } | undefined;
  const at = /(\w+-[\w-]+\.js):(\d+):(\d+)/.exec(r?.stack ?? "");
  jsError("Page", "unhandled_rejection", `${r?.name ?? ""} ${r?.message ?? String(e.reason)}`.trim(), at ? `${at[1]}:${at[2]}:${at[3]}` : "-");
});

// ── 저장한 값(창 크기를 키에 넣지 않는다) ──
const store = {
  get: (k: string) => { try { return localStorage.getItem(`rv.${k}`); } catch { return null; } },
  set: (k: string, v: string) => { try { localStorage.setItem(`rv.${k}`, v); } catch { /* 가득 참·막힘 */ } },
};
function prefix(): number {
  const n = Number(store.get("prefix"));
  if (Number.isInteger(n) && n > 0 && n <= 0x7ffe && store.get("prefix") !== null) return n;
  const p = 1 + Math.floor(Math.random() * 0x7ffe);
  store.set("prefix", String(p));
  return p;
}

// ── 화면 모습(폰·PC): 한 엔진, 두 모습 ──
let mode: Mode = "pc";
let modeWhy = "";
let modePending: ReturnType<typeof setTimeout> | undefined;
const modePref = (): ModePref => { const v = store.get("mode"); return v === "phone" || v === "pc" ? v : "auto"; };
// 단축키 표시는 OS 에 맞춘다(맥 ⌃⌥B, 그 밖 Ctrl+Alt+B). userAgentData 가 있으면 먼저, ?os=win|mac 은 캡처·시험용.
const osQuery = new URLSearchParams(location.search).get("os");
const uaPlatform = (navigator as Navigator & { userAgentData?: { platform?: string } }).userAgentData?.platform ?? navigator.platform ?? "";
const isMac = osQuery ? osQuery === "mac" : /mac/i.test(uaPlatform) || /Mac OS X/.test(navigator.userAgent);
const MOD = isMac ? "⌃⌥" : "Ctrl+Alt+";
function applyMode(reason: "start" | "changed" | "setting"): void {
  const d = decideMode(readModeInput(modePref()));
  if (d.mode === mode && body.dataset.mode && reason !== "start") return;
  mode = d.mode; modeWhy = d.why;
  body.dataset.mode = mode;
  log("Ui", `mode=${mode} why=${d.why}${reason === "start" ? "" : `_${reason}`}`);
  phoneKbdMode();
  worker?.postMessage({ t: "hw", hw: decoderPref() } satisfies ToWorker);
  renderModeNote();
  if (!quit.dataset.armed) $("quit-label").textContent = quitLabel();
  layout();
}
/** 입력 장치가 바뀌었다: 보는 중이면 3초 이어질 때만 바꾼다. */
function onModeInputChange(): void {
  clearTimeout(modePending);
  if (screen !== "view") { applyMode("changed"); return; }
  const want = decideMode(readModeInput(modePref())).mode;
  modePending = setTimeout(() => { if (decideMode(readModeInput(modePref())).mode === want) applyMode("changed"); }, 3000);
}
/** 디코더: 폰은 소프트웨어 먼저(폰의 하드웨어 디코더는 여러 프레임을 붙잡고 있다 내보내 더 늦은 일이 많다), PC 는 하드웨어. ?hw=sw|hw 가 이긴다. */
function decoderPref(): HardwareAcceleration {
  const q = new URLSearchParams(location.search).get("hw");
  if (q === "sw") return "prefer-software";
  if (q === "hw") return "prefer-hardware";
  return mode === "phone" ? "prefer-software" : "prefer-hardware";
}

function clientName(): string {
  const ua = navigator.userAgent;
  const b = /Edg\/(\d+)/.exec(ua) ? `Edge/${/Edg\/(\d+)/.exec(ua)![1]}` : /Chrome\/(\d+)/.exec(ua) ? `Chrome/${/Chrome\/(\d+)/.exec(ua)![1]}`
    : /Version\/(\d+).*Safari/.exec(ua) ? `Safari/${/Version\/(\d+)/.exec(ua)![1]}` : "other";
  const os = /Android/.test(ua) ? "Android" : /Mac OS X/.test(ua) ? "Mac" : /Windows/.test(ua) ? "Windows" : /Linux/.test(ua) ? "Linux" : "other";
  return `web/${BUILD} ${b} ${os}`;
}

// ── 상태 ──
let screen: Screen = "start";
let worker: Worker | null = null;
let ctrl: WebSocket | null = null;
let sess: WOk | null = null;
// Redroid 의 화면 키보드: 마지막 IME_STATE, 보낸 IME_SET 의 답을 기다린 때
const IME_WAIT_MS = 25_000; // 중계기 일 하나 10초 상한, 앞의 일을 기다릴 수 있다(규약 권고 25초)
let ime: ImeState | null = null;
let imePendingSince = 0;
let imeTimer = 0;
// 원격 입력기: 중계기가 알린 입력기 길 상태. W_OK 마다 down 에서 다시 시작한다.
let remoteIme = false;
// 포커스 알림: 앱 입력칸이 키보드를 원하면(focus=1 show=1) typing. 하나라도 0 이 되면 IME_TYPING_CLOSE_MS 뒤에 닫는다(앱과 같음).
const IME_TYPING_CLOSE_MS = 300;
const IME_NONE: ImeInfo = { up: false, focus: false, show: false, kind: "none", action: 0, sid: 0, comp: false, imeTop: 0, dispH: 0 };
let imeInfo: ImeInfo = IME_NONE;
let imeTyping = false;
let imeTypingTimer = 0;
let kbH = 0; // 폰 화면 키보드가 가린 높이(CSS px, 아래에서)
let vw = 0, vh = 0;
let userClosed = false;
let connectAt = 0; // [연결] 또는 다시 연결을 시작한 때
let everViewed = false; // 이번 방문에서 화면을 본 적이 있다
let lostAt = 0; // 다시 연결이 시작된 때(0 이면 아님)
let retryN = 0;
let retryTimer: ReturnType<typeof setTimeout> | undefined;
let helloTimer: ReturnType<typeof setTimeout> | undefined;
let pingTimer: ReturnType<typeof setInterval> | undefined;
let stepTimer: ReturnType<typeof setInterval> | undefined;
let step = 0;
let rttMs = -1;
let decHw: boolean | null = null;
let stallLevel = 0;
let stallRecv = false; // 멈춘 사이 영상 패킷은 왔다
let lastPongAt = 0;
let stallTimer: ReturnType<typeof setInterval> | undefined;
const PONG_LATE_MS = 1600; // PING 은 1초마다
let stallHide: ReturnType<typeof setTimeout> | undefined;
let eventNote = "";
let reasonNote = "";
let wakeLock: WakeLockSentinel | null = null;
let longN = 0;

function setScreen(s: Screen): void {
  if (screen === s) return;
  screen = s;
  body.dataset.screen = s;
  if (s !== "view" && s !== "reconnect") { ime = null; imePendingSince = 0; }
  renderIme();
  if (s === "view") imeAutoFocus("view");
  phoneKbdSync(s === "view" ? "view" : "leave"); // 폰 키보드: 영상이 뜨면 열린 입력칸을 따라, 떠나면 거둔다
  $("start").hidden = !(s === "start" || s === "connecting");
  $("error").hidden = s !== "error";
  bar.hidden = !(s === "view" || s === "reconnect");
  $("handle").hidden = !(s === "view" || s === "reconnect");
  setInfoVisibility();
  if (s !== "view") { closeBar(); clearInterval(stallTimer); stallLevel = 0; }
  if (s === "start" || s === "error") { closeSheet(); kbd?.blur(); }
  if (s === "start") { refreshHealth(); }
  renderPill();
  layout();
}

// ── 시작 화면: 상태 줄(/api/health), 지난 화면 ──
let healthTimer: ReturnType<typeof setInterval> | undefined;
async function refreshHealth(): Promise<void> {
  clearInterval(healthTimer);
  healthTimer = setInterval(() => { if (screen === "start") void refreshHealth(); else clearInterval(healthTimer); }, 15_000);
  const st = $("status");
  try {
    const r = await fetch("/api/health", { cache: "no-store" });
    const h = await r.json() as { adb: string; viewers: number; shared: string };
    if (h.adb === "ok") {
      st.dataset.tone = "ok";
      $("status-text").textContent = h.viewers > 0 ? t("health.okViewers", h.viewers) : t("health.ok");
    } else {
      st.dataset.tone = "error";
      $("status-text").textContent = t(h.adb === "unauthorized" ? "health.adbAuth" : h.adb === "key_error" ? "health.adbKey" : "health.adbDown");
    }
  } catch {
    st.dataset.tone = "error";
    $("status-text").textContent = t("health.unreachable");
  }
}

/** 지난 마지막 화면(어둡게). 처음이면 없다(바탕만). */
function showLast(): void {
  const src = store.get("last");
  let img = document.getElementById("last") as HTMLImageElement | null;
  if (!src || !src.startsWith("data:image/jpeg")) { img?.remove(); return; }
  if (!img) {
    img = document.createElement("img");
    img.id = "last"; img.className = "last"; img.alt = "";
    $("start").prepend(img);
  }
  img.src = src;
}

// ── 연결 단계 표시 ──
const STEPS: Key[] = ["step.1", "step.2", "step.3"];
function setStep(n: number): void {
  step = n;
  $("steps").hidden = n === 0;
  $("step-text").textContent = n ? t(STEPS[n - 1]!) : "";
  if (n && !stepTimer) {
    stepTimer = setInterval(() => {
      const s = (performance.now() - connectAt) / 1000;
      $("step-time").textContent = [t("step.secs", s.toFixed(1)), retryN && reasonNote ? reasonNote : s > 8 ? t("step.slow") : "", retryN ? t("step.retry", retryN) : ""].filter(Boolean).join(" · ");
    }, 100);
  }
  if (!n) { clearInterval(stepTimer); stepTimer = undefined; $("step-time").textContent = ""; }
}

// ── 워커 ──
function ensureWorker(): Worker {
  if (worker) return worker;
  const w = new Worker(WORKER_URL, { type: "module", name: "media" });
  const off = canvas.transferControlToOffscreen(), hqOff = hqCanvas.transferControlToOffscreen();
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  // 진단용 주소 옵션(A/B): ?draw=raf(rAF 마다 최신 하나), ?hw=sw(소프트웨어 디코더 먼저), ?lat=off(optimizeForLatency 끔)
  const q = new URLSearchParams(location.search);
  const drawNow = q.get("draw") !== "raf";
  const hw = decoderPref();
  const lowLatency = q.get("lat") !== "off";
  log("Page", `options draw=${drawNow ? "now" : "raf"} hw=${hw} low_latency=${lowLatency} wt=${wtWant() ? "on" : "off"}`);
  // 시험 길(주소에 ?test_dec_reset_s=N 일 때만): N 초마다 디코더를 버려 디코더 회복(다시 맞추기 why=decoder)을 잰다
  const testDecResetS = Number(new URLSearchParams(location.search).get("test_dec_reset_s")) || 0;
  const init: ToWorker = { t: "init", canvas: off, url: `${proto}//${location.host}/ws/media`, drawNow, hw, lowLatency, hq: hqOff, testDecResetS };
  w.postMessage(init, [off, hqOff]);
  w.onmessage = (e: MessageEvent<FromWorker>) => onWorker(e.data);
  w.onerror = (e) => { jsError("Worker", "error", String(e.message), `${String(e.filename).split("/").pop()}:${e.lineno}:${e.colno}`); showError("general", "worker_error"); };
  w.onmessageerror = () => log("Worker", "messageerror");
  worker = w;
  hqSync(); // 지금 창 크기·모습을 알린다
  return w;
}

let snapWait: ((b: Blob | null) => void) | null = null;
const stallHist: [number, number][] = []; // 최근 5분 멈춤(지표 자세히)
let latPrev: { outMs: number; baseMs: number } | null = null;
/** 출력 지연·base 가 바뀌면 출력 장치가 바뀐 것으로 본다(헤드폰 꽂기·BT 전환, Windows 는 devicechange 가 안 올 수 있다).
 *  10ms 아래는 무시한다: 맥 Chromium 은 같은 장치에서도 outputLatency 가 몇 ms 씩 오간다. */
const OUT_CHANGE_MS = 10;
function checkOutput(): void {
  const l = audioEngine.latency();
  if (!sess || l.outMs < 0) { latPrev = null; return; }
  if (latPrev && latPrev.outMs > 0 && (Math.abs(l.outMs - latPrev.outMs) >= OUT_CHANGE_MS || l.baseMs !== latPrev.baseMs)) {
    log("Audio", `output_change out_latency_ms=${l.outMs} from_ms=${latPrev.outMs} base_latency_ms=${l.baseMs} from_base_ms=${latPrev.baseMs}`);
    worker?.postMessage({ t: "audio_device", why: "latency" } satisfies ToWorker);
  }
  latPrev = { outMs: l.outMs, baseMs: l.baseMs };
}
const tickBuf: WorkerTick[] = [];
let lastTick: WorkerTick | null = null;

function onWorker(m: FromWorker): void {
  switch (m.t) {
    case "size":
      vw = m.w; vh = m.h;
      log("Video", `size ${vw}x${vh}`);
      layout();
      void lockOrientation(); // 화면 회전(캡처 다시 시작)으로 영상 방향이 바뀌면 잠금도
      break;
    case "first_frame": {
      const total = Math.round(performance.now() - connectAt);
      log("Session", `first_frame_ms=${total} attach_ms=${m.ms} retry_n=${retryN}`);
      if (outage) { log("Session", `restored outage_ms=${Math.round(performance.now() - outage.at)} tries=${outage.tries} why_first=${outage.why} transport=${lastTick?.tr ?? "-"}`); outage = null; }
      everViewed = true; lostAt = 0; retryN = 0; reasonNote = "";
      setStep(0);
      setScreen("view");
      break;
    }
    case "stall":
      // 아무것도 안 오는 멈춤은 정지 화면일 수 있다(인코더는 화면이 바뀔 때만 낸다): 조작 길 PONG 도 늦을 때만 알린다.
      stallLevel = m.level; stallRecv = m.recv;
      clearTimeout(stallHide);
      clearInterval(stallTimer);
      if (m.level === 0) { stallHide = setTimeout(() => { eventNote = ""; renderPill(); }, 300); }
      else { renderPill(); stallTimer = setInterval(renderPill, 250); }
      break;
    case "resync":
      // 워커가 미디어 길을 다시 붙였거나 디코더를 새로 만들었다 — 중계기에 GOP 를 다시 보내 달라고(features bit0 일 때만 워커가 부른다)
      if (ctrl?.readyState === WebSocket.OPEN && sess) ctrl.send(resyncFrame(m.why));
      break;
    case "media":
      log("Media", m.up ? "up" : "down");
      break;
    case "transport":
      log("Session", `transport=${m.tr} why=${m.why}`);
      // 열지 못한 것만 기억한다(보던 중 끊김·조용함은 망이 잠깐 나빴을 수 있어 다음에 다시 시도).
      if (["wt_timeout", "wt_failed", "wt_error", "wt_no_data", "wt_poor", "wt_no_datagrams"].includes(m.why)) store.set(WT_FAIL_KEY, String(Date.now()));
      break;
    case "media_failed":
      log("Media", "failed");
      lost("net");
      break;
    case "h265_fail":
      // 된다고 했는데 못 풀었다: 이 탭은 닫을 때까지 H.264 만 받는다
      if (!h265OK) break;
      log("Video", `h265_fail why=${m.why}`);
      h265OK = false;
      try { sessionStorage.setItem(H265_FAIL_KEY, "1"); } catch { /* 막힘 */ }
      reconnectNow("h265_fail", false, "");
      break;
    case "fatal":
      showError("browser", m.why);
      break;
    case "tick":
      lastTick = m.s;
      tickBuf.push(m.s);
      sessTick(m.s);
      stallHist.push([performance.now(), m.s.stallN]);
      while (stallHist.length && performance.now() - stallHist[0]![0] > 300_000) stallHist.shift();
      if (tickBuf.length >= 5) { statsLine(); tickBuf.length = 0; }
      checkOutput();
      renderInfo();
      break;
    case "log":
      log(m.tag, m.msg);
      break;
    case "snapshot":
      snapWait?.(m.blob);
      break;
    case "dec_hw":
      decHw = m.hw;
      break;
    case "hq":
      hqCanvas.hidden = !m.on;
      log("Video", `hq ${m.on ? "on" : `idle why=${m.why}`} scale=${m.scale.toFixed(2)} box=${m.box} video=${m.video}`);
      break;
  }
}

// ── 소리: 기본 opus. 주소 ?audio=raw|flac|opus|off 가 저장값(설정의 "소리 방식")을 이긴다 ──
const audioEngine = new AudioEngine(log, () => worker?.postMessage({ t: "audio_flush" } satisfies ToWorker),
  (why) => worker?.postMessage({ t: "audio_device", why } satisfies ToWorker));
// 소리 크기(앱과 같은 규칙): 받는 쪽에서만 줄인다(0~100%, 기본 100%, localStorage 에 기억)
let volumePct = clampVolume(store.get("volume") ?? undefined);
audioEngine.setVolume(volumeGain(volumePct));
function audioWant(): AudioWant {
  const q = new URLSearchParams(location.search).get("audio") ?? store.get("audio") ?? "opus"; // 설정의 "소리 방식"
  const w: AudioWant = q === "raw" || q === "flac" || q === "off" ? q : "opus";
  return w !== "off" && !AudioEngine.supported() ? "off" : w;
}
let audioNote = ""; // Stats 의 audio= (소리를 안 받는 까닭)

/** W_OK 뒤: 소리를 받으면 새 SAB·노드를 워커에 건네고, 그다음 붙는다. */
async function startMedia(w: Worker, s: WOk): Promise<void> {
  let on = false;
  if (s.audio !== "off") {
    const sh = await audioEngine.startSession();
    if (sh) {
      const nt = (navigator as Navigator & { connection?: { type?: string } }).connection?.type;
      w.postMessage({ t: "audio", shared: sh, netType: nt } satisfies ToWorker);
      on = true;
    }
  }
  audioNote = on ? "" : s.audio === "off" ? "off" : "disabled";
  if (sess !== s) return; // 그사이 끊겼다
  w.postMessage({ t: "attach", session: s.session, token: s.token, wt: s.wt, resync: ((s.features ?? 0) & RESYNC.FEATURE) !== 0, h265: s.codec === CODEC.H265 } satisfies ToWorker);
  log("Session", `media want=${s.wt ? "wt" : "ws"}${s.wt ? "" : ` why=${wtWhyNot()}`}`);
}

/** WebTransport 를 쓸지: 브라우저에 있고 ?wt=off 가 아니고, 30분 안에 열기에 실패하지 않았으면(그 브라우저·망에서 안 되는 WT 로
 *  연결마다 3초를 잃지 않게). 중계기가 W_OK 에 wt 를 줘야 실제로 쓴다. ?wt=on 이면 실패 기억을 무시한다. */
const WT_FAIL_KEY = "wt_fail_at", WT_FAIL_MS = 30 * 60_000;
/** WT 를 안 쓴 까닭. */
function wtWhyNot(): string {
  const q = new URLSearchParams(location.search).get("wt");
  if (typeof WebTransport !== "function") return "no_webtransport";
  if (!("datagrams" in WebTransport.prototype)) return "no_datagrams";
  if (q === "off") return "query_off";
  const at = Number(store.get(WT_FAIL_KEY) ?? 0);
  if (q !== "on" && Date.now() - at <= WT_FAIL_MS) return `wt_fail_memory age_s=${Math.round((Date.now() - at) / 1000)}`;
  return "relay_no_wt";
}
function wtWant(): boolean {
  const q = new URLSearchParams(location.search).get("wt");
  // 데이터그램이 없는 WebTransport(맥 Safari 27.2: 열리지만 t.datagrams 가 없다)는 쓰지 않는다.
  if (typeof WebTransport !== "function" || !("datagrams" in WebTransport.prototype) || q === "off") return false;
  if (q === "on") return true;
  return Date.now() - Number(store.get(WT_FAIL_KEY) ?? 0) > WT_FAIL_MS;
}

// ── 연결 ──
function wsURL(path: string): string {
  return `${location.protocol === "https:" ? "wss:" : "ws:"}//${location.host}${path}`;
}

function connect(): void {
  clearTimeout(retryTimer);
  userClosed = false;
  connectAt = performance.now();
  if (!everViewed || screen === "start" || screen === "connecting") { setScreen("connecting"); }
  setStep(1);
  const w = ensureWorker();
  closeCtrl();
  const s = new WebSocket(wsURL("/ws"));
  s.binaryType = "arraybuffer";
  ctrl = s;
  const reader = new FrameReader();
  clearTimeout(helloTimer);
  helloTimer = setTimeout(() => { if (ctrl === s && !sess) { log("Session", "hello_timeout"); lost("net"); } }, HELLO_TIMEOUT_MS);
  s.onopen = async () => {
    await h265Probe; // 보통 페이지를 열 때 이미 끝났다
    if (ctrl !== s) return;
    const want = toSend(own, memVals());
    sentVals = want;
    const audio = audioWant();
    const apply = applyNext;
    applyNext = false;
    s.send(wHelloFrame({ ver: 1, prefix: prefix(), maxFps: want.fps, maxSize: 0, audio, apply, want: wtWant() ? "wt" : "ws", maxDatagram: 0, client: clientName(), resync: true,
      bitrateKbps: want.kbps, codecs: SETTINGS.CODEC_H264 | (h265OK ? SETTINGS.CODEC_H265 : 0), codecPref: want.codec, ownIfAlone: true }));
    setStep(2);
    log("Session", `hello prefix=${prefix().toString(16).padStart(4, "0")} fps=${want.fps} audio=${audio} apply=${apply} mode=${mode} client="${clientName()}" bitrate_kbps=${want.kbps} h265=${h265OK ? 1 : 0} codec_pref=${want.codec} live=${own.live ? 1 : 0}`);
  };
  s.onmessage = (ev) => {
    if (ctrl !== s) return;
    let frames;
    try { frames = reader.push(new Uint8Array(ev.data as ArrayBuffer)); } catch (err) { log("Ctrl", `bad frame ${String(err)}`); s.close(); return; }
    for (const f of frames) onCtrl(f.type, f.payload, w);
  };
  let openAt = 0;
  s.addEventListener("open", () => { openAt = performance.now(); });
  s.onclose = (ev) => {
    if (ctrl !== s) return;
    ctrl = null;
    stopPing();
    if (userClosed) return;
    log("Ctrl", `closed code=${ev.code} reason="${ev.reason.slice(0, 60)}" clean=${ev.wasClean ? 1 : 0} alive_ms=${openAt ? Math.round(performance.now() - openAt) : -1} last_pong_ms=${lastPongAt ? Math.round(performance.now() - lastPongAt) : -1}`);
    if (screen !== "error") lost("net");
  };
}

function onCtrl(type: number, p: Uint8Array, w: Worker): void {
  switch (type) {
    case T.W_OK: {
      clearTimeout(helloTimer);
      sess = parseWOk(p);
      ime = null; imePendingSince = 0; renderIme();
      remoteIme = false;
      onImeInfo(IME_NONE);
      announceTake();
      inflight = null; // 앞 세션에서 끊기 직전에 보낸 묶음: 중계기가 닫으면서 마저 올린다(답은 못 받는다)
      log("Session", `ok session=${sess.session.toString(16).padStart(8, "0")} name=${sess.name} fps=${sess.maxFps} max_size=${sess.maxSize} audio=${sess.audio} viewers=${sess.viewers} ms=${Math.round(performance.now() - connectAt)}` +
        (sess.bitrateKbps === undefined ? "" : ` bitrate_kbps=${sess.bitrateKbps} cap=${sess.capSupported ? 1 : 0} encoder=${sess.encoder || "default"} pick=${sess.pick ?? "-"} vcodec=${sess.codec === CODEC.H265 ? "h265" : "h264"} avail=${sess.codecAvail ?? "-"} why=${sess.codecWhy ?? "-"}`));
      own = onOk(memVals(), sentVals, sess);
      renderOwn();
      sessBegin(sess.session);
      logConfig("connect");
      setStep(3);
      void startMedia(w, sess);
      lastPongAt = performance.now();
      startPing();
      break;
    }
    case T.ERR:
      onErr(errReason(p));
      break;
    case T.PONG: {
      const t = Number(new DataView(p.buffer, p.byteOffset, 8).getBigUint64(0));
      rttMs = Date.now() - t;
      lastPongAt = performance.now();
      break;
    }
    case T.LOG_INFO:
      onLogInfo(p);
      break;
    case T.STATS:
      log("Relay", new TextDecoder().decode(p));
      break;
    case T.IME_INFO: {
      const info = parseImeInfo(p);
      if (info.up !== remoteIme) log("Ime", `remote ${info.up ? "up" : "down"}`);
      remoteIme = info.up;
      onImeInfo(info);
      break;
    }
    case T.IME_STATE: {
      ime = parseImeState(p);
      imePendingSince = 0;
      log("Ime", `state=${ime.state} want=${ime.want} by=${ime.by} err=${ime.err}`);
      renderIme();
      break;
    }
    case T.EVENT: { // 예약: 중계기는 지금 보내지 않는다(PROTOCOL 0x15). 받기는 쓸 일이 생길 때를 위해 둔다.
      const e = parseEvent(p);
      log("Event", JSON.stringify(e));
      if (e.event === "restart") {
        eventNote = e.why === "capture_reset" ? t("event.rotate") : t("event.restart");
        renderPill();
      }
      break;
    }
  }
}

function onErr(code: string): void {
  log("Session", `err ${code}`);
  clearTimeout(helloTimer);
  const c = code.split(":")[0]!.trim();
  switch (c) {
    case "replaced": showError("replaced", code); break;
    case "too_many_viewers": showError("full", code); break;
    case "shared_restart_loop": showError("loop", code); break;
    case "bad_settings": showError("general", code); break;
    case "settings_changed": reasonNote = t("note.settingsChanged"); lost("err"); break;
    case "shutdown": reasonNote = t("note.shutdown"); lost("err"); break;
    // "shared_start_failed: starting": 느린 기기라 서버가 아직 뜨는 중이다. 다시 붙으면 그 띄우기를 이어서 기다린다.
    case "shared_start_failed": reasonNote = t(code.endsWith(": starting") ? "note.starting" : "health.adbDown"); lost("err"); break;
    default: showError("general", code);
  }
}

function closeCtrl(): void {
  if (!ctrl) return;
  const s = ctrl;
  ctrl = null;
  s.onclose = s.onmessage = s.onopen = null;
  s.close();
  stopPing();
}

function startPing(): void {
  stopPing();
  pingTimer = setInterval(() => { if (ctrl?.readyState === WebSocket.OPEN) ctrl.send(pingFrame(Date.now())); }, 1000);
  logTimer = setInterval(() => void sendLog(), LOG_EVERY_MS);
}
function stopPing(): void { clearInterval(pingTimer); pingTimer = undefined; clearInterval(logTimer); logTimer = undefined; }

// ── 로그 보내기(W_LOG): 30초마다·끊을 때 gzip 묶음. 중계기는 LOG_UPLOAD=1 이면 Redroid viewer-logs/web-<접두>/ 에 붙이고, 아니면 받기만 한다. 둘 다 LOG_INFO 로 답한다 ──
// 답(size ≥ 0)을 받기 전까지 묶음을 들고 있고, size=-1(올리기 실패)이나 20초 무답이면 다음 묶음 앞에 다시 넣는다.
// 탭을 닫을 때 못 보낸 줄은 localStorage(최근 1MB)에 두었다가 다음 연결에 보낸다(IndexedDB 고리 대신 — 더 단순).
const LOG_EVERY_MS = 30_000;
const LOG_ACK_MS = 20_000;
let logTimer: ReturnType<typeof setInterval> | undefined;
let inflight: { lines: string[]; at: number; sentMs: number } | null = null;
let logUp = { n: 0, fail: 0, bytes: 0 };
let logSeq = 0;
let clockAt = -1e12; // 마지막 Clock 줄(10분마다)
async function sendLog(): Promise<void> {
  const s = ctrl;
  if (!s || s.readyState !== WebSocket.OPEN || typeof CompressionStream === "undefined") return;
  if (inflight) {
    if (performance.now() - inflight.at < LOG_ACK_MS) return;
    requeueInflight("timeout");
  }
  if (!unsent.length) return;
  // 줄은 실제로 보낼 때 뺀다: gzip 을 기다리는 사이 탭이 닫혀도 줄이 unsent 에 남아 저장된다
  const body = unsent.slice(0, 1999);
  // 묶음 머리: 묶음의 첫 줄로 차례·줄 수·버린 수 — 뒤에서 겹침·빠짐을 가른다
  const head = `${isoTs(new Date())} Log batch seq=${++logSeq} lines=${body.length} drop_n=${logDropN} tab=${tabId} session=${sess ? sess.session.toString(16).padStart(8, "0") : "-"}`;
  const lines = [head, ...body];
  const gz = new Uint8Array(await new Response(new Blob([lines.join("\n") + "\n"]).stream().pipeThrough(new CompressionStream("gzip"))).arrayBuffer());
  if (gz.length > 512 * 1024 || s.readyState !== WebSocket.OPEN || inflight) return;
  const at = unsent.indexOf(body[0]!);
  if (at < 0) return; // 그사이 넘쳐 버려졌다: 다음 번에
  unsent.splice(at, body.length);
  inflight = { lines, at: performance.now(), sentMs: Date.now() };
  logUp.bytes += gz.length;
  s.send(encodeFrame(T.W_LOG, gz));
}
/** 끊기 직전 마지막 묶음. 답을 기다리는 앞 묶음은 중계기가 이미 받았으니(닫으면서 마저 올린다) 놓고, 남은 줄을 바로 보낸다.
 *  보낸 묶음도 답을 못 받으니 놓는다 — 다음 연결에서 다시 보내 두 번 올라가지 않게. */
async function sendLogFinal(): Promise<void> {
  inflight = null;
  await sendLog();
  inflight = null;
}
function requeueInflight(why: string): void {
  if (!inflight) return;
  unsent = inflight.lines.concat(unsent).slice(-6000);
  inflight = null;
  logUp.fail++;
  if (logUp.fail <= 3) log("Log", `upload_retry why=${why} fail=${logUp.fail}`);
}
function onLogInfo(p: Uint8Array): void {
  if (p.length < 24) return;
  const v = new DataView(p.buffer, p.byteOffset, 24);
  const size = Number(v.getBigInt64(0));
  // 시계 맞추기: 중계기 벽시계와의 차. 처음과 10분마다(앱 Clock 줄과 같은 이름)
  if (inflight && p.length >= 24) {
    const now = Date.now(), rtt = now - inflight.sentMs;
    const server = Number(new DataView(p.buffer, p.byteOffset + 16, 8).getBigUint64(0));
    if (server > 0 && performance.now() - clockAt > 600_000) {
      clockAt = performance.now();
      log("Clock", `offset_ms=${Math.round(server - (inflight.sentMs + rtt / 2))} relay_rtt_ms=${rtt} remote_ms=${server}`);
    }
  }
  if (size < 0) { requeueInflight("relay"); return; }
  inflight = null;
  logUp.n++;
  if (logUp.n === 1) log("Log", `upload ok active_bytes=${size} dir_bytes=${v.getBigUint64(8)}`);
}
/** 탭을 닫을 때 못 보낸 줄을 둔다. 다음 방문에 앞에 넣는다. */
function saveLogQueue(): void {
  // 답을 기다리는 묶음은 넣지 않는다: 중계기가 이미 받아 닫으면서 마저 올린다. 넣으면 다음 방문에 또 올라간다.
  let text = unsent.join("\n");
  if (text.length > 1_000_000) text = text.slice(-1_000_000);
  store.set("logq", text);
}
{
  const q = store.get("logq");
  if (q) { unsent = q.split("\n").filter(Boolean).concat(unsent); store.set("logq", ""); }
}
// 탭 닫기·새로 고침: 끝 줄을 동기로 남기고 저장(워커 답은 기다릴 수 없다)
addEventListener("pagehide", () => { if (sess) sessEnd("tab_close"); log("Page", "pagehide"); saveLogQueue(); });

/** 세션을 잃었다: 1·2·4·8·15초 간격으로 다시, 30초 넘게 안 되면 오류. */
function lost(why: string): void {
  clearTimeout(helloTimer);
  closeCtrl();
  worker?.postMessage({ t: "detach" });
  audioEngine.stopSession();
  if (sess) sessEnd(`lost:${why}`);
  sess = null;
  if (userClosed) return;
  const now = performance.now();
  if (!lostAt) { lostAt = now; outage = { at: now, why, tries: 0 }; }
  if (outage) outage.tries++;
  if (now - lostAt > RECONNECT_GIVE_UP_MS) {
    log("Session", `giveup outage_ms=${Math.round(now - lostAt)} tries=${outage?.tries ?? 0} why_first=${outage?.why ?? why}`);
    outage = null;
    showError("general", why === "net" ? "unreachable" : reasonNote || why);
    return;
  }
  if (everViewed) {
    if (!reasonNote && why === "net") reasonNote = t("note.unreachable");
    setScreen("reconnect");
  }
  const wait = BACKOFF_S[Math.min(retryN, BACKOFF_S.length - 1)]! * 1000;
  retryN++;
  log("Session", `reconnect in_ms=${wait} try=${retryN} why=${why}`);
  retryTimer = setTimeout(connect, wait);
}

type ErrKind = "browser" | "replaced" | "full" | "loop" | "general";
const ERRORS: Record<ErrKind, { title: Key; body?: Key; act: Key }> = {
  browser: { title: "err.browser.title", body: "err.browser.body", act: "err.reconnect" },
  replaced: { title: "err.replaced.title", body: "err.replaced.body", act: "err.watchHere" },
  full: { title: "err.full.title", body: "err.full.body", act: "err.reconnect" },
  loop: { title: "err.loop.title", body: "err.loop.body", act: "err.reconnect" },
  general: { title: "err.general.title", act: "err.reconnect" },
};
const REASONS: Record<string, Key> = {
  unreachable: "err.unreachable",
  bad_settings: "err.badSettings",
  worker_error: "err.worker",
  // 공유 서버를 못 띄운 까닭(ERR `shared_start: <까닭>: …`)
  adb_unreachable: "health.adbDown",
  adb_unauthorized: "err.adbAuth",
  adb_key: "err.adbKey",
};

function showError(kind: ErrKind, code: string): void {
  clearTimeout(retryTimer);
  closeCtrl();
  worker?.postMessage({ t: "detach" });
  audioEngine.stopSession();
  if (sess) sessEnd(`error:${code.split(":")[0]!.trim()}`);
  sess = null;
  lostAt = 0; retryN = 0;
  setStep(0);
  const e = ERRORS[kind];
  $("err-title").textContent = t(e.title);
  const why = REASONS[code.startsWith("shared_start:") ? code.split(":")[1]!.trim() : code];
  // code 가 "기기가 응답하지 않아요" 알림 글(reasonNote)이면 그대로 보인다
  $("err-body").textContent = e.body ? t(e.body) : why ? t(why) : code === t("health.adbDown") || code === t("note.starting") ? code : t("err.fallback");
  $("err-act").textContent = t(e.act);
  $("err-act").dataset.kind = kind;
  $("err-detail").textContent = t("err.detail", code, new Date().toTimeString().slice(0, 8));
  log("Session", `error kind=${kind} code=${code}`);
  setScreen("error");
  $("err-act").focus();
}

// ── 끊기(두 번) ──
let quitArmed: ReturnType<typeof setTimeout> | undefined;
function onQuit(): void {
  if (!quit.dataset.armed) {
    quit.dataset.armed = "1";
    log("Ui", "quit_armed");
    $("quit-label").textContent = t("quit.armed");
    quitArmed = setTimeout(disarmQuit, 3000);
    return;
  }
  disarmQuit();
  void disconnect();
}
function disarmQuit(): void {
  clearTimeout(quitArmed);
  delete quit.dataset.armed;
  $("quit-label").textContent = quitLabel();
}
/** 앱 말투: PC 는 "연결 끊기"(앱 메뉴 타일), 폰 막대는 "끊기". */
const quitLabel = () => t(mode === "pc" ? "quit.pc" : "quit.phone");

async function disconnect(): Promise<void> {
  userClosed = true;
  clearTimeout(retryTimer);
  // 지난 화면(320px JPEG)을 이 기기에만 둔다
  if (worker && vw) {
    const blob = await new Promise<Blob | null>((res) => {
      snapWait = res;
      worker!.postMessage({ t: "snapshot" });
      setTimeout(() => res(null), 400);
    });
    snapWait = null;
    if (blob) {
      const url = await new Promise<string>((res) => { const r = new FileReader(); r.onload = () => res(String(r.result)); r.readAsDataURL(blob); });
      store.set("last", url);
    }
  }
  log("Session", "user_disconnect");
  sessEnd("user");
  await sendLogFinal();
  closeCtrl();
  worker?.postMessage({ t: "detach" });
  audioEngine.stopSession();
  sess = null; everViewed = false; lostAt = 0; retryN = 0; reasonNote = ""; eventNote = ""; stallLevel = 0;
  void wakeLock?.release().catch(() => {});
  wakeLock = null;
  if (document.fullscreenElement) void document.exitFullscreen().catch(() => {});
  showLast();
  setScreen("start");
  $("connect").focus();
}

// ── 상태 알약(한 자리, 하나만) ──
function renderPill(): void {
  let kind = "", t1 = "", t2 = "";
  if (screen === "reconnect" && hiddenClosed) { kind = "reconnect"; t1 = t("pill.paused"); t2 = reasonNote; }
  else if (screen === "reconnect") { kind = "reconnect"; t1 = t("pill.reconnecting"); t2 = reasonNote; }
  else if (screen === "view" && eventNote) { kind = "stall"; t1 = eventNote; }
  else if (screen === "view" && stallLevel && (stallRecv || performance.now() - lastPongAt > PONG_LATE_MS)) {
    kind = "stall"; t1 = t(stallLevel === 2 ? "pill.reloading" : "pill.stalled");
  }
  pill.hidden = !kind;
  if (!kind) return;
  pill.dataset.kind = kind;
  $("pill-1").textContent = t1;
  $("pill-2").textContent = t2;
}

// ── 화면 정보(끔·요약·자세히): 1초에 한 번, 미리 만든 칸의 글만 바꾼다 ──
type InfoLevel = "off" | "summary" | "detail";
const infoLevel = (): InfoLevel => {
  const v = store.get("info") ?? "off";
  return v === "summary" || v === "detail" ? v : "off";
};
const detailBox = $("detail");
const DETAIL_ROWS = ["recv", "net", "dec", "link", "stall", "aud", "out"] as const;
const detailCells = new Map<string, HTMLElement>();
for (const k of DETAIL_ROWS) {
  const row = document.createElement("div");
  const a = document.createElement("span"); a.className = "k"; a.textContent = t(`row.${k}`);
  const b = document.createElement("span"); b.className = "v"; b.textContent = "–";
  row.append(a, b); detailBox.append(row); detailCells.set(k, b);
}
function setInfoVisibility(): void {
  const lv = infoLevel();
  statsBox.hidden = !(screen === "view" && lv === "summary");
  detailBox.hidden = !(screen === "view" && lv === "detail");
  bar.querySelector('[data-act="stats"]')!.setAttribute("aria-pressed", String(lv !== "off"));
}
function cycleInfo(): void {
  const next: InfoLevel = { off: "summary", summary: "detail", detail: "off" }[infoLevel()] as InfoLevel;
  store.set("info", next);
  log("Config", `info=${next} from=shortcut`);
  setInfoVisibility(); syncSheet(); renderInfo();
}
function renderInfo(): void {
  if (!lastTick || (statsBox.hidden && detailBox.hidden)) return;
  const s = lastTick, a = s.aud;
  const tone = !pill.hidden && pill.dataset.kind ? "warn" : "ok";
  const snd = !a || a.state !== "on" ? t("stat.audioOff") : t("stat.audio", a.codec === "raw" ? t("codec.raw") : a.codec === "flac" ? "FLAC" : "Opus", a.targetMs);
  if (!statsBox.hidden) {
    $("st-dot").dataset.tone = tone;
    const head = mode === "pc" ? `${vw}×${vh} · ` : ""; // 폰은 좁아 크기를 뺀다
    $("st-line").textContent = `${head}${s.renderFps} fps · ${s.mbps.toFixed(1)} Mbps · ${t("stat.rtt", rttMs >= 0 ? rttMs : "–")} · ${soundOn() ? snd : t("stat.muted")}`;
    return;
  }
  const stalls = stallHist.reduce((x, [, n]) => x + n, 0);
  const lat = audioEngine.latency();
  const trk = a && a.trkQN ? Math.round(a.trkQSum / a.trkQN) : -1;
  const set = (k: string, v: string) => { const c = detailCells.get(k)!; if (c.textContent !== v) c.textContent = v; };
  set("recv", t("stat.recv", s.recvFps, s.renderFps));
  set("net", t("stat.net", s.netMaxMs, rttMs >= 0 ? rttMs : "–"));
  set("dec", t("stat.dec", s.decAvgMs.toFixed(1), s.decP95Ms.toFixed(0), decoderPref() === "prefer-software" ? "SW" : "HW"));
  set("link", `WS · ${s.mbps.toFixed(1)} Mbps`);
  set("stall", t("stat.stalls", stalls));
  set("aud", a && a.state === "on" ? t("stat.aud", a.targetMs, a.bufMs, a.codec) : t("stat.off"));
  set("out", lat.outMs >= 0 ? t("stat.out", lat.outMs + Math.max(trk, 0), lat.outMs, Math.max(trk, 0)) : "–");
}

// ── 설정 패널: 비모달. PC 는 오른쪽 360(영상이 남은 폭으로 줄어 가리지 않는다), 폰 세로는 아래 시트 ──
const sheet = $("sheet");
// 프레임 수·비트레이트(own.ts): 기억은 store, 지금 걸린 값은 own.live. 사용자가 연 연결은 own 을 비우고 시작한다.
const memVals = (): Vals => ({ fps: store.get("fps") === "30" ? 30 : 60, kbps: rateOf(store.get("rate")), codec: store.get("vcodec") === "1" ? 1 : 0 });
let own: Own = NONE;
let sentVals: Vals = memVals();
// H.265 를 하드웨어로 풀 수 있는지 브라우저에 한 번 묻는다. 된다고 하고 못 풀 때가 있어, 한 번 실패한 탭은 다시 묻지 않는다.
const H265_FAIL_KEY = "rv.h265_fail";
let h265OK = false;
const h265Probe = (async () => {
  let failed = false;
  try { failed = sessionStorage.getItem(H265_FAIL_KEY) === "1"; } catch { /* 막힘 */ }
  try {
    h265OK = !failed && !!(await VideoDecoder.isConfigSupported({ codec: "hev1.1.6.L153.B0", hardwareAcceleration: "prefer-hardware" })).supported;
  } catch { /* 모르는 코덱 */ }
  log("Video", `h265 hw=${h265OK ? 1 : 0} failed_tab=${failed ? 1 : 0}`);
  renderOwn();
})();
function setVal(k: "fps" | "rate" | "vcodec", v: string): void {
  store.set(k, v);
  log("Config", `${k === "fps" ? "fps" : k === "rate" ? "bitrate_kbps" : "codec_pref"}=${v} from=sheet`);
  own = changed(own, k === "fps" ? { fps: v === "30" ? 30 : 60 } : k === "rate" ? { kbps: rateOf(v) } : { codec: Number(v) });
  reconnectNow(k, true);
}
function renderOwn(): void {
  const v = shown(own, memVals());
  radio("fps", String(v.fps));
  for (const el of sheet.querySelectorAll<HTMLInputElement>('input[name="rate"]')) { el.checked = el.value === String(v.kbps); el.disabled = own.rate !== "ok"; }
  const now = own.nowKbps && (!v.kbps || !RATES.includes(v.kbps)) ? ` ${t("rate.now", mbps(own.nowKbps))}` : "";
  $("rate-note").textContent = own.rate === "ok" ? t("rate.note") + now : t(own.rate === "old" ? "rate.old" : "rate.ignored");
  radio("vcodec", String(v.codec));
  const why = own.rate === "old" ? "rate.old" : !own.avail ? "vcodec.noEncoder" : !h265OK ? "vcodec.noDecoder" : null;
  for (const el of sheet.querySelectorAll<HTMLInputElement>('input[name="vcodec"]')) el.disabled = why !== null;
  $("vcodec-note").textContent = why ? t(why) : own.fell ? t("vcodec.fell") : t("vcodec.note", own.h265 ? "H.265" : "H.264");
  $("own-note").textContent = t(own.rate === "old" ? "own.old" : follows(own, memVals()) ? "own.follow" : "own.note");
}
const soundOn = () => store.get("sound") !== "0";
let applyNext = false; // 다음 HELLO 에 설정 적용(화질을 바꿨다)
let sheetReturn: HTMLElement | null = null;
function radio(name: string, value: string): void {
  const el = sheet.querySelector<HTMLInputElement>(`input[name="${name}"][value="${value}"]`);
  if (el) el.checked = true;
}
function syncSheet(): void {
  renderOwn();
  radio("codec", store.get("audio") ?? "opus");
  radio("info", infoLevel());
  radio("mode", modePref());
  $<HTMLInputElement>("snd").checked = soundOn();
  renderVolume();
  $<HTMLInputElement>("hq").checked = hqPref();
  $<HTMLInputElement>("ime-compose").checked = store.get("ime_compose") !== "0";
  renderTripleMenu();
  renderIme();
  for (const el of sheet.querySelectorAll<HTMLInputElement>('input[name="codec"]')) el.disabled = !AudioEngine.supported();
}
function renderModeNote(): void {
  const k = `why.${modeWhy}`;
  const name = k in TABLES.en ? t(k as Key) : modeWhy;
  $("mode-note").textContent = t(modeWhy === "manual" || modeWhy === "query" ? "modeNote.fixed" : "modeNote.auto", t(mode === "pc" ? "mode.pc" : "mode.phone"), name);
}
function openSheet(): void {
  if (!sheet.hidden) return;
  syncSheet();
  if (mode === "phone") kbd?.blur(); // 설정을 쓰는 동안은 화면 키보드를 거둔다(아래에서 외우는 초점에도 남지 않게)
  sheetReturn = document.activeElement as HTMLElement | null;
  sheet.hidden = false;
  bar.querySelector('[data-act="settings"]')!.setAttribute("aria-expanded", "true");
  log("Ui", "sheet open");
  phoneKbdSync("sheet_open");
  layout();
  sheet.querySelector<HTMLInputElement>("input:checked")?.focus({ preventScroll: true });
}
function closeSheet(): void {
  if (sheet.hidden) return;
  sheet.hidden = true;
  bar.querySelector('[data-act="settings"]')!.setAttribute("aria-expanded", "false");
  layout();
  // 앱 입력칸이 열려 있으면(typing) 곧바로 숨은 입력칸으로(설정을 닫자마자 칠 수 있게, PC)
  imeAutoFocus("sheet_close");
  phoneKbdSync("sheet_close");
  if (kbd?.focused) return;
  const back = sheetReturn && document.contains(sheetReturn) && sheetReturn !== document.body ? sheetReturn : bar.querySelector<HTMLElement>('[data-act="settings"]');
  back?.focus({ preventScroll: true });
}
const toggleSheet = () => (sheet.hidden ? openSheet() : closeSheet());
$("sheet-close").addEventListener("click", closeSheet);
sheet.addEventListener("keydown", (e) => { if (e.key === "Escape") { e.preventDefault(); closeSheet(); } });
// 다른 기기를 따르는 중에 지금 값과 같은 것을 누르면(change 가 없다) 다시 잇지 않고 기억만 한다.
sheet.addEventListener("click", (e) => {
  const el = e.target as HTMLInputElement, k = el.name === "fps" ? "fps" : el.name === "rate" ? "kbps" : el.name === "vcodec" ? "codec" : null;
  if (!k || !follows(own, memVals()) || String(shown(own, memVals())[k]) !== el.value || String(memVals()[k]) === el.value) return;
  store.set(el.name, el.value);
  log("Config", `${el.name}_remember=${el.value} from=sheet`);
  renderOwn();
});
sheet.addEventListener("change", (e) => {
  const t = e.target as HTMLInputElement;
  switch (t.name || t.id) {
    case "fps": case "rate": case "vcodec": setVal(t.name as "fps" | "rate" | "vcodec", t.value); break;
    case "codec": store.set("audio", t.value); log("Config", `audio=${t.value} from=sheet`); reconnectNow("codec", false); break;
    case "snd": setSound(t.checked); break;
    case "info": store.set("info", t.value); log("Config", `info=${t.value} from=sheet`); setInfoVisibility(); renderInfo(); break;
    case "mode": store.set("mode", t.value); log("Config", `mode_pref=${t.value} from=sheet`); applyMode("setting"); break;
    case "hq": store.set("hq", t.checked ? "1" : "0"); log("Config", `hq=${t.checked ? "on" : "off"} from=sheet`); hqSync(); break;
    case "ime": setIme(t.checked); break;
    case "vol": setVolume(Number(t.value), true); break;
    case "ime-compose": store.set("ime_compose", t.checked ? "1" : "0"); log("Config", `ime_compose=${t.checked ? 1 : 0} from=sheet`); break;
    case "triple-menu": setTripleMenu(t.checked); break;
  }
});

// ---- Redroid 의 화면 키보드 ----
// 스위치는 중계기가 지키는 want 를 보인다(state 를 보이면 켜기에 실패했을 때 다시 눌러 되돌릴 수 없다, 앱과 같음).
// IME_STATE 를 받기 전·끊긴 뒤에는 막는다. 누르면 IME_SET 을 보내고 다음 IME_STATE 로 맞춘다. 다른 시청자가 바꿔도 IME_STATE 가 온다.
function setIme(on: boolean): void {
  if (!sess || !ime || ctrl?.readyState !== WebSocket.OPEN) { renderIme(); return; }
  ctrl.send(encodeFrame(T.IME_SET, new Uint8Array([on ? 1 : 0])));
  imePendingSince = performance.now();
  log("Ui", `ime_set want=${on ? "on" : "off"} was_want=${ime.want} state=${ime.state}`);
  clearTimeout(imeTimer);
  imeTimer = window.setTimeout(() => {
    if (!imePendingSince) return;
    imePendingSince = 0;
    log("Ime", `no_answer ms=${IME_WAIT_MS}`);
    renderIme(true);
  }, IME_WAIT_MS);
  renderIme();
}
function renderIme(noAnswer = false): void {
  const sw = $<HTMLInputElement>("ime"), note = $("ime-note");
  const live = !!sess && (screen === "view" || screen === "reconnect");
  if (!live || !ime) {
    sw.checked = ime?.want === "on";
    sw.disabled = true;
    note.textContent = t(live ? "ime.waiting" : "ime.offline");
    return;
  }
  sw.checked = ime.want === "on";
  sw.disabled = imePendingSince > 0;
  sw.setAttribute("aria-busy", String(imePendingSince > 0));
  const own = `web:${prefix().toString(16).padStart(4, "0")}`;
  const who = ime.by.startsWith("app:") ? t("ime.byApp") : ime.by.startsWith("web:") && ime.by !== own ? t("ime.byWeb") : "";
  if (imePendingSince > 0) note.textContent = t("ime.pending");
  else if (noAnswer || ime.state === "unknown" || ime.err !== "-") note.textContent = t("ime.unknown");
  else if (ime.state !== ime.want) note.textContent = t(ime.state === "on" ? "ime.failOn" : "ime.failOff");
  else note.textContent = [t(mode === "pc" ? "ime.tipPc" : "ime.tipPhone"), t("ime.tipBoth"), who].filter(Boolean).join(" ");
}
/** 슬라이더를 지금 값으로(글·스크린리더 값·채운 막대). */
function renderVolume(): void {
  const el = $<HTMLInputElement>("vol");
  el.value = String(volumePct);
  el.setAttribute("aria-valuetext", `${volumePct}%`);
  el.style.setProperty("--vol", `${volumePct}%`);
  $("vol-out").textContent = `${volumePct}%`;
}
/** 소리 크기를 바꾼다(끄는 중에도 기억). 끌어 옮기는 동안(input)은 소리만 바꾸고, 놓을 때·키 한 번(change)에 기억하고 로그 한 줄. */
function setVolume(pct: number, commit: boolean): void {
  const v = clampVolume(pct);
  volumePct = v;
  audioEngine.setVolume(volumeGain(v));
  renderVolume();
  if (!commit) return;
  store.set("volume", String(v));
  // 앱과 같은 꼴: `Audio gain pct=<퍼센트> db=<dB|mute> from=sheet`
  log("Audio", `gain pct=${v} db=${v <= 0 ? "mute" : volumeDb(v).toFixed(1)} from=sheet`);
}
$<HTMLInputElement>("vol").addEventListener("input", (e) => setVolume(Number((e.target as HTMLInputElement).value), false));

function setSound(on: boolean): void {
  store.set("sound", on ? "1" : "0");
  audioEngine.setMuted(!on);
  bar.querySelector('[data-act="sound"]')!.setAttribute("aria-pressed", String(on));
  $<HTMLInputElement>("snd").checked = on;
  log("Config", `sound=${on ? 1 : 0}`);
  renderInfo();
}
/** 설정을 바꿔 다시 잇는다(화질은 apply 로 공유 서버 설정까지). 보는 중이 아니면 다음 연결에 쓴다. */
function reconnectNow(why: string, apply: boolean, note = t("note.mySettings")): void {
  if (!sess && screen !== "view" && screen !== "reconnect") { applyNext = applyNext || apply; return; }
  applyNext = apply;
  log("Session", `reconnect why=setting_${why} apply=${apply}`);
  if (sess) sessEnd(`setting_${why}`);
  clearTimeout(retryTimer);
  closeCtrl();
  worker?.postMessage({ t: "detach" });
  audioEngine.stopSession();
  sess = null;
  reasonNote = note;
  setScreen("reconnect");
  connect();
}
// 단축키 목록
{
  const tb = $("keys-table");
  const kbdEl = (s: string) => { const k = document.createElement("kbd"); k.textContent = s; return k; };
  $("kbd-help").replaceChildren(...tNodes("sheet.kbdHelp", kbdEl(`${MOD}K`)));
  $("mod-help").replaceChildren(...tNodes("sheet.modHelp", kbdEl(isMac ? "⌃⌥" : "Ctrl+Alt")));
  const row = (a: string, b: string) => {
    const tr = document.createElement("tr");
    const td1 = document.createElement("td"); td1.textContent = a;
    const td2 = document.createElement("td"); const k = document.createElement("kbd"); k.textContent = b; td2.append(k);
    tr.append(td1, td2); tb.append(tr);
  };
  // 같은 일을 하는 마우스·키는 한 줄에(뒤로·홈)
  const extra: Partial<Record<Shortcut, string>> = { back: ` · ${t("key.backExtra")}`, home: ` · ${t("key.homeExtra")}` };
  for (const [act, key] of SHORTCUT_LIST) row(t(`key.${act}`), `${MOD}${key}${extra[act] ?? ""}`);
}

type NumKey = { [K in keyof WorkerTick]: WorkerTick[K] extends number ? K : never }[keyof WorkerTick];

/** Stats 줄의 소리 칸(앱 AudioPlayer.windowStats 와 같은 이름·차례) + 웹 칸 aud_out_latency_ms·aud_base_latency_ms·aud_burst_frames·aud_hold_min_ms. */
function audioFields(ts: (AudioTick | null)[]): string {
  const a = ts.filter((t): t is AudioTick => t !== null);
  const lat = audioEngine.latency();
  const web = ` aud_out_latency_ms=${lat.outMs < 0 ? "-" : lat.outMs} aud_base_latency_ms=${lat.baseMs < 0 ? "-" : lat.baseMs} aud_ctx=${lat.state} aud_gain=${volumeGain(volumePct).toFixed(3)}`;
  const last = a[a.length - 1];
  if (!last) return `audio=${audioNote || "off"} ` + AUDIO_STATS_FIELDS.map((f) => `${f}=-`).join(" ") + web;
  const S = (f: (t: AudioTick) => number) => a.reduce((x, t) => x + f(t), 0);
  const M = (f: (t: AudioTick) => number) => a.reduce((x, t) => Math.max(x, f(t)), 0);
  const secs = a.length;
  const avN = S((t) => t.avN), rmsN = S((t) => t.rmsN), qN = S((t) => t.trkQN), decN = S((t) => t.decN);
  const ms = (frames: number) => Math.trunc((frames * 1000) / 48_000);
  const trkQ = qN ? Math.round(S((t) => t.trkQSum) / qN) : -1;
  const rms = rmsN ? (20 * Math.log10(Math.max(S((t) => t.rmsSum) / rmsN, 1 / 32768))).toFixed(1) : "-";
  // aud_play_lat_ms: 출력 고리에 있는 양 + 브라우저가 알린 출력 지연(앱은 AudioTrack 타임스탬프로 잰 값)
  const play = trkQ >= 0 && lat.outMs >= 0 ? trkQ + lat.outMs : -1;
  return `audio=${last.state} aud_buf_ms=${last.bufMs} aud_drop_ms=${ms(S((t) => t.dropFrames))} aud_underrun_n=${S((t) => t.underrunN)}` +
    ` av_diff_ms=${avN ? Math.trunc(S((t) => t.avSum) / avN) : "-"} aud_kbps=${((S((t) => t.bytes) * 8) / secs / 1000).toFixed(0)} aud_rms_dbfs=${rms}` +
    ` aud_dec_in_drop_n=${S((t) => t.decInDropN)} aud_in_ms=${ms(S((t) => t.inFrames))} aud_out_ms=${ms(S((t) => t.outFrames))} aud_gap_max_ms=${M((t) => t.gapMaxMs)}` +
    ` av_parts_ms=${last.avParts} av_base_ms=${last.avBase ?? "-"} av_fix_n=${last.avFixN} av_video_hold_n=${S((t) => t.videoHoldN)}` +
    ` aud_target_ms=${last.targetMs} aud_track_ms=${last.trackMs} aud_gap_p95_ms=${last.gapP95 ?? "-"} aud_trk_q_ms=${trkQ < 0 ? "-" : trkQ}` +
    ` aud_play_lat_ms=${play < 0 ? "-" : play} aud_play_lat_max_ms=- aud_dec_us_avg=${decN ? Math.round(S((t) => t.decUsSum) / decN) : last.codec === "raw" ? 0 : "-"}` +
    ` aud_hold_ms=${Math.round(S((t) => t.holdMs))} aud_track_underrun_n=${S((t) => t.trackUnderrunN)}` +
    ` aud_pts_fill_ms=${ms(S((t) => t.fillFrames))} aud_pts_jump_n=${S((t) => t.ptsJumpN)}` +
    web + ` aud_burst_frames=${last.burstFrames || "-"} aud_hold_min_ms=${last.holdMinMs} aud_codec=${last.codec}`;
}

/** transport=wt 면 앱 udp 칸(FrameAssembler FIELDS + aud_udp_*)을 5초 창으로 더해 붙인다. */
function udpFields(): string {
  const u = tickBuf.map((t) => t.udp).filter((x) => x !== null);
  if (!u.length) return "";
  const c = new Counts();
  for (const x of u) Object.assign(c, { shards: c.shards + x.v.shards, expected: c.expected + x.v.expected, fec: c.fec + x.v.fec,
    nackSent: c.nackSent + x.v.nackSent, nackRecovered: c.nackRecovered + x.v.nackRecovered, dropIncomplete: c.dropIncomplete + x.v.dropIncomplete,
    frozenMs: c.frozenMs + x.v.frozenMs, reorder: c.reorder + x.v.reorder, gapMaxMs: Math.max(c.gapMaxMs, x.v.gapMaxMs), frames: c.frames + x.v.frames, late: c.late + x.v.late });
  const s = (f: (x: (typeof u)[number]) => number) => u.reduce((a, x) => a + f(x), 0);
  return ` ${udpLine(c)} aud_udp_lost_n=${s((x) => x.audLost)} aud_udp_recovered_n=${s((x) => x.audRec)}` +
    ` aud_udp_lost_whole_n=${s((x) => x.audLostWhole)} aud_udp_lost_partial_n=${s((x) => x.audLostPartial)}`;
}

/** 선명하게 키우기(PC): 켠 동안 그린 수, 그리기 호출 시간, GPU 가 밀린 프레임 수. 폰 모습이면 hq=-. */
function hqFields(): string {
  const h = tickBuf.map((t) => t.hq).filter((x) => x !== null), n = h.reduce((a, x) => a + x.n, 0);
  if (mode !== "pc") return " hq=-";
  if (!n) return " hq=off";
  return ` hq=on hq_n=${n} hq_ms_avg=${(h.reduce((a, x) => a + x.msSum, 0) / n).toFixed(2)} hq_ms_max=${Math.max(...h.map((x) => x.msMax)).toFixed(1)} hq_behind_n=${h.reduce((a, x) => a + x.behindN, 0)}`;
}

function statsLine(): void {
  const n = tickBuf.length;
  const sum = (k: NumKey) => tickBuf.reduce((a, t) => a + t[k], 0);
  const max = (k: NumKey) => tickBuf.reduce((a, t) => Math.max(a, t[k]), 0);
  const q0n = sum("decQ0N");
  const tr = tickBuf[n - 1]?.tr ?? "ws";
  log("Stats", `fps_setting=${sess?.maxFps ?? 0} transport=${tr} recv_fps=${(sum("recvFps") / n).toFixed(1)} render_fps=${(sum("renderFps") / n).toFixed(1)}` +
    ` src_gap_n=${sum("srcGapN")} src_max_ms=${max("srcMaxMs")} net_max_ms=${max("netMaxMs")} net_gap_n=${sum("netGapN")} rtt_ms=${rttMs}` +
    ` stall_render_n=${sum("stallN")} stall_render_ms=${sum("stallMs")} render_max_ms=${max("renderMaxMs")}` +
    ` dec_avg_ms=${(sum("decAvgMs") / n).toFixed(1)} dec_p95_ms=${max("decP95Ms").toFixed(1)}` +
    ` dec_n=${sum("decN")} dec_q0_n=${q0n} dec_q0_avg_ms=${q0n ? (tickBuf.reduce((a, t) => a + t.decQ0AvgMs * t.decQ0N, 0) / q0n).toFixed(1) : "-"}` +
    ` dec_q0_p95_ms=${q0n ? max("decQ0P95Ms").toFixed(1) : "-"} drops=${sum("drops")} bytes=${sum("bytes")}` +
    ` mbps=${(sum("mbps") / n).toFixed(2)} dec_hw=${decHw === null ? "-" : decHw ? 1 : 0} dec_queue_max=${max("decQueueMax")}` +
    ` canvas_drop_n=${sum("canvasDropN")} resync_n=${sum("resyncN")} main_long_n=${longN} main_long_ms_max=${Math.round(longMax)} main_long_ms_sum=${Math.round(longSum)}` +
    ` main_lag_max_ms=${Math.round(mainLagMax)} worker_lag_max_ms=${max("workerLagMs")} client="${clientName()}"` + hqFields() + udpFields() + wtStatsFields());
  // 소리 칸은 따로 한 줄(중계기 로그는 긴 줄을 자른다, web_log.go webLogMaxLine)
  log("Stats", audioFields(tickBuf.map((t) => t.aud)));
  longN = 0; longMax = 0; longSum = 0; mainLagMax = 0;
}

// ── 세션 끝 줄·요약: 중계기 세션(W_OK)마다 1초 tick 을 쌓아, 어떻게 끝나든(끊기·잃음·오류·숨김·탭 닫기) 한 번 남긴다 ──
let sessAcc: { id: string; at: number; ticks: number; frames: number; recv: number; fpsMin: number; stallN: number; stallMs: number;
  netGapN: number; srcGapN: number; renderMax: number; bytes: number; trs: Set<string>; drops: number } | null = null;
let outage: { at: number; why: string; tries: number } | null = null; // 끊김 시작(다시 이어질 때 restored outage_ms)
function sessBegin(id: number): void {
  sessAcc = { id: id.toString(16).padStart(8, "0"), at: performance.now(), ticks: 0, frames: 0, recv: 0, fpsMin: Infinity, stallN: 0, stallMs: 0,
    netGapN: 0, srcGapN: 0, renderMax: 0, bytes: 0, trs: new Set(), drops: 0 };
}
function sessTick(t: WorkerTick): void {
  const a = sessAcc;
  if (!a || (a.frames === 0 && t.renderFps === 0)) return; // 첫 그림 전(시작)은 세지 않는다
  a.ticks++; a.frames += t.renderFps; a.recv += t.recvFps; if (t.renderFps < a.fpsMin) a.fpsMin = t.renderFps;
  a.stallN += t.stallN; a.stallMs += t.stallMs; a.netGapN += t.netGapN; a.srcGapN += t.srcGapN;
  a.renderMax = Math.max(a.renderMax, t.renderMaxMs); a.bytes += t.bytes; a.drops += t.drops; a.trs.add(t.tr);
}
/** 끝 줄 두 개(앱 Session end·summary 와 같은 이름). 세션마다 한 번. 동기(탭 닫기에서도 부른다). */
function sessEnd(reason: string): void {
  const a = sessAcc;
  if (!a) return;
  sessAcc = null;
  const len = Math.round(performance.now() - a.at);
  log("Session", `end reason=${reason} session=${a.id} length_ms=${len} frames=${a.frames} transport=${[...a.trs].join(">") || "-"} retry_n=${retryN}`);
  log("Session", `summary session=${a.id} length_ms=${len} frames=${a.frames} fps_avg=${a.ticks ? (a.frames / a.ticks).toFixed(1) : "-"}` +
    ` fps_min=${a.ticks ? a.fpsMin : "-"} recv_avg=${a.ticks ? (a.recv / a.ticks).toFixed(1) : "-"} stall_render_n=${a.stallN} stall_render_ms=${a.stallMs}` +
    ` stall_net_n=${a.netGapN} stall_src_n=${a.srcGapN} render_gap_max_ms=${a.renderMax} drops=${a.drops} bytes=${a.bytes} fps_setting=${sess?.maxFps ?? "-"}`);
}

/** 설정 묶음 한 줄: 연결마다. 바뀔 때는 각 자리에서 `Config 이름=값 from=`. */
function logConfig(why: string): void {
  const failAt = Number(store.get("wt_fail_at") ?? 0);
  const q = location.search.replace(/^\?/, "").replace(/[^\w=&.-]/g, "").slice(0, 80);
  log("Config", `why=${why} fps=${memVals().fps} audio=${audioWant()} sound=${soundOn() ? 1 : 0} audio_gain=${volumePct} info=${infoLevel()} mode_pref=${modePref()}` +
    ` mode=${mode} hq=${hqPref() ? "on" : "off"} ime_compose=${store.get("ime_compose") !== "0" ? 1 : 0} triple_menu=${tripleMenu ? "on" : "off"} wt_fail_age_s=${failAt ? Math.round((Date.now() - failAt) / 1000) : "-"} bitrate_kbps=${memVals().kbps} codec_pref=${memVals().codec} query="${q}"`);
}

// 주 스레드 늦음: 250ms 마다 돌아야 할 것이 얼마나 늦었나
let longMax = 0, longSum = 0, mainLagMax = 0;
{
  let due = performance.now() + 250;
  setInterval(() => {
    const now = performance.now();
    const lag = now - due;
    if (screen === "view" && lag > mainLagMax) mainLagMax = lag;
    due = now + 250;
  }, 250);
}

/** WT 브라우저 쪽 망 지표: getStats 가 있는 브라우저만, 5초 창의 차. */
let wtPrev: WtStatsSnap | null = null;
function wtStatsFields(): string {
  const cur = lastTick?.wt ?? null;
  if (!cur || lastTick?.tr !== "wt") { wtPrev = null; return ""; }
  const d = (k: keyof WtStatsSnap) => (wtPrev && cur[k] >= 0 && wtPrev[k] >= 0 ? cur[k] - wtPrev[k] : -1);
  const v = (n: number) => (n < 0 ? "-" : String(Math.round(n)));
  const out = ` wt_rtt_ms=${v(cur.rttMs)} wt_rtt_var_ms=${v(cur.rttVarMs)} wt_min_rtt_ms=${v(cur.minRttMs)} wt_pkt_lost_n=${v(d("pktLost"))}` +
    ` wt_dgram_in_drop_n=${v(d("dgInDrop"))} wt_dgram_out_lost_n=${v(d("dgOutLost"))} wt_dgram_out_expired_n=${v(d("dgOutExpired"))} wt_bytes_in=${v(d("bytesIn"))}`;
  wtPrev = cur;
  return out;
}

/** 기기·환경 한 줄: 페이지마다 한 번. GPU 는 WebGL 이름(있으면). */
async function logEnv(): Promise<void> {
  let gpu = "-";
  try {
    const gl = document.createElement("canvas").getContext("webgl");
    const ext = gl?.getExtension("WEBGL_debug_renderer_info");
    if (gl && ext) gpu = String(gl.getParameter(ext.UNMASKED_RENDERER_WEBGL)).replace(/"/g, "'").slice(0, 80);
    gl?.getExtension("WEBGL_lose_context")?.loseContext();
  } catch { gpu = "err"; }
  let full = "-";
  try {
    const ua = (navigator as Navigator & { userAgentData?: { getHighEntropyValues(h: string[]): Promise<{ fullVersionList?: { brand: string; version: string }[]; platformVersion?: string }> } }).userAgentData;
    const h = await ua?.getHighEntropyValues(["fullVersionList", "platformVersion"]);
    const b = h?.fullVersionList?.find((x) => /Chrome|Edge|Opera|Samsung/.test(x.brand));
    if (b) full = `${b.brand.replace(/\s+/g, "_")}/${b.version} os=${h?.platformVersion ?? "-"}`;
  } catch { full = "err"; }
  const nav = navigator as Navigator & { deviceMemory?: number };
  log("Page", `env screen=${screen_.width}x${screen_.height} dpr=${devicePixelRatio} win=${innerWidth}x${innerHeight} cores=${nav.hardwareConcurrency ?? "-"}` +
    ` mem_gb=${nav.deviceMemory ?? "-"} gpu="${gpu}" ua_full=${full} coi=${self.crossOriginIsolated ? 1 : 0} wt=${"WebTransport" in self ? 1 : 0}` +
    ` adec=${"AudioDecoder" in self ? 1 : 0} cstream=${typeof CompressionStream !== "undefined" ? 1 : 0}`);
}
const screen_ = window.screen;

// 메모리: 1분마다 JS 힙(Chrome performance.memory), 5분마다 measureUserAgentSpecificMemory(격리된 페이지만)
let uaMemAt = -1e12;
setInterval(() => {
  if (screen !== "view" && screen !== "reconnect") return;
  const pm = (performance as Performance & { memory?: { usedJSHeapSize: number; jsHeapSizeLimit: number } }).memory;
  const mb = (b: number) => (b / 1048576).toFixed(1);
  const base = `js_heap_mb=${pm ? mb(pm.usedJSHeapSize) : "-"} js_heap_limit_mb=${pm ? mb(pm.jsHeapSizeLimit) : "-"} log_queue_n=${unsent.length} log_drop_n=${logDropN}`;
  const mus = (performance as Performance & { measureUserAgentSpecificMemory?: () => Promise<{ bytes: number }> }).measureUserAgentSpecificMemory;
  log("Perf", base);
  // 브라우저가 다음 GC 때 답한다(수십 초 걸릴 수 있다): 답이 오면 따로 한 줄
  if (mus && self.crossOriginIsolated && performance.now() - uaMemAt > 300_000) {
    const t0 = (uaMemAt = performance.now());
    mus.call(performance).then((r) => log("Perf", `ua_mem_mb=${mb(r.bytes)} took_ms=${Math.round(performance.now() - t0)}`),
      (e: Error) => log("Perf", `ua_mem_mb=err:${e.name}`));
  }
}, 60_000);

// ── 배치: 영상 자리(레터박스)는 창 크기가 바뀔 때만 셈한다 ──
const probe = document.createElement("div");
probe.style.cssText = "position:fixed;visibility:hidden;padding-top:env(safe-area-inset-top)";
document.body.append(probe);
let rect = { left: 0, top: 0, width: 1, height: 1 };

const DOCK_H = 96; // PC 바닥 막대: 타일 60 + 위 14 + 아래 22(툴팁 자리)
const SHEET_W = 360;
function layout(): void {
  const W = innerWidth, H = innerHeight;
  const ar = vw && vh ? vw / vh : 1544 / 720;
  const sat = parseFloat(getComputedStyle(probe).paddingTop) || 0;
  const sheetOpen = !sheet.hidden;
  let lay: string;
  let aw = W, ah = H, top = 0, dockW = W;
  if (mode === "pc") {
    // 영상 아래 띠에 막대(영상을 가리지 않는다). 띠가 모자라 영상이 12% 넘게 줄면 막대를 영상 위에 겹치고 숨긴다.
    // 설정 패널이 열리면 영상이 남은 폭에 맞게 줄어든다(비모달: 보면서 바꾼다).
    // 패널 폭을 빼고도 영상 폭이 800 이상이면 영상을 줄이고, 아니면(1024 등) 패널을 영상 위에 겹친다(영상이 너무 작아지지 않게).
    const pw = sheetOpen ? Math.min(SHEET_W, Math.round(W * 0.45)) : 0;
    const sheetOver = sheetOpen && W - pw < 800;
    body.dataset.sheet = sheetOpen ? (sheetOver ? "over" : "side") : "";
    aw = W - (sheetOver ? 0 : pw);
    dockW = W - pw; // 막대는 패널 옆 폭에(패널이 영상을 겹쳐도 막대는 가리지 않는다)
    const full = Math.min(H, aw / ar);
    lay = bar.hidden || H - DOCK_H >= full * 0.88 ? "dock" : "dock-over";
    ah = lay === "dock" ? H - DOCK_H : H;
    document.documentElement.style.setProperty("--sheet-w", `${pw}px`);
    // 막대 폭이 모자라면(패널을 연 좁은 창) 작은 도구의 이름을 숨기고 툴팁만
    if (dockW < 860) body.dataset.dockCompact = "1"; else delete body.dataset.dockCompact;
  } else {
    lay = H > W ? "portrait" : "overlay";
    if (lay === "portrait") {
      top = sat;
      ah = H - sat - (bar.hidden ? 0 : bar.offsetHeight) - 8;
    }
  }
  if (body.dataset.layout !== lay) { body.dataset.layout = lay; if (lay !== "overlay" && lay !== "dock-over") closeBar(); }
  const fullH = Math.max(0, Math.min(ah, aw / ar)), portrait = lay === "portrait", strip = stripRatio(imeInfo);
  rect = { left: (aw - fullH * ar) / 2, top: portrait ? top : (ah - fullH) / 2, width: fullH * ar, height: fullH };
  if (mode === "phone" && kbH > 0) rect = aboveKeyboard(rect, portrait, H - kbH, strip);
  const { left, top: y, width: w, height: h } = rect;
  for (const { style: st } of [canvas, hqCanvas]) { st.left = `${left}px`; st.top = `${y}px`; st.width = `${w}px`; st.height = `${h}px`; }
  hqSync();
  const root = document.documentElement.style;
  root.setProperty("--vx", `${Math.round(left + 10)}px`);
  root.setProperty("--vy", `${Math.round(y + 10)}px`);
  root.setProperty("--vw", `${Math.round(w)}px`);
  root.setProperty("--vr", `${Math.round(left + w)}px`);
  root.setProperty("--aw", `${Math.round(dockW)}px`);
  root.setProperty("--pill-y", lay === "portrait" ? `${Math.round(y + h + 12)}px` : `${Math.round(Math.max(y, sat) + 12)}px`);
  root.setProperty("--pill-x", `${Math.round(left + w / 2)}px`);
  // "키보드 열기" 단추: 세로는 아래 막대 위, 가로는 앱 입력창(입력기 띠 바로 위)을 가리지 않게 그 위
  root.setProperty("--kbo-bottom", `${portrait ? (bar.hidden ? 20 : bar.offsetHeight + 16) : Math.max(20, Math.round(H - (y + strip * h) + 64))}px`);
}
addEventListener("resize", layout);

// ── 선명하게 키우기(PC 만, 기본 켬): 영상 칸의 창 픽셀 크기를 워커에 알린다. 켤지는 워커가 영상 크기와 견주어 정한다(hq.ts) ──
function hqPref(): boolean { return store.get("hq") !== "0"; }
let hqLast = "";
function hqSync(): void {
  const d = devicePixelRatio || 1, pc = mode === "pc", want = pc && hqPref();
  const m = { t: "hq" as const, want, why: want ? "" : pc ? "setting" : "phone", w: Math.round(rect.width * d), h: Math.round(rect.height * d) };
  const k = `${m.why}${m.w}x${m.h}`;
  if (worker && k !== hqLast) { hqLast = k; worker.postMessage(m satisfies ToWorker); }
}

// ── 가로·좁은 창: 숨은 막대 ──
let barHide: ReturnType<typeof setTimeout> | undefined;
function openBar(via: string): void {
  if (body.dataset.layout !== "overlay" && body.dataset.layout !== "dock-over") return;
  if (body.dataset.bar !== "open") log("Ui", `bar_open via=${via}`);
  body.dataset.bar = "open";
  armBarHide();
}
function armBarHide(): void {
  clearTimeout(barHide);
  // 막대 안에 초점이 있으면(키보드로 고르는 중) 숨기지 않는다
  barHide = setTimeout(() => { if (bar.contains(document.activeElement)) armBarHide(); else closeBar(); }, mode === "pc" ? 2500 : 4000);
}
function closeBar(): void {
  clearTimeout(barHide);
  delete body.dataset.bar;
}

// ── 입력: 터치·마우스·휠 → scrcpy 조작 틀 ──
function sendCtrl(msg: Uint8Array): void {
  if (ctrl?.readyState === WebSocket.OPEN && sess) ctrl.send(encodeFrame(T.CTRL, msg));
}
const toVideoXY = (cx: number, cy: number): [number, number] => mapToVideo(rect, vw, vh, cx, cy);

const EDGE_PX = 16;
const active = new Map<number, bigint>();
// 세 손가락 두 번 탭(폰, 앱 TouchRouter 와 같은 규칙): 셋째가 닿으면 앞서 보낸 손가락을 CANCEL·UP 으로 거두고, 다 뗄 때까지 보내지 않는다.
// 한 탭 = 첫 손가락부터 마지막을 뗄 때까지 500ms 이하, 24px 넘게 안 움직임. 둘째 탭을 앞 탭 뒤 700ms 안에 떼면 막대를 연다.
const TRIPLE_TAP_MAX_MS = 500, TRIPLE_GAP_MS = 700, TRIPLE_SLOP_PX = 24;
let triple: { start: number; moved: boolean; down: Map<number, [number, number]>; heldN: number; cancelledN: number; spreadMs: number } | null = null;
let lastTripleTap = 0;
// 터치 시작 붙잡기(앱 TouchHold 와 같은 상태 기계·같은 60ms): 폰 모습의 손가락 터치만. 셋째가 60ms 안에 오면 Redroid 에 아무것도 가지 않는다.
// 마우스·펜·PC 모습은 붙잡지 않는다(지연 0).
const HOLD_MS = 60;
/** 붙잡기 타이머. Chrome 은 터치가 시작되면 타이머(setTimeout·scheduler.postTask)를 미룬다 — 폰 모습에서 60ms 가 101~102ms 로 늘었다.
 *  그림 틀(rAF)은 제때 돌아 그것으로 잰다(60~76ms, 틀 단위). setTimeout 은 rAF 가 멈출 때(숨은 탭)의 받침이고, 먼저 온 쪽 한 번만. */
function holdLater(d: number, run: () => void): void {
  const due = performance.now() + d;
  let done = false;
  const fire = (): void => { if (!done) { done = true; run(); } };
  const tick = (): void => { if (done) return; if (performance.now() >= due) fire(); else requestAnimationFrame(tick); };
  requestAnimationFrame(tick);
  setTimeout(fire, d);
}
type HoldP = { pid: bigint; x: number; y: number; p: number };
const hold = new TouchHold<HoldP>(HOLD_MS, (ev) => { const q = ev.payload!; sendCtrl(touchMessage(ev.action, q.pid, q.x, q.y, vw, vh, q.p)); },
  holdLater);
const holdOn = (e: PointerEvent): boolean => tripleMenu && e.pointerType === "touch" && mode === "phone";
// "세 손가락 메뉴" 설정(앱과 같은 이름·설명·로그, 기본 켬): 끄면 붙잡지 않고(지연 0) 세 손가락 탭도 그대로 Redroid 로 간다.
// 메뉴는 그래도 열 수 있다: 세로는 아래 막대가 늘 보이고, 가로는 오른쪽 가장자리를 밀면 막대가 나온다(설명 끝부분만 앱과 다르다). 바꾸면 세션 그대로 바로 적용.
let tripleMenu = store.get("triple_menu") !== "0";
function renderTripleMenu(): void {
  $<HTMLInputElement>("triple-menu").checked = tripleMenu;
}
function setTripleMenu(on: boolean): void {
  if (on === tripleMenu) return;
  tripleMenu = on;
  store.set("triple_menu", on ? "1" : "0");
  if (!on) { triple = null; lastTripleTap = 0; } // 다음 터치부터 바로(지금 붙잡은 것은 제 시간에 나간다)
  renderTripleMenu();
  log("Config", `triple_menu_changed to=${on ? "on" : "off"} where=sheet`); // 앱과 같은 꼴
}
const holdEv = (action: number, e: PointerEvent, pid: bigint, p: number): TouchEv<HoldP> => {
  const [x, y] = toVideoXY(e.clientX, e.clientY);
  return { action, id: e.pointerId, atMs: e.timeStamp, payload: { pid, x, y, p } };
};
/** 세 손가락 결과(앱 TouchRouter.tripleResult 와 같다). */
function tripleResult(cancelled: boolean, moved: boolean, tapMs: number, gapMs: number): string {
  if (cancelled || moved) return "ignored";
  if (tapMs > TRIPLE_TAP_MAX_MS) return "timeout";
  if (gapMs < 0) return "first";
  return gapMs <= TRIPLE_GAP_MS ? "menu" : "timeout";
}
const touchDown = new Map<number, [number, number, number]>(); // 손가락마다 [x, y, 닿은 시각]
let edgeStart: { id: number; x: number } | null = null;

function onDown(e: PointerEvent): void {
  if (screen !== "view" || !vw) return;
  if (mode === "phone" && !sheet.hidden) { closeSheet(); return; } // 폰: 시트 밖을 누르면 닫기만(앱으로 보내지 않는다)
  if (body.dataset.bar === "open" && mode === "phone") { closeBar(); return; } // 막대 밖을 누르면 닫기만
  // 영상을 누르면 키보드가 Redroid 로 간다. 첫 focus 는 동기로 11~43ms 걸려 DOWN 을 늦췄다: 보낸 뒤에(이 처리 끝) 옮긴다.
  if (mode === "pc") queueMicrotask(() => kbd?.focus());
  if (body.dataset.layout === "overlay" && e.clientX > innerWidth - EDGE_PX) { edgeStart = { id: e.pointerId, x: e.clientX }; return; }
  if (e.pointerType === "touch" && mode === "phone") {
    touchDown.set(e.pointerId, [e.clientX, e.clientY, performance.now()]);
    if (triple) { triple.down.set(e.pointerId, [e.clientX, e.clientY]); return; }
    if (tripleMenu && touchDown.size >= 3) { startTriple(e); return; }
  }
  let id: bigint;
  let ab = 0, bt = 0;
  if (e.pointerType === "mouse") {
    if (e.button === 2) { pressBack(); e.preventDefault(); return; }
    if (e.button === 1) { pressKey(3); e.preventDefault(); return; }
    if (e.button !== 0) return;
    id = POINTER_MOUSE; ab = bt = BUTTON_PRIMARY;
  } else {
    id = BigInt(e.pointerId);
  }
  active.set(e.pointerId, id);
  canvas.setPointerCapture(e.pointerId);
  if (holdOn(e)) {
    const ev = holdEv(ACTION_DOWN, e, id, 1);
    if (touchDown.size === 1) hold.down(ev); else hold.event(ev);
    return;
  }
  const [x, y] = toVideoXY(e.clientX, e.clientY);
  sendCtrl(touchMessage(ACTION_DOWN, id, x, y, vw, vh, 1, ab, bt));
}

/** 셋째 손가락. 붙잡는 중이면(HOLD_MS 안) 모은 것을 버린다 — Redroid 에 아무것도 가지 않았다(held_n).
 *  붙잡기가 끝난 뒤면 보낸 손가락을 거둔다(UP 만 보내면 앱에는 탭이 되니 CANCEL 먼저, 서버 상태를 비우려 UP 도, cancelled_n). */
function startTriple(e: PointerEvent): void {
  const first = Math.min(...[...touchDown.values()].map((v) => v[2]));
  const holding = hold.isHolding;
  const heldN = hold.discard();
  let cancelledN = 0;
  if (!holding) {
    const sent = [...active.entries()];
    sent.forEach(([pid, id], i) => {
      const p = touchDown.get(pid);
      const [x, y] = p ? toVideoXY(p[0], p[1]) : [0, 0];
      if (i === 0) sendCtrl(touchMessage(3, id, x, y, vw, vh, 0)); // ACTION_CANCEL
      sendCtrl(touchMessage(ACTION_UP, id, x, y, vw, vh, 0));
    });
    cancelledN = sent.length;
  }
  active.clear();
  triple = { start: first, moved: false, down: new Map([...touchDown].map(([k, v]) => [k, [v[0], v[1]] as [number, number]])),
    heldN, cancelledN, spreadMs: Math.round(e.timeStamp - first) };
}

function onMove(e: PointerEvent): void {
  if (triple) {
    const d = triple.down.get(e.pointerId);
    if (d && Math.hypot(e.clientX - d[0], e.clientY - d[1]) > TRIPLE_SLOP_PX) triple.moved = true;
    return;
  }
  if (edgeStart && e.pointerId === edgeStart.id) {
    if (edgeStart.x - e.clientX > 24) { edgeStart = null; openBar("edge"); }
    return;
  }
  const id = active.get(e.pointerId);
  if (id === undefined) return;
  if (holdOn(e)) { hold.event(holdEv(ACTION_MOVE, e, id, 1)); return; }
  const [x, y] = toVideoXY(e.clientX, e.clientY);
  const mouse = id === POINTER_MOUSE;
  sendCtrl(touchMessage(ACTION_MOVE, id, x, y, vw, vh, 1, 0, mouse ? BUTTON_PRIMARY : 0));
}

function onUp(e: PointerEvent): void {
  touchDown.delete(e.pointerId);
  if (triple) {
    triple.down.delete(e.pointerId);
    if (touchDown.size > 0) return;
    const now = performance.now();
    const tap = e.type === "pointerup" && !triple.moved && now - triple.start <= TRIPLE_TAP_MAX_MS;
    // 결과 한 줄(앱 `Gesture triple` 과 같은 칸, 좌표 없음): Redroid 에 닿은 손가락을 거뒀는지(cancelled_n)·붙잡아 버렸는지(held_n)·셋째까지 걸린 시간(spread_ms)
    const ms = Math.round(now - triple.start), gap = lastTripleTap ? Math.round(now - lastTripleTap) : -1;
    log("Gesture", `triple taps=${lastTripleTap ? 2 : 1} ms=${ms} moved=${triple.moved ? 1 : 0} cancelled_n=${triple.cancelledN} held_n=${triple.heldN}` +
      ` spread_ms=${triple.spreadMs} result=${tripleResult(e.type === "pointercancel", triple.moved, ms, gap)} gap_ms=${gap >= 0 ? gap : "-"}`);
    triple = null;
    if (!tap) { lastTripleTap = 0; return; }
    if (lastTripleTap && now - lastTripleTap <= TRIPLE_GAP_MS) {
      lastTripleTap = 0;
      if (body.dataset.layout === "overlay") openBar("three_finger");
      navigator.vibrate?.(20);
    } else {
      lastTripleTap = now;
    }
    return;
  }
  if (edgeStart && e.pointerId === edgeStart.id) { edgeStart = null; return; }
  const id = active.get(e.pointerId);
  if (id === undefined) return;
  active.delete(e.pointerId);
  if (holdOn(e)) { hold.event(holdEv(ACTION_UP, e, id, 0), touchDown.size === 0); return; }
  const [x, y] = toVideoXY(e.clientX, e.clientY);
  const mouse = id === POINTER_MOUSE;
  sendCtrl(touchMessage(ACTION_UP, id, x, y, vw, vh, 0, mouse ? BUTTON_PRIMARY : 0, 0));
}

canvas.addEventListener("pointerdown", onDown);
if ("onpointerrawupdate" in window) canvas.addEventListener("pointerrawupdate", onMove as EventListener, { passive: true });
else canvas.addEventListener("pointermove", onMove, { passive: true });
canvas.addEventListener("pointerup", onUp);
canvas.addEventListener("pointercancel", onUp);
canvas.addEventListener("contextmenu", (e) => e.preventDefault());
canvas.addEventListener("auxclick", (e) => e.preventDefault());
canvas.addEventListener("wheel", (e) => {
  e.preventDefault();
  if (screen !== "view" || !vw) return;
  const k = e.deltaMode === 1 ? 1 / 3 : e.deltaMode === 2 ? 1 : 1 / 100;
  const [x, y] = toVideoXY(e.clientX, e.clientY);
  sendCtrl(scrollMessage(x, y, vw, vh, -e.deltaX * k, -e.deltaY * k));
}, { passive: false });

function pressBack(): void { sendCtrl(backMessage(0)); sendCtrl(backMessage(1)); }
function pressKey(code: number): void { sendCtrl(keyMessage(0, code)); sendCtrl(keyMessage(1, code)); }

// ── 막대·버튼 ──
bar.addEventListener("click", (e) => {
  const b = (e.target as Element).closest<HTMLButtonElement>("button[data-act]");
  if (!b) return;
  if (body.dataset.bar === "open") armBarHide();
  switch (b.dataset.act) {
    case "back": pressBack(); break;
    case "home": pressKey(3); break;
    case "recent": pressKey(187); break;
    case "stats": cycleInfo(); break;
    case "sound": setSound(!soundOn()); break;
    case "settings": toggleSheet(); break;
    case "full": toggleFull(); break;
    case "quit": onQuit(); return;
  }
  if (b !== quit) disarmQuit();
});
bar.addEventListener("keydown", (e) => {
  // 막대는 화살표로 옮겨 다닌다(role=toolbar)
  if (!["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown"].includes(e.key)) return;
  const all = [...bar.querySelectorAll<HTMLButtonElement>("button")];
  const i = all.indexOf(document.activeElement as HTMLButtonElement);
  if (i < 0) return;
  const d = e.key === "ArrowLeft" || e.key === "ArrowUp" ? -1 : 1;
  all[(i + d + all.length) % all.length]!.focus();
  e.preventDefault();
});
$("handle").addEventListener("click", () => openBar("handle"));
$("stats").hidden = true;
// 막대 툴팁(이름 · 단축키). 위쪽에 띄운다(아래로 띄우면 창 밑에서 잘린다).
for (const [sel, key] of [["sound", "M"], ["stats", "I"], ["settings", ","], ["full", "F"], ["quit", "Q"], ["back", "B"], ["home", "H"], ["recent", "S"]] as const) {
  const b = bar.querySelector<HTMLElement>(`[data-act="${sel}"]`)!;
  const name = sel === "back" || sel === "home" || sel === "recent" ? t(`bar.${sel}`) : b.dataset.tip ?? b.getAttribute("aria-label") ?? "";
  b.dataset.tip = `${name} · ${MOD}${key}${sel === "quit" ? ` ${t("tip.twice")}` : ""}`;
}
function toggleFull(): void {
  if (document.fullscreenElement) void document.exitFullscreen().catch(() => {});
  else enterFullscreen();
}

// ── 키보드: PC 는 영상을 누른 뒤에만, 폰은 앱 입력칸이 열렸을 때만(아래 "폰 화면 키보드"). 단축키 Ctrl+Alt(맥 ⌃⌥)+글자 ──
const kbd: Keyboard | null = new Keyboard($<HTMLTextAreaElement>("kbd"), {
  send: (m) => { if (screen === "view") sendCtrl(m); },
  sid: () => imeInfo.sid,
  // 조합 보이기(설정, 기본 켬 — 저장값이 "0" 일 때만 끔, 앱도 기본 켬): 앱 입력칸에 쓰는 중이고 입력기가 받으면(comp=1, password 칸은 0)
  compose: () => imeTypingNow() && imeInfo.comp && imeInfo.kind !== "password" && store.get("ime_compose") !== "0",
  // 닫힌 직후에 모아 둔 글이 나가는 때까지
  secret: () => imeInfo.kind === "password" || (typingSecret && (imeTyping || performance.now() - typingOffAt < 1500)),
  staleCommit: () => mode === "phone" && !imeTypingNow() && performance.now() - typingOffAt < 1500,
  edit: {
    up: () => remoteIme && screen === "view" && ctrl?.readyState === WebSocket.OPEN && !!sess,
    typing: imeTypingNow,
    send: (payload) => { if (ctrl?.readyState === WebSocket.OPEN && sess) ctrl.send(encodeFrame(T.IME_EDIT, payload)); },
  },
  back: () => { if (screen === "view") pressBack(); },
  shortcut: (act: Shortcut) => runShortcut(act),
  log,
  onFocus: (on) => {
    if (on) body.dataset.kbd = "on"; else delete body.dataset.kbd;
    // 폰: 앱 입력칸이 열려 있는데 초점을 잃으면(막대 단추를 누름 등) 화면 키보드는 떠 있어도 글이 어디로도 가지 않는다. 곧바로 되찾는다.
    if (!on && phoneOn() && imeTypingNow()) setTimeout(phoneKbdRefocus, 0);
    // 처음 한 번은 Esc 가 뒤로라는 것과 빠져나오는 법을 알린다(Esc 로 빠져나오려다 앱에서 뒤로가 눌리지 않게)
    if (on && mode === "pc" && store.get("esc_hint") !== "1") {
      store.set("esc_hint", "1");
      body.dataset.kbdHint = "1";
      setTimeout(() => { delete body.dataset.kbdHint; renderKbdChip(); }, 6000);
    }
    renderKbdChip();
  },
});
/** 키보드 알약: 앱 입력칸에 쓰는 중이면 그것을, 아니면 앱 키. 처음 한 번은 Esc·빠져나오기 안내. */
function renderKbdChip(): void {
  const typing = imeTyping && remoteIme;
  const what = t(typing ? (imeInfo.kind === "password" ? "chip.password" : "chip.field") : "chip.kbd");
  $("kbd-chip-text").textContent = body.dataset.kbdHint ? t("chip.hint", what, `${MOD}K`) : what;
  if (typing) body.dataset.imeTyping = "1"; else delete body.dataset.imeTyping;
}

/** 앱 입력칸에 쓰는 중(PC·폰): 글·편집 키를 모두 입력기 길로 보낸다. */
function imeTypingNow(): boolean { return imeTyping && remoteIme; }

/** IME_INFO 를 받았다: 1·1 이면 곧바로 typing, 아니면 300ms 뒤에(그 사이 다시 1·1 이면 그대로). */
function onImeInfo(info: ImeInfo): void {
  const moved = info.imeTop !== imeInfo.imeTop || info.dispH !== imeInfo.dispH;
  imeInfo = info;
  if (mode === "phone") {
    if (moved) layout(); // 입력기 띠 자리가 늦게 와도 밀어 올리기를 다시 맞춘다
    if (imeTyping) phoneKbdShape(); // 쓰는 중에 다른 칸으로 옮겼다(아이디 → 비밀번호)
  }
  if (imeTyping && info.kind === "password") typingSecret = true;
  const want = info.up && info.focus && info.show;
  if (want) {
    clearTimeout(imeTypingTimer); imeTypingTimer = 0;
    if (!imeTyping) setImeTyping(true);
  } else if (imeTyping && !imeTypingTimer) {
    imeTypingTimer = window.setTimeout(() => {
      imeTypingTimer = 0;
      if (!(imeInfo.up && imeInfo.focus && imeInfo.show)) setImeTyping(false);
    }, info.up ? IME_TYPING_CLOSE_MS : 0);
  }
}

function setImeTyping(on: boolean): void {
  imeTyping = on;
  if (kbd) {
    // 입력칸 하나를 쓰는 동안의 입력 사건 수. 글은 없고, 비밀번호 칸을 거쳤으면 수도 남기지 않는다.
    const s = kbd.takeStats(), now = performance.now();
    if (on) { typingOnAt = now; typingSid = imeInfo.sid; typingSecret = imeInfo.kind === "password"; }
    else {
      typingOffAt = now;
      if (!typingSecret) log("Ime", `${mode}_input sid=${typingSid} ms=${Math.round(now - typingOnAt)} keydown_n=${s.keydown} key229_n=${s.key229} comp_n=${s.compUpdate} compend_n=${s.compEnd}` +
        ` beforeinput_n=${s.beforeinput} input_n=${s.input} sent_n=${s.sent} stale_drop_n=${s.staleDrop} dup_delete_n=${s.dupDelete}` +
        ` active=${activeName()}` + (mode === "phone" ? ` refocus_n=${kbRefocusN} kb_open=${kbOpened ? 1 : 0} kb_h=${kbH}` : ""));
    }
    kbRefocusN = 0;
  }
  // 글은 남기지 않는다: 종류·동작·sid 만(password 도 같음)
  log("Ime", `typing ${on ? "on" : "off"} kind=${imeInfo.kind} action=${imeInfo.action} sid=${imeInfo.sid}`);
  if (on) imeAutoFocus("typing");
  renderKbdChip();
  phoneKbdSync("typing");
}

/** PC: 앱 입력칸이 열려 있으면 숨은 입력칸에 초점(설정 시트를 쓰는 중이거나 창이 뒤에 있으면 빼앗지 않는다). 연결 중에 열렸으면 영상이 뜰 때 한다. */
function imeAutoFocus(why: string): void {
  if (!(imeTypingNow() && mode === "pc" && screen === "view" && kbd && !kbd.focused && sheet.hidden && document.hasFocus())) return;
  kbd.focus();
  log("Ime", `auto_focus why=${why}`);
}

// ── 폰 화면 키보드: 앱 입력칸이 열리면 폰의 키보드를 열고, 닫히면 거둔다 ──
// 숨은 textarea 에 초점을 주면 키보드가 뜨고, 놓으면 내려간다. 안드로이드의 Chromium 은 스스로 초점을 줘도 키보드가 뜬다.
// virtualkeyboardpolicy="manual" + VirtualKeyboard.show() 는 쓰지 않는다: 키보드가 입력 연결 없이 떠서 한글 조합이 되지 않는다.
// VirtualKeyboard API 는 키보드 높이를 받는 데만 쓴다. 그 API 가 없는 브라우저(iOS Safari 등)는 사용자가 누른 때만 키보드를 띄울 수 있어 "키보드 열기" 단추를 보인다.
type VirtualKeyboardApi = EventTarget & { overlaysContent: boolean; boundingRect: DOMRect };
const vk = (navigator as Navigator & { virtualKeyboard?: VirtualKeyboardApi }).virtualKeyboard ?? null;
const KB_WAIT_MS = 700; // 초점을 준 뒤 이만큼 지나도 키보드 높이가 오지 않으면 안 뜬 것으로 본다(여는 움직임이 보통 0.3초 안팎)
const kbdOpen = $<HTMLButtonElement>("kbd-open");
let kbWaitTimer = 0;
let kbOpened = false; // 이 입력칸에서 키보드가 한 번이라도 열렸다
let kbRefocusN = 0;
let typingOnAt = 0, typingOffAt = -1e9, typingSid = 0, typingSecret = false;
const activeName = (): string => { const a = document.activeElement; return a ? a.id || a.tagName.toLowerCase() : "-"; };
const phoneOn = (): boolean => mode === "phone" && screen === "view" && !!sheet.hidden;

/** 모습이 바뀔 때: 폰이면 보초 글자·키보드 겹치기를 켜고, PC 면 되돌린다. */
function phoneKbdMode(): void {
  const phone = mode === "phone";
  kbd?.setPhone(phone);
  // 폰은 영상을 눌러도 초점이 숨은 입력칸에 남게 한다. PC 는 Tab 으로 영상에 올 수 있게 둔다.
  if (phone) canvas.removeAttribute("tabindex"); else canvas.setAttribute("tabindex", "0");
  if (vk) vk.overlaysContent = phone;
  phoneKbdShape();
  if (!phone) setKbH(0, "mode");
  phoneKbdSync("mode");
}

/** 앱 입력칸의 종류·동작에 맞는 키보드 모양. */
function phoneKbdShape(): void {
  const s = mode === "phone" ? kbdShape(imeInfo) : { inputmode: null, enterkeyhint: null, autocomplete: "off" };
  for (const [k, v] of Object.entries(s)) if (v === null) $("kbd").removeAttribute(k); else if ($("kbd").getAttribute(k) !== v) $("kbd").setAttribute(k, v);
}

/** 앱 입력칸·화면·모습·설정 창이 바뀌었다: 폰이면 키보드를 열거나 닫는다. */
function phoneKbdSync(why: string): void {
  clearTimeout(kbWaitTimer);
  if (phoneOn() && imeTypingNow()) {
    phoneKbdShape();
    if (kbH > 0 && kbd?.focused) return; // 이미 열려 있다
    if (!vk) { showKbdButton("no_vk"); return; }
    kbd?.reconnect();
    log("Ime", `phone_kbd show via=focus why=${why} active=${activeName()}`);
    kbWait("no_show");
    return;
  }
  kbdOpen.hidden = true;
  if (!imeTypingNow()) kbOpened = false;
  if (mode === "phone" && kbd?.focused) { kbd.blur(); log("Ime", `phone_kbd hide why=${why}`); }
}

/** 키보드가 정말 떴는지 잠깐 뒤에 본다. 아니면(또는 브라우저가 높이를 알려 주지 않으면) 다시 열 수 있게 단추를 보인다. */
function kbWait(why: string): void {
  clearTimeout(kbWaitTimer);
  kbWaitTimer = window.setTimeout(() => { if (kbH === 0 && phoneOn() && imeTypingNow()) showKbdButton(why); }, KB_WAIT_MS);
}

function phoneKbdRefocus(): void {
  // 단추로 여는 브라우저는 스스로 초점을 줘도 키보드가 뜨지 않는다: 키보드가 내려가면 단추가 다시 나온다
  if (!vk || !phoneOn() || !imeTypingNow() || !kbd || kbd.focused) return;
  kbRefocusN++;
  log("Ime", `phone_kbd refocus from=${activeName()} n=${kbRefocusN}`);
  kbd.focus();
}

function showKbdButton(why: string): void {
  if (!kbdOpen.hidden) return;
  kbdOpen.hidden = false;
  log("Ime", `phone_kbd button why=${why} win_h=${innerHeight} vv_h=${Math.round(visualViewport?.height ?? -1)} active=${activeName()}`);
}

// 누르는 그 처리 안에서 초점을 준다: iOS 는 이때만 키보드를 띄운다
kbdOpen.addEventListener("click", () => {
  kbdOpen.hidden = true;
  kbd?.reconnect();
  log("Ime", `phone_kbd show via=button active=${activeName()}`);
  kbWait("no_show");
});

function setKbH(h: number, via: string): void {
  h = Math.max(0, Math.round(h));
  if (Math.abs(h - kbH) < 2) return;
  const was = kbH;
  kbH = h;
  if (h > 0) { kbdOpen.hidden = true; kbOpened = true; }
  if ((was === 0) !== (h === 0)) log("Ime", `phone_kbd ${h > 0 ? "open" : "closed"} h=${h} via=${via}`);
  layout();
  // 사용자가 키보드를 내렸는데 앱 입력칸은 아직 열려 있다: 다시 열 수 있게 단추
  if (h === 0 && kbOpened && phoneOn() && imeTypingNow()) showKbdButton("closed_by_user");
}
// 키보드 높이: Chromium 은 geometrychange(overlaysContent), 그 밖은 visualViewport 가 줄어든 만큼
vk?.addEventListener("geometrychange", () => { if (mode === "phone") setKbH(vk.boundingRect.height, "vk"); });
visualViewport?.addEventListener("resize", () => { if (mode === "phone" && !vk) setKbH(innerHeight - visualViewport!.height - visualViewport!.offsetTop, "vv"); });
// iOS 는 키보드가 열리면 페이지를 밀어 올려 고정된 화면이 어긋난다: 늘 맨 위로
visualViewport?.addEventListener("scroll", () => { if (mode === "phone" && kbH > 0 && (scrollX || scrollY)) scrollTo(0, 0); });

function runShortcut(act: Shortcut): void {
  log("Ui", `shortcut ${act}`);
  switch (act) {
    case "back": pressBack(); break;
    case "home": pressKey(3); break;
    case "recent": pressKey(187); break;
    case "sound": setSound(!soundOn()); break;
    case "info": cycleInfo(); break;
    case "full": toggleFull(); break;
    case "settings": toggleSheet(); break;
    case "quit": onQuit(); break;
    case "focus": toggleFocus(); break;
  }
}
/** 영상(키보드 입력) ↔ 막대 초점. F6 은 Windows Chrome·Edge 가 먼저 가져가 쓰지 않는다(공식 단축키 목록 대조). */
function toggleFocus(): void {
  if (kbd?.focused) { openBar("key"); bar.querySelector<HTMLButtonElement>("button")?.focus(); }
  else if (mode === "pc") kbd?.focus();
}
canvas.addEventListener("focus", () => { if (mode === "pc") kbd?.focus(); });
// 막대·패널에 초점이 있을 때도 Ctrl+Alt+K 로 영상으로 돌아간다(영상 안에서는 키보드가 먼저 처리하고 막는다)
window.addEventListener("keydown", (e) => {
  if (e.defaultPrevented || screen !== "view" || !e.ctrlKey || !e.altKey || e.metaKey || e.code !== "KeyK" || e.getModifierState("AltGraph")) return;
  e.preventDefault();
  toggleFocus();
});
// PC 겹침 막대: 마우스가 아래로 오면 나온다
window.addEventListener("mousemove", (e) => {
  if (body.dataset.layout === "dock-over" && screen === "view" && e.clientY > innerHeight - 110) openBar("mouse");
}, { passive: true });
bar.addEventListener("focusin", () => { if (body.dataset.layout === "dock-over") openBar("focus"); });

$("connect").addEventListener("click", () => {
  if (!supported) { showError("browser", "no_webcodecs"); return; }
  if (audioWant() !== "off") audioEngine.unlock(); // 소리는 제스처 안에서 연다
  // 사용자 제스처: 폰은 전체 화면, 보는 동안 화면 켜짐 유지
  if (isPhone() && !document.fullscreenElement) enterFullscreen();
  void navigator.wakeLock?.request("screen").then((l) => { wakeLock = l; }, () => {});
  everViewed = false; lostAt = 0; retryN = 0; reasonNote = ""; own = NONE;
  connect();
});
$("err-act").addEventListener("click", () => {
  if ($("err-act").dataset.kind === "browser") { setScreen("start"); return; }
  if (audioWant() !== "off") audioEngine.unlock();
  everViewed = false; lostAt = 0; retryN = 0; reasonNote = ""; own = NONE;
  connect();
});

// ── 전체 화면·방향 잠금(폰): 영상 방향을 따라간다. 안드로이드 Chrome 은 전체 화면에서만 잠글 수 있고, 실패하면 기기 회전을 따른다 ──
let lockedTo = "", lockingTo = "";
/** 폰 모습(전체 화면·방향 잠금 대상). 에뮬레이터 Chrome 은 마우스라 PC 로 잡힌다: 폰 시험은 ?mode=phone. */
const isPhone = () => mode === "phone";
function enterFullscreen(): void {
  void document.documentElement.requestFullscreen({ navigationUI: "hide" })
    .then(() => lockOrientation(), (e: Error) => log("Screen", `fullscreen fail ${e.name}`));
}
async function lockOrientation(): Promise<void> {
  const o = window.screen.orientation as ScreenOrientation & { lock?: (t: string) => Promise<void> };
  if (!document.fullscreenElement || typeof o?.lock !== "function" || !isPhone()) return;
  const want = vw && vh && vh > vw ? "portrait" : "landscape"; // 모르면 Redroid 기본(가로)
  if (lockedTo === want || lockingTo === want) return;
  lockingTo = want;
  try {
    await o.lock(want);
    lockedTo = want;
    log("Screen", `orientation_lock ${want} ok`);
  } catch (e) {
    log("Screen", `orientation_lock ${want} fail ${(e as Error).name}`);
  } finally {
    lockingTo = "";
  }
}
document.addEventListener("fullscreenchange", () => {
  log("Screen", `fullscreen ${document.fullscreenElement ? "on" : "off"}`);
  if (document.fullscreenElement) { void lockOrientation(); return; }
  if (lockedTo) { lockedTo = ""; try { window.screen.orientation.unlock(); } catch { /* 지원 안 함 */ } }
});

// ── 숨은 탭: 30초 뒤 스스로 끊는다(서버 시청자 자리·대역을 돌려준다). 다시 보이면 바로 다시 붙는다 ──
const HIDDEN_CLOSE_MS = 30_000;
let hiddenTimer: ReturnType<typeof setTimeout> | undefined;
let hiddenClosed = false;
function onHidden(): void {
  clearTimeout(hiddenTimer);
  // 숨으면 남은 줄을 적어 두고 곧바로 올린다(폰 Chrome 은 숨은 뒤 pagehide 없이 얼거나 죽는다).
  // 저장이 먼저: 닫을 때 pagehide 뒤에 visibilitychange 가 오면, 이것이 pagehide 의 저장(끝 줄 포함)을 덮는다 — 그래서 늘 전부를 저장한다.
  saveLogQueue();
  void sendLog();
  if (screen !== "view" && screen !== "reconnect" && screen !== "connecting") return;
  hiddenTimer = setTimeout(() => {
    if (document.visibilityState === "visible") return;
    log("Session", "hidden_disconnect after_s=30");
    sessEnd("hidden");
    void sendLogFinal().finally(() => {
      hiddenClosed = true;
      userClosed = true; // 숨은 동안 다시 잇지 않는다
      clearTimeout(retryTimer);
      closeCtrl();
      worker?.postMessage({ t: "detach" });
      audioEngine.stopSession();
      sess = null;
      reasonNote = t("note.hidden");
      setScreen("reconnect");
    });
  }, HIDDEN_CLOSE_MS);
}
function onVisible(): void {
  clearTimeout(hiddenTimer);
  if (!hiddenClosed) return;
  hiddenClosed = false;
  log("Session", "hidden_resume");
  userClosed = false; lostAt = 0; retryN = 0; reasonNote = ""; own = NONE;
  connect();
}

// ── 다른 탭(같은 접두): 새 탭이 이 화면을 가져가면 옛 탭은 알리고 스스로 다시 붙지 않는다(서로 뺏지 않게) ──
const tabId = Math.random().toString(36).slice(2, 10);
const tabs = typeof BroadcastChannel !== "undefined" ? new BroadcastChannel("rv") : null;
tabs?.addEventListener("message", (ev: MessageEvent<{ t: string; prefix: number; tab: string }>) => {
  const m = ev.data;
  if (m?.t !== "take" || m.tab === tabId || m.prefix !== prefix()) return;
  if (screen === "start" || screen === "error") return;
  log("Session", `taken_by_other_tab tab=${m.tab}`);
  if (sess) sessEnd("other_tab");
  hiddenClosed = false;
  showError("replaced", "other_tab");
});
function announceTake(): void { tabs?.postMessage({ t: "take", prefix: prefix(), tab: tabId }); }

// 폰 Chrome 이 탭을 얼렸다 풀 때(화면 꺼짐·백그라운드)
document.addEventListener("freeze", () => log("Page", "freeze"));
document.addEventListener("resume", () => log("Page", "resume"));
// 숨었다 돌아오면: 끊겨 있으면 바로 다시
document.addEventListener("visibilitychange", () => {
  log("Page", `visibility=${document.visibilityState} screen=${screen}`);
  if (document.visibilityState !== "visible") { onHidden(); return; }
  onVisible();
  audioEngine.resumeIfNeeded();
  if (screen === "reconnect") { clearTimeout(retryTimer); connect(); }
  if (screen === "view" && !wakeLock) void navigator.wakeLock?.request("screen").then((l) => { wakeLock = l; }, () => {});
});

// ── 시작 ──
watchMode(onModeInputChange);
applyMode("start");
audioEngine.setMuted(!soundOn());
bar.querySelector('[data-act="sound"]')!.setAttribute("aria-pressed", String(soundOn()));
if (!AudioEngine.supported()) $("start-note").textContent = t("start.noAudio");
const supported = "VideoDecoder" in self && "OffscreenCanvas" in self && "transferControlToOffscreen" in HTMLCanvasElement.prototype;
try {
  new PerformanceObserver((l) => {
    if (screen !== "view") return;
    for (const en of l.getEntries()) { longN++; longSum += en.duration; if (en.duration > longMax) longMax = en.duration; }
  }).observe({ type: "longtask", buffered: false });
  new PerformanceObserver((l) => {
    for (const en of l.getEntries()) if (en.name === "first-contentful-paint") log("Page", `fcp_ms=${Math.round(en.startTime)}`);
  }).observe({ type: "paint", buffered: true });
} catch { /* 지원 안 함 */ }

body.dataset.screen = "start";
showLast();
layout();
if (!supported) showError("browser", "no_webcodecs");
else void refreshHealth();
log("Page", `start ${clientName()} prefix=${prefix().toString(16).padStart(4, "0")} build=${BUILD} tab=${tabId} epoch_ms=${Date.now()}`);
void logEnv();

// 시험(Playwright)·문제 보기용
(window as unknown as { __rv: unknown }).__rv = {
  log: logLines,
  state: () => ({ screen, vw, vh, rect, layout: body.dataset.layout, mode, modeWhy, step, rttMs, decHw, session: sess?.session ?? 0, kbd: kbd?.focused ?? false,
    volume: volumePct, gain: Math.round(audioEngine.gainNow() * 1000) / 1000 }),
};
