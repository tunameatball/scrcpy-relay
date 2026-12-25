// 화면 글(영어·한국어). 라이브러리 없이 표 두 개와 t(). 기본 영어, 브라우저 언어가 ko 로 시작하면 한국어.
// ?lang=en|ko 가 이긴다(캡처·시험용, 저장하지 않는다). 자리표 {0}·{1} 은 t() 의 인자 차례.
// 로그 줄은 진단용이라 옮기지 않는다(여기에 넣지 않는다).

export type Lang = "en" | "ko";

const en = {
  "title": "scrcpy-relay",
  "a.screen": "scrcpy-relay — Redroid screen",
  "a.kbd": "Redroid keyboard input",
  "a.handle": "Open toolbar",
  "a.bar": "Redroid controls",
  "a.back": "Go back on Redroid",
  "a.home": "Go to the Redroid home screen",
  "a.recent": "Show Redroid recent apps",
  "a.quit": "Disconnect and return to the start screen",
  "a.sheetClose": "Close settings",
  "a.codec": "Audio format",

  "bar.back": "Back",
  "bar.home": "Home",
  "bar.recent": "Recents",
  "bar.sound": "Sound",
  "bar.info": "Stream info",
  "bar.infoShort": "Info",
  "bar.settings": "Settings",
  "bar.full": "Full screen",
  "bar.quitTip": "Disconnect",
  "quit.pc": "Disconnect",
  "quit.phone": "Disconnect",
  "quit.armed": "Press again to disconnect",
  "tip.twice": "twice",

  "sheet.title": "View settings",
  "sheet.fps": "Frame rate",
  "sheet.fps60": "Smooth · 60",
  "sheet.fps30": "Stable · 30",
  "sheet.fpsNote": "If fast motion stutters, try 30.",
  "sheet.rate": "Bit rate (Mbps)",
  "rate.note": "Higher is sharper but uses more data. Auto uses the relay's setting.",
  "rate.now": "Now {0}\u00a0Mbps.",
  "rate.ignored": "The video encoder on the Android device ignores this setting.",
  "rate.old": "Needs relay version 0.3.0 or later.",
  "sheet.vcodec": "Video codec",
  "vcodec.note": "Auto uses H.265 when every viewer can play it. Now {0}.",
  "vcodec.fell": "H.265 can't be used right now, so this is H.264.",
  "vcodec.noEncoder": "H.265 isn't available with this device or relay setting.",
  "vcodec.noDecoder": "This browser can't decode H.265 in hardware.",
  "own.note": "When you watch alone, this device's settings are used. If others are watching, a change applies to them too.",
  "own.follow": "These are the settings chosen on another device.",
  "own.old": "A change applies to everyone else watching too.",
  "sheet.sound": "Sound",
  "sheet.soundOn": "Sound on",
  "sheet.volume": "Volume",
  "codec.raw": "Uncompressed",
  "sheet.codecNote": "Opus uses the least data. If the sound isn't good enough, try Uncompressed.",
  "sheet.info": "Stream info",
  "info.off": "Off",
  "info.summary": "Summary",
  "info.detail": "Detailed",
  "sheet.mode": "Layout",
  "mode.auto": "Auto",
  "mode.phone": "Phone",
  "mode.pc": "PC",
  "sheet.hq": "Sharpen enlarged video",
  "sheet.hqNote": "Makes text and edges crisper when the window is larger than the video. Turns off by itself if your computer can't keep up.",
  "sheet.ime": "On-screen keyboard",
  "sheet.compose": "Show text while composing",
  "sheet.composeNote": "Text shows in the app's input field while you're still typing a Korean syllable or an English word. Turn this off if characters overlap.",
  "sheet.controls": "Controls",
  "sheet.tripleMenu": "Three-finger menu",
  "sheet.tripleMenuNote": "On: double-tap with three fingers to open the menu; touches start up to 0.06 s later. Off: touches go through at once; open the menu by swiping in from the right edge.",
  "sheet.keyboard": "Keyboard",
  "sheet.kbdHelp": "Click the screen once to send your keyboard to Redroid. While typing, Esc is Redroid's Back. To stop, click outside the video or press {0}.",
  "sheet.modHelp": "Shortcuts use {0} plus a key.",
  "sheet.foot": "Changing the frame rate, bit rate, codec or audio format reconnects right away.",

  "start.checking": "Checking the server",
  "start.connect": "Connect",
  "start.note": "Opens the screen and sound together",
  "start.noAudio": "Screen only · this browser can't play sound",
  "err.details": "Details",

  "health.ok": "Server is ready",
  "health.okViewers": "Server is ready · {0} watching",
  "health.adbDown": "The device isn't responding. It may be restarting",
  "health.adbAuth": "Waiting for you to allow the relay on the device",
  "health.adbKey": "The relay can't read its adb key",
  "health.unreachable": "Can't reach the server. Check your network connection (and VPN, if you use one)",

  "step.1": "Checking the server",
  "step.2": "Starting the screen server",
  "step.3": "Waiting for the first frame",
  "step.secs": "{0}s",
  "step.slow": "Taking longer than usual",
  "step.retry": "Retry {0}",

  "event.rotate": "Screen rotated, reloading",
  "event.restart": "Restarting the screen server",

  "note.settingsChanged": "Another viewer changed the settings, reconnecting",
  "note.shutdown": "The relay restarted, reconnecting",
  "note.starting": "The device is slow and still starting, please wait",
  "note.unreachable": "Can't reach the server. Check your network connection (and VPN, if you use one)",
  "note.mySettings": "Settings changed, reconnecting",
  "note.hidden": "Reconnects as soon as you come back to this tab",

  "err.browser.title": "This browser can't open the screen",
  "err.browser.body": "It doesn't support WebCodecs, which draws the video. Open this page in a recent Chrome or use the Android app.",
  "err.replaced.title": "Opened in another tab",
  "err.replaced.body": "Another tab in this browser took over this screen.",
  "err.full.title": "Too many viewers",
  "err.full.body": "Up to three viewers can watch at once. Close another viewer and try again.",
  "err.loop.title": "The screen server keeps stopping",
  "err.loop.body": "Redroid's screen server stopped several times within a minute. Try again in a moment.",
  "err.general.title": "Couldn't connect",
  "err.reconnect": "Reconnect",
  "err.watchHere": "Watch here",
  "err.unreachable": "Can't reach the server. Check your network connection (and VPN, if you use one).",
  "err.badSettings": "The server didn't accept the settings. Please reload the page.",
  "err.adbAuth": "The device hasn't allowed the relay yet. In the USB debugging prompt on the device, tick “Always allow from this computer” and press Allow, then reconnect.",
  "err.adbKey": "The relay couldn't read its adb key. Check the relay log.",
  "err.worker": "The part that draws the screen stopped. Please reload the page.",
  "err.fallback": "Try again. If it keeps happening, open it in the Android app.",
  "err.detail": "Reason: {0} · {1}",

  "pill.paused": "Disconnected for now",
  "pill.reconnecting": "Reconnecting",
  "pill.reloading": "Reloading the screen",
  "pill.stalled": "The screen froze for a moment",

  "row.recv": "Recv",
  "row.net": "Net",
  "row.dec": "Decode",
  "row.link": "Link",
  "row.stall": "Stalls",
  "row.aud": "Audio",
  "row.out": "Output",
  "stat.audioOff": "Audio off",
  "stat.audio": "Audio {0} {1}ms",
  "stat.muted": "Muted",
  "stat.rtt": "RTT {0}ms",
  "stat.recv": "{0} fps · drawn {1}",
  "stat.net": "max {0}ms · RTT {1}ms",
  "stat.dec": "avg {0}ms · p95 {1} · {2}",
  "stat.stalls": "{0} (last 5 min)",
  "stat.aud": "target {0}ms · buf {1}ms · {2}",
  "stat.off": "off",
  "stat.out": "{0}ms (device {1} + ring {2})",

  "why.coarse+no_hover": "touch input",
  "why.coarse+hover+small": "touch, small screen",
  "why.coarse+hover": "pen or touch laptop",
  "why.fine_pointer+hover": "mouse",
  "why.fine_pointer+no_hover": "mouse",
  "why.manual": "chosen by you",
  "why.query": "set in the address",
  "modeNote.auto": "Using the {0} layout (detected: {1}).",
  "modeNote.fixed": "Using the {0} layout ({1}).",

  "ime.waiting": "Getting the current state from Redroid.",
  "ime.offline": "You can change this once connected.",
  "ime.byApp": "Last changed from the phone app.",
  "ime.byWeb": "Last changed from another web viewer.",
  "ime.pending": "Changing it on Redroid.",
  "ime.unknown": "Redroid didn't answer, so the current state is unknown.",
  "ime.failOn": "Redroid couldn't change it, so it's still on. Try again in a moment.",
  "ime.failOff": "Redroid couldn't change it, so it's still off. Try again in a moment.",
  "ime.tipPc": "Keep this off when typing on your keyboard here.",
  "ime.tipPhone": "Usually keep this off.",
  "ime.tipBoth": "Turn it on if text doesn't reach the app's input field.",

  "key.back": "Back",
  "key.home": "Home",
  "key.recent": "Recent apps",
  "key.sound": "Sound on/off",
  "key.info": "Stream info",
  "key.full": "Full screen",
  "key.settings": "Settings",
  "key.quit": "Disconnect (twice)",
  "key.focus": "Focus video ↔ toolbar",
  "key.backExtra": "right-click · Esc",
  "key.homeExtra": "middle-click",

  "kbd.open": "Open keyboard",
  "chip.password": "Typing a Redroid password",
  "chip.field": "Typing in a Redroid text field",
  "chip.kbd": "Keyboard goes to Redroid",
  "chip.hint": "{0} · Esc is Redroid's Back · To stop, click outside the video or press {1}",
};

