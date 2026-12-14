// 웹 아이콘 PNG 만들기. 원본은 src/icons/favicon.svg — 앱 런처 아이콘(android/app/src/main/res/drawable/ic_launcher_bg.xml #125BD9 +
// ic_launcher_fg.xml)을 런처가 보이는 가운데 72 단위(18~90)로 자르고 모서리를 둥글게 한 것. apple-touch-icon 은 iOS 가 모서리를 깎으므로 네모 그대로.
// 브라우저(Chromium headless)로 그려 PNG 를 src/icons/ 에 둔다. 아이콘이 바뀔 때만 손으로 돌리고 결과 PNG 를 커밋한다(이미지 빌드에는 브라우저가 없다).
//   CHROME=<chrome-headless-shell 경로> node scripts/icons.mjs
import { readFileSync, writeFileSync, mkdtempSync, rmSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { tmpdir } from "node:os";
import { join } from "node:path";

const chrome = process.env.CHROME;
if (!chrome) throw new Error("CHROME=<chrome-headless-shell> 가 필요하다");
const round = readFileSync("src/icons/favicon.svg", "utf8");
const square = round.replace(/ rx="16"/, ""); // apple-touch-icon: iOS 가 깎는다
const tmp = mkdtempSync(join(tmpdir(), "rv-icons-"));
const shot = (svg, n, out, bg) => {
  const html = join(tmp, `i${n}.html`);
  writeFileSync(html, `<!doctype html><style>html,body{margin:0;background:${bg}}img{display:block}</style>` +
    `<img width="${n}" height="${n}" src="data:image/svg+xml;base64,${Buffer.from(svg).toString("base64")}">`);
  execFileSync(chrome, ["--headless", "--disable-gpu", "--hide-scrollbars", "--force-device-scale-factor=1",
    `--window-size=${n},${n}`, "--default-background-color=00000000", `--screenshot=${join(process.cwd(), out)}`, `file://${html}`],
    { stdio: "ignore" });
};
shot(round, 16, "src/icons/favicon-16.png", "transparent");
shot(round, 32, "src/icons/favicon-32.png", "transparent");
shot(square, 180, "src/icons/apple-touch-icon.png", "#125BD9");
rmSync(tmp, { recursive: true, force: true });
console.log("icons: favicon-16.png favicon-32.png apple-touch-icon.png");
