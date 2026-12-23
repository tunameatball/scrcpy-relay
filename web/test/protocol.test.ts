import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { T, SETTINGS, CHANNEL, CODEC, ATTACH_WEB_MEDIA, MAX_FRAME, encodeFrame, wHelloFrame, parseWOk, parseEvent, errReason, attachFrame, pingFrame, parseMedia, FrameReader, type WHello, RESYNC, resyncFrame } from "../src/proto";
import { touchMessage, ACTION_DOWN } from "../src/coords";

// 실행 위치는 web/ (npm test).
const constants = JSON.parse(readFileSync("../protocol/constants.json", "utf8"));
const vectors = JSON.parse(readFileSync("../protocol/web_vectors.json", "utf8"));
const hex = (b: Uint8Array) => Buffer.from(b).toString("hex");
const unhex = (s: string) => new Uint8Array(Buffer.from(s, "hex"));

test("constants match protocol/constants.json", () => {
  for (const k of ["HELLO", "OK", "ERR", "ATTACH", "HEALTH", "HEALTH_OK", "W_HELLO", "W_OK", "CTRL", "PING", "PONG", "STATS", "W_LOG", "EVENT", "LOG_INFO"] as const) {
    assert.equal(T[k], constants.tcp[k], `tcp.${k}`);
  }
  assert.equal(ATTACH_WEB_MEDIA, constants.attach_stream.WEB_MEDIA);
  assert.deepEqual({ ...CHANNEL }, constants.web_channel);
  assert.deepEqual({ ...CODEC }, constants.scrcpy_codec);
  assert.equal(MAX_FRAME, constants.sizes.MAX_FRAME);
  // 다시 맞추기
  assert.equal(RESYNC.T, constants.resync.T_RESYNC);
  assert.equal(RESYNC.HELLO_FLAG, constants.resync.HELLO_FLAG);
  assert.equal(RESYNC.FEATURE, constants.resync.OK_FEATURE);
  assert.equal(RESYNC.WHY_OTHER, constants.resync.WHY_OTHER);
  assert.equal(RESYNC.WHY_UDP_LOSS, constants.resync.WHY_UDP_LOSS);
  assert.equal(RESYNC.WHY_DECODER, constants.resync.WHY_DECODER);
  assert.equal(RESYNC.WHY_REATTACH, constants.resync.WHY_REATTACH);
  assert.equal(RESYNC.CATCHUP_TIMEOUT_MS, constants.resync.CATCHUP_TIMEOUT_MS);
  for (const [k, v] of Object.entries(SETTINGS)) assert.equal(v, constants.settings[k], `settings.${k}`);
  assert.equal(hex(resyncFrame(RESYNC.WHY_REATTACH)), "1f0000000103");
});

test("web vectors: control frames", () => {
  const h = JSON.parse(vectors.w_hello.json) as WHello;
  assert.equal(hex(wHelloFrame(h)), vectors.w_hello.frame);
  const [ok] = new FrameReader().push(unhex(vectors.w_ok.frame));
  assert.equal(ok!.type, T.W_OK);
  assert.deepEqual(parseWOk(ok!.payload), JSON.parse(vectors.w_ok.json));
  assert.equal(hex(wHelloFrame(JSON.parse(vectors.w_hello_settings.json) as WHello)), vectors.w_hello_settings.frame);
  const [oks] = new FrameReader().push(unhex(vectors.w_ok_settings.frame));
  assert.deepEqual(parseWOk(oks!.payload), JSON.parse(vectors.w_ok_settings.json));
  const [ev] = new FrameReader().push(unhex(vectors.event_restart.frame));
  assert.equal(ev!.type, T.EVENT);
  assert.deepEqual(parseEvent(ev!.payload), { event: "restart", why: "capture_reset" });
  const [er] = new FrameReader().push(unhex(vectors.err_replaced.frame));
  assert.equal(errReason(er!.payload), "replaced");
  const c = vectors.ctrl_touch_down;
  assert.equal(hex(encodeFrame(T.CTRL, touchMessage(ACTION_DOWN, BigInt(c.pointer), c.x, c.y, c.w, c.h, 1))), c.frame);
  assert.equal(hex(pingFrame(vectors.ping.t)), vectors.ping.frame);
  assert.equal(hex(encodeFrame(T.W_LOG, unhex(vectors.w_log.payload))), vectors.w_log.frame);
  assert.equal(hex(attachFrame(vectors.attach_media.session, vectors.attach_media.token)), vectors.attach_media.frame);
});

test("web vectors: media messages", () => {
  const s = parseMedia(unhex(vectors.media_session.msg));
  assert.deepEqual(s, { channel: 0, packet: { kind: "session", width: 1536, height: 720 }, data: new Uint8Array(0) });
  const v = parseMedia(unhex(vectors.media_video_key.msg));
  assert.ok(v.channel === 0 && v.packet.kind === "frame");
  assert.equal(v.packet.ptsUs, 123456n); assert.equal(v.packet.keyFrame, true); assert.equal(hex(v.data), vectors.media_video_key.data);
  assert.deepEqual(parseMedia(unhex(vectors.media_audio_codec.msg)), { channel: 2, codec: CODEC.RAW });
  const a = parseMedia(unhex(vectors.media_audio.msg));
  assert.ok(a.channel === 1 && a.packet.kind === "frame");
  assert.equal(a.packet.ptsUs, 21333n); assert.equal(hex(a.data), "01020304");
  assert.throws(() => parseMedia(new Uint8Array([3, 0, 0, 0, 0])));
});