export type Key = keyof typeof en;

const ko: Record<Key, string> = {
  "title": "scrcpy-relay",
  "a.screen": "scrcpy-relay — Redroid 의 화면",
  "a.kbd": "Redroid 키보드 입력",
  "a.handle": "막대 열기",
  "a.bar": "Redroid 조작",
  "a.back": "Redroid에서 뒤로 가기",
  "a.home": "Redroid 홈 화면으로",
  "a.recent": "Redroid 최근 앱 보기",
  "a.quit": "연결을 끊고 처음 화면으로",
  "a.sheetClose": "설정 닫기",
  "a.codec": "소리 방식",

  "bar.back": "뒤로",
  "bar.home": "홈",
  "bar.recent": "최근 앱",
  "bar.sound": "소리",
  "bar.info": "화면 정보",
  "bar.infoShort": "정보",
  "bar.settings": "설정",
  "bar.full": "전체 화면",
  "bar.quitTip": "연결 끊기",
  "quit.pc": "연결 끊기",
  "quit.phone": "끊기",
  "quit.armed": "한 번 더 누르면 끊어요",
  "tip.twice": "두 번",

  "sheet.title": "보기 설정",
  "sheet.fps": "프레임 수",
  "sheet.fps60": "부드럽게 · 60",
  "sheet.fps30": "안정적으로 · 30",
  "sheet.fpsNote": "빠르게 움직이는 화면이 끊기면 30으로 바꿔 보세요.",
  "sheet.rate": "비트레이트(Mbps)",
  "rate.note": "높을수록 또렷하지만 데이터를 더 써요. 자동은 중계기에 정해 둔 값이에요.",
  "rate.now": "지금은 {0}\u00a0Mbps예요.",
  "rate.ignored": "안드로이드 쪽 영상 인코더가 이 설정을 따르지 않아요.",
  "rate.old": "중계기가 0.3.0 이상이어야 바꿀 수 있어요.",
  "sheet.vcodec": "영상 코덱",
  "vcodec.note": "자동은 모든 화면이 받을 수 있으면 H.265를 써요. 지금은 {0}예요.",
  "vcodec.fell": "지금은 H.265를 쓸 수 없어서 H.264로 보고 있어요.",
  "vcodec.noEncoder": "지금 연결한 기기나 중계기 설정에서는 H.265를 쓸 수 없어요.",
  "vcodec.noDecoder": "이 브라우저는 H.265를 하드웨어로 풀지 못해요.",
  "own.note": "혼자 볼 때는 이 기기의 설정으로 보여요. 함께 볼 때 바꾸면 다른 화면도 같이 바뀌어요.",
  "own.follow": "지금은 다른 기기가 정한 설정을 따르고 있어요.",
  "own.old": "바꾸면 함께 보는 다른 화면도 같이 바뀌어요.",
  "sheet.sound": "소리",
  "sheet.soundOn": "소리 켜기",
  "sheet.volume": "소리 크기",
  "codec.raw": "무압축",
  "sheet.codecNote": "Opus는 데이터를 가장 적게 써요. 음질이 아쉬우면 무압축을 골라 보세요.",
  "sheet.info": "화면 정보",
  "info.off": "끔",
  "info.summary": "요약",
  "info.detail": "자세히",
  "sheet.mode": "화면 모습",
  "mode.auto": "자동",
  "mode.phone": "폰",
  "mode.pc": "PC",
  "sheet.hq": "선명하게 키우기",
  "sheet.hqNote": "창이 영상보다 크면 글자와 테두리를 또렷하게 키워요. 컴퓨터가 버거우면 저절로 꺼져요.",
  "sheet.ime": "화면 키보드 켜기",
  "sheet.compose": "치는 중인 글자 바로 보이기",
  "sheet.composeNote": "한글 받침·영어 단어를 치는 동안에도 앱 입력칸에 보여요. 글자가 겹쳐 보이면 꺼 주세요.",
  "sheet.controls": "조작",
  "sheet.tripleMenu": "세 손가락 메뉴",
  "sheet.tripleMenuNote": "켜면 세 손가락으로 두 번 탭해 메뉴를 열고, 터치 시작이 조금(최대 0.06초) 늦어요. 끄면 터치가 바로 가고 메뉴는 오른쪽 가장자리를 밀어 열어요.",
  "sheet.keyboard": "키보드",
  "sheet.kbdHelp": "화면을 한 번 누르면 키보드 입력이 Redroid로 들어가요. 입력 중에는 Esc가 Redroid의 뒤로예요. 빠져나오려면 영상 밖을 누르거나 {0}를 눌러요.",
  "sheet.modHelp": "단축키는 {0}와 함께 눌러요.",
  "sheet.foot": "프레임 수, 비트레이트, 영상 코덱, 소리 방식을 바꾸면 바로 다시 연결해요.",

  "start.checking": "서버 상태를 보는 중",
  "start.connect": "연결",
  "start.note": "소리와 화면을 함께 열어요",
  "start.noAudio": "화면만 열어요 · 이 브라우저는 소리를 낼 수 없어요",
  "err.details": "자세히",

  "health.ok": "서버가 기다리고 있어요",
  "health.okViewers": "서버가 기다리고 있어요 · {0}곳에서 보는 중",
  "health.adbDown": "기기가 응답하지 않아요. 재시작 중일 수 있어요",
  "health.adbAuth": "기기에서 중계기를 허용해 주세요",
  "health.adbKey": "중계기의 adb 키를 읽지 못했어요",
  "health.unreachable": "서버에 닿지 않아요. 네트워크 연결(VPN을 쓴다면 VPN도)을 봐 주세요",

  "step.1": "서버 확인",
  "step.2": "화면 서버 켜는 중",
  "step.3": "첫 화면 기다리는 중",
  "step.secs": "{0}초",
  "step.slow": "평소보다 오래 걸려요",
  "step.retry": "다시 시도 {0}번째",

  "event.rotate": "화면 방향이 바뀌어 새로 받아요",
  "event.restart": "화면 서버를 다시 켜는 중이에요",

  "note.settingsChanged": "다른 화면이 설정을 바꿔 다시 이어요",
  "note.shutdown": "중계기가 다시 시작해서 다시 이어요",
  "note.starting": "기기가 느려 아직 준비하고 있어요. 잠시 기다려 주세요",
  "note.unreachable": "서버에 닿지 않아요. 네트워크 연결(VPN을 쓴다면 VPN도)을 봐 주세요",
  "note.mySettings": "설정을 바꿔 다시 이어요",
  "note.hidden": "탭을 다시 열면 바로 이어요",

  "err.browser.title": "이 브라우저에서는 열 수 없어요",
  "err.browser.body": "영상을 바로 그리는 기능(WebCodecs)이 없어요. 최신 Chrome으로 열거나 안드로이드 앱을 써 주세요.",
  "err.replaced.title": "다른 탭에서 열었어요",
  "err.replaced.body": "같은 브라우저의 다른 탭이 이 화면을 가져갔어요.",
  "err.full.title": "보는 화면이 가득 찼어요",
  "err.full.body": "한 번에 세 화면까지 볼 수 있어요. 다른 보기 화면을 닫고 다시 해 주세요.",
  "err.loop.title": "화면 서버가 자꾸 멈춰요",
  "err.loop.body": "Redroid 의 화면 서버가 1분 안에 여러 번 꺼졌어요. 잠시 뒤 다시 해 주세요.",
  "err.general.title": "연결하지 못했어요",
  "err.reconnect": "다시 연결",
  "err.watchHere": "여기서 보기",
  "err.unreachable": "서버에 닿지 않아요. 네트워크 연결(VPN을 쓴다면 VPN도)을 봐 주세요.",
  "err.badSettings": "보낸 설정을 서버가 받지 않았어요. 페이지를 새로 고쳐 주세요.",
  "err.adbAuth": "기기가 아직 중계기를 허용하지 않았어요. 기기 화면의 USB 디버깅 창에서 ‘이 컴퓨터에서 항상 허용’을 고르고 허용을 누른 뒤 다시 연결해 주세요.",
  "err.adbKey": "중계기의 adb 키를 읽지 못했어요. 중계기 로그를 확인해 주세요.",
  "err.worker": "화면을 그리는 부분이 멈췄어요. 페이지를 새로 고쳐 주세요.",
  "err.fallback": "다시 해 보고, 계속되면 안드로이드 앱으로 열어 주세요.",
  "err.detail": "까닭: {0} · {1}",

  "pill.paused": "잠시 끊어 두었어요",
  "pill.reconnecting": "다시 연결하고 있어요",
  "pill.reloading": "화면을 다시 받는 중",
  "pill.stalled": "화면이 잠깐 멈췄어요",

  "row.recv": "받기",
  "row.net": "망",
  "row.dec": "디코드",
  "row.link": "전송",
  "row.stall": "멈춤",
  "row.aud": "소리",
  "row.out": "출력",
  "stat.audioOff": "소리 끔",
  "stat.audio": "소리 {0} {1}ms",
  "stat.muted": "소리 꺼 둠",
  "stat.rtt": "왕복 {0}ms",
  "stat.recv": "{0} fps · 그리기 {1}",
  "stat.net": "최대 {0}ms · 왕복 {1}ms",
  "stat.dec": "평균 {0}ms · p95 {1} · {2}",
  "stat.stalls": "{0}회 (최근 5분)",
  "stat.aud": "목표 {0}ms · 버퍼 {1}ms · {2}",
  "stat.off": "꺼짐",
  "stat.out": "{0}ms (장치 {1} + 고리 {2})",

  "why.coarse+no_hover": "손가락 입력",
  "why.coarse+hover+small": "손가락 입력·작은 화면",
  "why.coarse+hover": "펜·터치 노트북",
  "why.fine_pointer+hover": "마우스",
  "why.fine_pointer+no_hover": "마우스",
  "why.manual": "직접 고름",
  "why.query": "주소에서 고름",
  "modeNote.auto": "지금은 {0} 모습이에요({1}로 판단).",
  "modeNote.fixed": "지금은 {0} 모습이에요({1}).",

  "ime.waiting": "Redroid에서 지금 상태를 받는 중이에요.",
  "ime.offline": "연결하면 바꿀 수 있어요.",
  "ime.byApp": "마지막으로 폰 앱에서 바꿨어요.",
  "ime.byWeb": "마지막으로 다른 웹 화면에서 바꿨어요.",
  "ime.pending": "Redroid에 바꾸는 중이에요.",
  "ime.unknown": "Redroid가 답하지 않아 지금 상태를 몰라요.",
  "ime.failOn": "Redroid에서 바꾸지 못해 지금은 켜져 있어요. 잠시 뒤 다시 해 보세요.",
  "ime.failOff": "Redroid에서 바꾸지 못해 지금은 꺼져 있어요. 잠시 뒤 다시 해 보세요.",
  "ime.tipPc": "이 화면에서 키보드로 입력할 때는 꺼 두세요.",
  "ime.tipPhone": "보통은 꺼 두세요.",
  "ime.tipBoth": "앱 입력칸에 글이 들어가지 않으면 켜 보세요.",

  "key.back": "뒤로",
  "key.home": "홈",
  "key.recent": "최근 앱",
  "key.sound": "소리 켜기·끄기",
  "key.info": "화면 정보",
  "key.full": "전체 화면",
  "key.settings": "설정",
  "key.quit": "끊기(두 번)",
  "key.focus": "영상 ↔ 막대 초점",
  "key.backExtra": "오른쪽 클릭 · Esc",
  "key.homeExtra": "가운데 클릭",

  "kbd.open": "키보드 열기",
  "chip.password": "Redroid 비밀번호 입력 중",
  "chip.field": "Redroid 입력칸에 입력 중",
  "chip.kbd": "키보드 입력 중",
  "chip.hint": "{0} · Esc는 Redroid 뒤로예요 · 빠져나오려면 영상 밖을 누르거나 {1}",
};

