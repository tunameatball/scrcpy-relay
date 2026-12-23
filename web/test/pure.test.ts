import { test } from "node:test";
import assert from "node:assert/strict";
import { encodeFrame, FrameReader, parseHeader, T } from "../src/proto";
import { hevcCodecString, hevcIsKey } from "../src/hevc";
import { codecString, hasType, NAL_IDR, NAL_SPS, nalTypes } from "../src/avc";
import { fit, toVideo, touchMessage, keyMessage, backMessage, ACTION_DOWN } from "../src/coords";

test("frame round trip and split chunks", () => {
  const f = encodeFrame(T.CTRL, new Uint8Array([1, 2, 3]));
  assert.deepEqual([...f], [0x10, 0, 0, 0, 3, 1, 2, 3]);
  const r = new FrameReader();
  assert.deepEqual(r.push(f.slice(0, 4)), []);
  const got = r.push(new Uint8Array([...f.slice(4), ...encodeFrame(T.PING)]));
  assert.equal(got.length, 2);
  assert.equal(got[0]!.type, T.CTRL); assert.deepEqual([...got[0]!.payload], [1, 2, 3]);
  assert.equal(got[1]!.type, T.PING); assert.equal(got[1]!.payload.length, 0);
});

test("scrcpy header: session and frame", () => {
  const h = new Uint8Array(12); const v = new DataView(h.buffer);
  v.setBigUint64(0, (1n << 63n) | 1536n); v.setUint32(8, 720);
  assert.deepEqual(parseHeader(h), { kind: "session", width: 1536, height: 720 });
  v.setBigUint64(0, (1n << 61n) | 123456n); v.setUint32(8, 50);
  assert.deepEqual(parseHeader(h), { kind: "frame", ptsUs: 123456n, config: false, keyFrame: true, size: 50 });
});

test("annex b: redroid key packet and codec string", () => {
  const pkt = new Uint8Array([0, 0, 0, 1, 0x67, 0x4d, 0x40, 0x1f, 9, 0, 0, 1, 0x68, 3, 0, 0, 1, 0x06, 9, 0, 0, 0, 1, 0x65, 7, 7]);
  assert.deepEqual(nalTypes(pkt), [7, 8, 6, 5]);
  assert.ok(hasType(pkt, NAL_IDR) && hasType(pkt, NAL_SPS));
  assert.equal(codecString(pkt), "avc1.4d401f");
  assert.equal(codecString(new Uint8Array([0, 0, 1, 0x41, 1])), null);
});

test("letterbox mapping", () => {
  // 폰 가로 창 2000x900 에 1536x720 영상: 높이에 맞춰 가로 1920, 좌우 40
  const box = { left: 0, top: 0, width: 2000, height: 900 };
  const r = fit(box, 1536, 720);
  assert.equal(Math.round(r.left), 40); assert.equal(Math.round(r.width), 1920);
  assert.deepEqual(toVideo(box, 1536, 720, 40, 0), [0, 0]);
  assert.deepEqual(toVideo(box, 1536, 720, 1960, 900), [1535, 719]);
  assert.deepEqual(toVideo(box, 1536, 720, 1000, 450), [768, 360]);
  assert.deepEqual(toVideo(box, 1536, 720, 0, 450), [0, 360]); // 레터박스 안은 가장자리로
});

test("control messages are scrcpy bytes", () => {
  const t = touchMessage(ACTION_DOWN, 1n, 10, 20, 1536, 720, 1);
  assert.equal(t.length, 32);
  assert.deepEqual([...t.slice(0, 2)], [2, 0]);
  const v = new DataView(t.buffer);
  assert.equal(v.getBigInt64(2), 1n); assert.equal(v.getInt32(10), 10); assert.equal(v.getInt32(14), 20);
  assert.equal(v.getUint16(18), 1536); assert.equal(v.getUint16(20), 720); assert.equal(v.getUint16(22), 0xffff);
  assert.deepEqual([...keyMessage(0, 3)], [0, 0, 0, 0, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0]);
  assert.deepEqual([...backMessage(1)], [4, 1]);
});

import { decideMode } from "../src/ui/mode";
test("mode: 입력 장치로 판정, 수동·주소가 이긴다", () => {
  const b = { coarse: false, noHover: false, shortSide: 900, pref: "auto" as const, query: null };
  assert.deepEqual(decideMode(b), { mode: "pc", why: "fine_pointer+hover" });
  assert.deepEqual(decideMode({ ...b, coarse: true, noHover: true, shortSide: 412 }), { mode: "phone", why: "coarse+no_hover" });
  assert.deepEqual(decideMode({ ...b, coarse: true, noHover: true, shortSide: 1024 }), { mode: "phone", why: "coarse+no_hover" }); // 태블릿 터치
  assert.deepEqual(decideMode({ ...b, coarse: true, shortSide: 800 }), { mode: "pc", why: "coarse+hover" }); // 펜·터치 노트북
  assert.deepEqual(decideMode({ ...b, coarse: true, shortSide: 400 }), { mode: "phone", why: "coarse+hover+small" });
  assert.deepEqual(decideMode({ ...b, pref: "phone" }), { mode: "phone", why: "manual" });
  assert.deepEqual(decideMode({ ...b, pref: "phone", query: "pc" }), { mode: "pc", why: "query" });
});

test("H.265: 키(IRAP)와 코덱 글 — ffmpeg 시험 무늬(testsrc2)를 libx265 로 만든 첫 패킷의 머리", () => {
  const hex = (h: string) => Uint8Array.from(h.match(/../g)!, (x) => parseInt(x, 16));
  const head = "0000000140010c01ffff016000000300900000030000030078ba024000000001420101016000000300900000030000030078a00280802d165ba4a4c2f0168080000003008000001e0400000001" + "4401c073c189";
  assert.equal(hevcCodecString(hex(head)), "hev1.1.6.L120.90");
  assert.equal(hevcCodecString(hex(head.slice(0, 60))), null);
  assert.equal(hevcIsKey(hex(head)), false);
  for (const [nal, key] of [["2601", true], ["2801", true], ["2a01", true], ["0201", false], ["4e01", false]] as const) assert.equal(hevcIsKey(hex(head + "00000001" + nal + "05")), key, nal);
});
