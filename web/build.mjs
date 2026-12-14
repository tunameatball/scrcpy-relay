// 웹 보기 화면 빌드(esbuild). 결과는 ../relay/webui/dist/(중계기가 go:embed 로 낸다):
//   index.html(no-cache) · assets/main-<해시>.js · assets/worker-<해시>.js · assets/worklet-<해시>.js(소리) · assets/style-<해시>.css(immutable).
// 예산: JS 합 gzip 50KB, CSS gzip 6KB — 넘으면 실패한다.
// --tests 면 test/*.test.ts 를 dist-test/ 로.
import { build } from "esbuild";
import { readdirSync, rmSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { gzipSync } from "node:zlib";
import { basename } from "node:path";
import { execSync } from "node:child_process";

const tests = process.argv.includes("--tests");
if (tests) {
  rmSync("dist-test", { recursive: true, force: true });
  const entries = readdirSync("test").filter((f) => f.endsWith(".test.ts")).map((f) => `test/${f}`);
  await build({ entryPoints: entries, outdir: "dist-test", bundle: true, platform: "node", format: "esm", outExtension: { ".js": ".mjs" }, logLevel: "warning" });
  process.exit(0);
}

const out = "../relay/webui/dist";
for (const f of readdirSync(out, { withFileTypes: true })) {
  if (f.name !== ".gitkeep") rmSync(`${out}/${f.name}`, { recursive: true, force: true });
}
mkdirSync(`${out}/assets`, { recursive: true });
const common = { bundle: true, format: "esm", target: ["chrome107", "safari16"], minify: true, sourcemap: false, logLevel: "warning", legalComments: "none", write: false };

const hash = (b) => createHash("sha256").update(b).digest("base64url").slice(0, 10);
// 빌드 표시: <판>+<커밋 7자>.<src 해시 8자>(예: 0.1.0+2ff65ea.a000e960). 판은 저장소 맨 위 VERSION. 커밋은 CI 의 WEB_COMMIT(이미지 빌드 맥락에 .git 이 없다) → 로컬 git → "nogit".
// src 해시는 web/src 의 모든 파일(이름 차례) 내용이라, 커밋을 모르더라도 같은 코드인지 가를 수 있다.
const srcHash = (() => {
  const h = createHash("sha256");
  const walk = (d) => { for (const f of readdirSync(d, { withFileTypes: true }).sort((x, y) => x.name.localeCompare(y.name))) {
    const p = `${d}/${f.name}`; if (f.isDirectory()) walk(p); else { h.update(p); h.update(readFileSync(p)); } } };
  walk("src");
  return h.digest("hex").slice(0, 8);
})();
const commit = (() => {
  if (process.env.WEB_COMMIT) return process.env.WEB_COMMIT.slice(0, 7);
  try { return execSync("git rev-parse --short=7 HEAD", { stdio: ["ignore", "pipe", "ignore"] }).toString().trim(); } catch { return "nogit"; }
})();
const version = readFileSync("../VERSION", "utf8").trim();
if (!/^\d+\.\d+\.\d+([-+].*)?$/.test(version)) throw new Error(`VERSION 이 X.Y.Z 꼴이 아니다: "${version}"`);
const BUILD = `${version}+${commit}.${srcHash}`;
const emit = (name, ext, b) => {
  const f = `assets/${name}-${hash(b)}.${ext}`;
  writeFileSync(`${out}/${f}`, b);
  return f;
};

const w = await build({ ...common, entryPoints: ["src/worker.ts"] });
const workerFile = emit("worker", "js", w.outputFiles[0].contents);
const a = await build({ ...common, entryPoints: ["src/audio/worklet.ts"] });
const workletFile = emit("worklet", "js", a.outputFiles[0].contents);
const m = await build({ ...common, entryPoints: ["src/main.ts"], define: { WORKER_URL: JSON.stringify(`/${workerFile}`), AUDIO_WORKLET_URL: JSON.stringify(`/${workletFile}`), BUILD: JSON.stringify(BUILD) } });
const mainFile = emit("main", "js", m.outputFiles[0].contents);
const c = await build({ ...common, entryPoints: ["src/style.css"], loader: { ".css": "css" } });
const cssFile = emit("style", "css", c.outputFiles[0].contents);
// 아이콘: src/icons 의 원본(scripts/icons.mjs 로 만든 PNG 포함)을 해시 이름으로(immutable)
const icon = (f, ext) => emit(f.replace(/\.[a-z]+$/, ""), ext, readFileSync(`src/icons/${f}`));
const icons = { SVG: icon("favicon.svg", "svg"), "32": icon("favicon-32.png", "png"), "16": icon("favicon-16.png", "png"), "180": icon("apple-touch-icon.png", "png") };
const html = readFileSync("src/index.html", "utf8").replace("%MAIN%", `/${mainFile}`).replace("%CSS%", `/${cssFile}`)
  .replace(/%ICON_(SVG|32|16|180)%/g, (_, k) => `/${icons[k]}`)
  .replace(/\n\s*/g, "\n");
writeFileSync(`${out}/index.html`, html);

const gz = (f) => gzipSync(readFileSync(`${out}/${f}`), { level: 9 }).length;
const js = gz(workerFile) + gz(mainFile) + gz(workletFile), css = gz(cssFile), htmlGz = gz("index.html");
console.log(`web: build=${BUILD} ${basename(mainFile)} ${basename(workerFile)} ${basename(workletFile)} ${basename(cssFile)} — js ${(js / 1024).toFixed(1)}KB css ${(css / 1024).toFixed(1)}KB html ${(htmlGz / 1024).toFixed(1)}KB (gzip)`);
// 50KB: 화면 글 표가 영어·한국어 둘이고(i18n.ts, gzip 약 3.5KB) 다시 맞추기(resync.ts·워커, 약 1KB)가 있다.
if (js > 50 * 1024) { console.error(`JS 예산 넘음: ${js} > 50KB`); process.exit(1); }
if (css > 6 * 1024) { console.error(`CSS 예산 넘음: ${css} > 6KB`); process.exit(1); }