test("IME_STATE 글줄: 차례·모르는 키·빠진 키", async () => {
  const { parseImeState } = await import("../src/proto");
  const e = (s: string) => new TextEncoder().encode(s);
  assert.deepEqual(parseImeState(e("state=on want=on by=app:4fa6 err=-")), { state: "on", want: "on", by: "app:4fa6", err: "-" });
  assert.deepEqual(parseImeState(e("state=unknown want=off by=default err=adb_fail extra=1")), { state: "unknown", want: "off", by: "default", err: "adb_fail" });
  assert.deepEqual(parseImeState(e("want=on state=off")), { state: "off", want: "on", by: "-", err: "-" });
  assert.deepEqual(parseImeState(e("")), { state: "unknown", want: "off", by: "-", err: "-" });
});

test("원격 입력기: IME_EDIT 바이트는 protocol/ime_vectors.json 과 같다", async (t) => {
  const { existsSync } = await import("node:fs");
  if (!existsSync("../protocol/ime_vectors.json")) { t.skip("ime_vectors.json 없음"); return; }
  const { imeText, imeDelete, imeKey, imeAction, IME_OP } = await import("../src/proto");
  const v = JSON.parse(readFileSync("../protocol/ime_vectors.json", "utf8")) as { edits: Record<string, unknown>[] };
  const hex = (b: Uint8Array) => Buffer.from(b).toString("hex");
  assert.ok(v.edits.length >= 9);
  for (const e of v.edits) {
    const sid = (e.sid as number | undefined) ?? 0;
    const b = e.op === "commit" ? imeText(IME_OP.COMMIT, e.text as string, sid) : e.op === "paste" ? imeText(IME_OP.PASTE, e.text as string, sid)
      : e.op === "delete" ? imeDelete(e.before as number, e.after as number, sid) : e.op === "key" ? imeKey(e.keycode as number, e.meta as number, sid)
      : e.op === "action" ? imeAction(sid) : null;
    assert.ok(b, `op ${String(e.op)}`);
    assert.equal(hex(b), e.hex, String(e.name));
  }
});

test("원격 입력기: SELECT_ALL·IME_INFO 읽기", async () => {
  const { imeSelectAll, parseImeInfo } = await import("../src/proto");
  assert.equal(Buffer.from(imeSelectAll()).toString("hex"), "0700000000");
  const e = (s: string) => new TextEncoder().encode(s);
  assert.equal(parseImeInfo(e("ime=up")).up, true);
  assert.equal(parseImeInfo(e("ime=down")).up, false);
  assert.equal(parseImeInfo(e("ime=up focus=1 show=1 kind=text action=done sid=3")).up, true);
  assert.equal(parseImeInfo(e("")).up, false);
});

test("원격 입력기 포커스 알림: IME_INFO 포커스 칸", async () => {
  const { parseImeInfo } = await import("../src/proto");
  const e = (s: string) => new TextEncoder().encode(s);
  assert.deepEqual(parseImeInfo(e("ime=up focus=1 show=1 kind=text action=6 sid=3")), { up: true, focus: true, show: true, kind: "text", action: 6, sid: 3, comp: false, imeTop: 0, dispH: 0 });
  assert.deepEqual(parseImeInfo(e("ime=up focus=1 show=0 kind=password action=6 sid=4 extra=x")), { up: true, focus: true, show: false, kind: "password", action: 6, sid: 4, comp: false, imeTop: 0, dispH: 0 });
  assert.deepEqual(parseImeInfo(e("ime=up")), { up: true, focus: false, show: false, kind: "none", action: 0, sid: 0, comp: false, imeTop: 0, dispH: 0 });
  assert.deepEqual(parseImeInfo(e("ime=down focus=1 show=1")), { up: false, focus: false, show: false, kind: "none", action: 0, sid: 0, comp: false, imeTop: 0, dispH: 0 });
});

test("원격 입력기 조합 보이기: COMPOSE·FINISH 바이트는 ime_vectors.json compose 목록과 같다, IME_INFO comp", async (t) => {
  const { imeCompose, imeFinish, imeHide, parseImeInfo } = await import("../src/proto");
  const e = (s: string) => new TextEncoder().encode(s);
  assert.equal(parseImeInfo(e("ime=up focus=1 show=1 kind=text action=6 sid=3 ime_top=0 disp_h=0 comp=1")).comp, true);
  assert.equal(parseImeInfo(e("ime=up focus=1 show=1 kind=password action=6 sid=3 comp=0")).comp, false);
  assert.equal(parseImeInfo(e("ime=up focus=1 show=1")).comp, false);
  const hex = (b: Uint8Array) => Buffer.from(b).toString("hex");
  assert.equal(hex(imeCompose("한", 3)), "020000000300000003ed959c");
  assert.equal(hex(imeCompose("", 3)), "020000000300000000");
  assert.equal(hex(imeFinish(3)), "0300000003");
  assert.equal(hex(imeHide(3)), "0900000003");
  const { existsSync } = await import("node:fs");
  if (!existsSync("../protocol/ime_vectors.json")) { t.skip("ime_vectors.json 없음"); return; }
  const v = JSON.parse(readFileSync("../protocol/ime_vectors.json", "utf8")) as { compose?: Record<string, unknown>[] };
  for (const c of v.compose ?? []) {
    const b = c.op === "compose" ? imeCompose(c.text as string, c.sid as number) : c.op === "finish" ? imeFinish(c.sid as number)
      : c.op === "hide" ? imeHide(c.sid as number) : null;
    assert.ok(b, `op ${String(c.op)}`);
    assert.equal(hex(b), c.hex, String(c.name));
  }
});