export const TABLES: Record<Lang, Record<Key, string>> = { en, ko };

/** 언어 고르기: ?lang=en|ko 가 이기고, 아니면 브라우저 언어 목록의 첫 태그(ko 로 시작하면 한국어), 그 밖은 영어. */
export function pickLang(query: string | null, langs: readonly string[]): Lang {
  if (query === "en" || query === "ko") return query;
  const first = langs.find((l) => !!l);
  return first && /^ko(-|$)/i.test(first) ? "ko" : "en"; // 첫 부분 태그가 ko(ko·ko-KR, kok 는 아님)
}

function browserLang(): Lang {
  if (typeof navigator === "undefined" || typeof location === "undefined") return "en";
  const q = new URLSearchParams(location.search).get("lang");
  const langs = navigator.languages?.length ? navigator.languages : [navigator.language];
  return pickLang(q, langs);
}

export const lang: Lang = browserLang();

/** 글 하나. {0}·{1} 은 args 로 바꾼다. */
export function t(key: Key, ...args: (string | number)[]): string {
  return format(TABLES[lang][key], args);
}

export function format(s: string, args: readonly (string | number)[]): string {
  return s.replace(/\{(\d)\}/g, (m, i: string) => (args[Number(i)] !== undefined ? String(args[Number(i)]) : m));
}

/** 자리표에 노드(예: <kbd>)를 넣을 글: replaceChildren 에 그대로. */
export function tNodes(key: Key, ...nodes: (string | Node)[]): (string | Node)[] {
  return TABLES[lang][key].split(/\{(\d)\}/).map((part, i) => (i % 2 ? nodes[Number(part)] ?? "" : part)).filter((x) => x !== "");
}

/** 정적 글(index.html): data-i18n(글)·data-i18n-aria(aria-label)·data-i18n-title(title)·data-i18n-tip(data-tip). 첫 그림 전에 부른다. */
export function applyStatic(root: Document): void {
  root.documentElement.lang = lang;
  root.title = t("title");
  const fill = (attr: string, set: (el: HTMLElement, v: string) => void) => {
    for (const el of root.querySelectorAll<HTMLElement>(`[data-i18n${attr}]`)) set(el, t(el.getAttribute(`data-i18n${attr}`) as Key));
  };
  fill("", (el, v) => { el.textContent = v; });
  fill("-aria", (el, v) => el.setAttribute("aria-label", v));
  fill("-title", (el, v) => { el.title = v; });
  fill("-tip", (el, v) => { el.dataset.tip = v; });
  root.documentElement.classList.remove("i18n-wait");
}
