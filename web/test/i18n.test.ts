import { test } from "node:test";
import assert from "node:assert/strict";
import { pickLang, TABLES, format, lang, t } from "../src/i18n";
import { SHORTCUT_LIST } from "../src/input/keys";

test("i18n: 브라우저 언어가 ko 로 시작하면 한국어, 그 밖은 영어", () => {
  assert.equal(pickLang(null, ["ko-KR", "en-US"]), "ko");
  assert.equal(pickLang(null, ["ko"]), "ko");
  assert.equal(pickLang(null, ["KO-kr"]), "ko");
  assert.equal(pickLang(null, ["en-US", "ko-KR"]), "en"); // 첫 언어가 이긴다
  assert.equal(pickLang(null, ["ja-JP"]), "en");
  assert.equal(pickLang(null, ["kok-IN"]), "en"); // 콘칸어: 첫 부분 태그가 ko 가 아니다
  assert.equal(pickLang(null, []), "en");
  assert.equal(pickLang(null, [""]), "en");
});

test("i18n: ?lang=en|ko 가 브라우저 언어를 이긴다, 그 밖 값은 무시", () => {
  assert.equal(pickLang("en", ["ko-KR"]), "en");
  assert.equal(pickLang("ko", ["en-US"]), "ko");
  assert.equal(pickLang("fr", ["ko-KR"]), "ko");
  assert.equal(pickLang("", ["en-US"]), "en");
});

test("i18n: 두 표의 키가 같고 자리표({0}…) 묶음도 같다, 빈 글 없음", () => {
  const en = Object.keys(TABLES.en).sort(), ko = Object.keys(TABLES.ko).sort();
  assert.deepEqual(ko, en);
  const holes = (s: string) => [...new Set(s.match(/\{\d\}/g) ?? [])].sort().join(",");
  for (const k of en) {
    const e = TABLES.en[k as keyof typeof TABLES.en], kk = TABLES.ko[k as keyof typeof TABLES.ko];
    assert.ok(e.trim() && kk.trim(), `empty ${k}`);
    assert.equal(holes(kk), holes(e), `placeholders differ for ${k}`);
  }
});

test("i18n: 단축키 목록의 이름이 모두 표에 있다, t() 는 노드에서 영어", () => {
  for (const [act] of SHORTCUT_LIST) assert.ok(`key.${act}` in TABLES.en, act);
  assert.equal(lang, "en"); // node 에는 location 이 없어 기본값
  assert.equal(t("health.okViewers", 2), "Server is ready · 2 watching");
  assert.equal(format(TABLES.ko["step.retry"], [3]), "다시 시도 3번째");
  assert.equal(format("{0}/{1}", ["a"]), "a/{1}");
});
