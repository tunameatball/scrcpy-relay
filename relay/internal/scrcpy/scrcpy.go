// Package scrcpy 는 scrcpy 서버를 adb shell 로 다루는 고정 명령(끝내기, jar 확인·올리기, 띄우기)과 서버 출력 읽기 규칙이다.
// 명령 글은 모두 여기서 만들고, 바뀌는 값은 검사한 scid(16진 8자리)와 허용 목록의 설정값(max_fps·audio_codec·max_size)뿐이다.
// 공유 서버(hub 패키지)가 띄우고 끝낸다.
//
// 왜 끝내나: 조작 소켓이 닫히면 scrcpy 5.0.1 서버는 끝내기를 시작하지만 영상 인코더 스레드를 기한 없이 join 한다. 그 스레드는 EOS
// (Redroid 인코더는 내지 않는다)나 다음 프레임 쓰기 실패로만 끝난다(서버 jar 의 바이트코드로 확인, PROTOCOL.md "Hub").
// 그래서 소켓만 닫아서는 서버가 언제 끝날지 정할 수 없다.
package scrcpy

import (
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"fmt"
	"regexp"
	"strings"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

var scidHexRe = regexp.MustCompile(`^[0-9a-f]{8}$`)

// killTemplate 은 `[s]cid=<scid>` 패턴으로 그 scid 의 프로세스만 끝내고, 끝내기 전 개수와 pkill 의 종료 코드를 찍는다.
// scid 는 늘 8자리라 다른 scid 와 겹칠 수 없고, scid= 인자가 없는 다른 scrcpy 서버(예: ws-scrcpy)는 걸리지 않는다.
// `[s]` 는 이 명령을 실행하는 sh 자신(명령 글에 `[s]cid=` 가 그대로 있다)을 빼려는 것.
const killTemplate = "n=$(pgrep -f '[s]cid=%[1]s' | wc -l); pkill -f '[s]cid=%[1]s'; echo n=$n exit=$?"

// killCommandHex 는 검사한 scid 로만 명령을 만든다.
func killCommandHex(scid string) (string, error) {
	if !scidHexRe.MatchString(scid) {
		return "", fmt.Errorf("bad scid %q", scid)
	}
	return fmt.Sprintf(killTemplate, scid), nil
}

func scidHex(scid uint32) string { return fmt.Sprintf("%08x", scid) }

func killCommand(scid uint32) string {
	c, _ := killCommandHex(scidHex(scid)) // %08x 는 늘 맞다
	return c
}

func killPattern(scid uint32) string { return "[s]cid=" + scidHex(scid) }

var killOut = regexp.MustCompile(`n=\s*(\d+)\s+exit=(\d+)`)

// KillResult: Result 는 ok(끝냄) · none(맞는 프로세스 없음 — 이미 끝났다) · fail(adb 오류·시간 초과·이상한 출력). N 은 끝내기 전 개수(모르면 "-").
type KillResult struct {
	Result, N string
	Err       error
}

// parseKill 은 killTemplate 의 출력을 읽는다: pkill 0 → ok, 1 → none, 그 밖 → fail.
func parseKill(out string) KillResult {
	m := killOut.FindStringSubmatch(out)
	if m == nil {
		return KillResult{"fail", "-", fmt.Errorf("unexpected output %q", strings.TrimSpace(out))}
	}
	switch m[2] {
	case "0":
		return KillResult{"ok", m[1], nil}
	case "1":
		return KillResult{"none", m[1], nil}
	}
	return KillResult{"fail", m[1], fmt.Errorf("pkill exit=%s", m[2])}
}

// 공유 서버는 이 중계기만 띄우므로, 중계기가 막 떴을 때(Hub 에 서버가 없을 때) 남아 있는 같은 접두의 서버는 앞 프로세스가 띄우다 만
// 것이다(SIGTERM 중 띄우기·SIGKILL). 앱·웹 접두는 7fff 를 쓰지 않는다(앱 ScrcpyServer.devicePrefix, 웹 0x7ffe 까지).
// toybox pgrep -f 는 확장 정규식이다(Redroid 에서 확인).
//
// SharedOrphanCommand 는 공유 서버 접두 [prefix](운영 0x7fff, 개발 중계기는 다른 값)의 서버를 모두 끝내는 명령. %04x 라 늘 4자리 16진수다.
func SharedOrphanCommand(prefix uint16) string {
	p := fmt.Sprintf("%04x", prefix)
	return "n=$(pgrep -f '[s]cid=" + p + "[0-9a-f]{4}' | wc -l); pkill -f '[s]cid=" + p + "[0-9a-f]{4}'; echo n=$n exit=$?"
}

// KillSharedOrphans 는 [SharedOrphanCommand](prefix) 를 돌린다.
func KillSharedOrphans(adbAddr string, prefix uint16, timeout time.Duration) KillResult {
	deadline := time.Now().Add(timeout)
	a, err := adb.Dial(adbAddr, timeout)
	if err != nil {
		return KillResult{"fail", "-", err}
	}
	defer a.Close(nil)
	out, err := a.Shell(SharedOrphanCommand(prefix), time.Until(deadline))
	if err != nil {
		return KillResult{"fail", "-", err}
	}
	return parseKill(out)
}

// KillServer 는 adbd([adbAddr])에 새 연결을 짧게 열어 그 scid 의 scrcpy 서버를 끝낸다. 모두 [timeout] 안에.
// 공유 서버의 adb 연결은 이미 닫았거나 깨졌을 수 있어 쓰지 않는다.
func KillServer(adbAddr string, scid uint32, timeout time.Duration) KillResult {
	cmd, err := killCommandHex(scidHex(scid))
	if err != nil {
		return KillResult{"fail", "-", err}
	}
	deadline := time.Now().Add(timeout)
	a, err := adb.Dial(adbAddr, timeout)
	if err != nil {
		return KillResult{"fail", "-", err}
	}
	defer a.Close(nil)
	out, err := a.Shell(cmd, time.Until(deadline))
	if err != nil {
		return KillResult{"fail", "-", err}
	}
	return parseKill(out)
}

// ── 서버 띄우기(공유 서버) ──

// scrcpy-server v5.0.1(Genymobile/scrcpy, Apache-2.0). 저장소에는 없다: scripts/fetch-scrcpy-server.sh 가 공식 릴리스에서 받아 sha256(JarSHA)을 대조한다.
//
//go:embed scrcpy-server-v5.0.1
var scrcpyJar []byte

const (
	scrcpyVersion = "5.0.1"
	JarSHA        = "764eb6f79811d5211fe9df341120882ba9994c7a61b897d7bf3fb662e53bc536"
	// 다른 도구가 올린 scrcpy-server.jar 와 겹치지 않는 이름.
	scrcpyJarPath = "/data/local/tmp/scrcpy-server-v5.jar"

	jarHashCommand = "sha256sum " + scrcpyJarPath + " 2>/dev/null"
)

// startTemplate 은 공유 서버 명령(소리 raw·audio_source=output, 영상 8Mbps, video_codec_options 없음).
// 소리는 늘 raw 로 켜서 audio_bit_rate 는 넣지 않는다. max_size 는 0 이면 넣지 않는다.
const startTemplate = "CLASSPATH=" + scrcpyJarPath + " app_process / com.genymobile.scrcpy.Server " + scrcpyVersion + " " +
	"scid=%s log_level=verbose tunnel_forward=true audio=true audio_codec=raw audio_source=output control=true " +
	"video_encoder=" + redroidEncoder + " video_codec=h264 max_fps=%d video_bit_rate=8000000 %s" +
	"clipboard_autosync=false power_off_on_close=false cleanup=false"

// startCommandHex 는 검사한 scid·설정으로만 명령을 만든다.
func startCommandHex(scid string, p proto.ServerParams) (string, error) {
	if !scidHexRe.MatchString(scid) {
		return "", fmt.Errorf("bad scid %q", scid)
	}
	if err := p.Validate(); err != nil {
		return "", err
	}
	maxSize := ""
	if p.MaxSize != 0 {
		maxSize = fmt.Sprintf("max_size=%d ", p.MaxSize)
	}
	cmd := fmt.Sprintf(startTemplate, scid, p.MaxFps, maxSize)
	if devVideoEncoder != "" {
		cmd = strings.Replace(cmd, "video_encoder="+redroidEncoder+" ", "video_encoder="+devVideoEncoder+" ", 1)
	}
	if devVideoCodecOptions != "" {
		cmd = strings.Replace(cmd, "video_bit_rate=8000000 ", "video_bit_rate=8000000 video_codec_options="+devVideoCodecOptions+" ", 1)
	}
	return cmd, nil
}

const redroidEncoder = "OMX.redroid.h264.encoder"

var (
	devVideoEncoder string
	encoderNameRe   = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}$`)
	// devVideoCodecOptions: 개발용(DEV_VIDEO_CODEC_OPTIONS). 에뮬레이터 인코더는 키 간격이 수십 초라 Redroid(150 프레임 ≈ 2.5초)를
	// 흉내 내려고 `i-frame-interval:float=2.5` 같은 scrcpy video_codec_options 를 넣는다. 빈 글이면 기본 명령 그대로.
	devVideoCodecOptions string
	codecOptionsRe       = regexp.MustCompile(`^[A-Za-z0-9._:=,-]{1,128}$`)
)

// SetDevVideoCodecOptions 는 개발용 video_codec_options. 글자·숫자·. _ : = , - 만.
func SetDevVideoCodecOptions(opts string) error {
	if opts != "" && !codecOptionsRe.MatchString(opts) {
		return fmt.Errorf("bad codec options %q", opts)
	}
	devVideoCodecOptions = opts
	return nil
}

// SetDevVideoEncoder 는 개발용(DEV_VIDEO_ENCODER): 개발 중계기를 에뮬레이터에 붙일 때 Redroid 인코더 대신 쓸 이름
// (예: c2.android.avc.encoder). 빈 글이면 운영 명령 그대로. 이름은 글자·숫자·점·밑줄·빼기만.
func SetDevVideoEncoder(name string) error {
	if name != "" && !encoderNameRe.MatchString(name) {
		return fmt.Errorf("bad encoder name %q", name)
	}
	devVideoEncoder = name
	return nil
}

// EnsureJar 는 Redroid 의 jar 가 이 중계기에 든 것과 같은지(sha256sum) 보고, 다르거나 없으면 sync 로 올린다. 올렸으면 true.
func EnsureJar(a *adb.Conn, timeout time.Duration) (bool, error) {
	if h := sha256.Sum256(scrcpyJar); hex.EncodeToString(h[:]) != JarSHA {
		return false, fmt.Errorf("embedded jar sha256 %x", h)
	}
	r, err := a.ShellV2Run(jarHashCommand, timeout)
	if err != nil {
		return false, fmt.Errorf("jar hash: %w", err)
	}
	if strings.HasPrefix(strings.TrimSpace(r.Stdout), JarSHA) {
		return false, nil
	}
	if err := a.Push(scrcpyJarPath, scrcpyJar, 0o644, timeout); err != nil {
		return false, fmt.Errorf("jar push: %w", err)
	}
	return true, nil
}

// StartResult: Shell 은 서버 프로세스의 shell v2 스트림(출력·종료 코드). Pushed 는 jar 를 올렸는지.
type StartResult struct {
	Shell  *adb.ShellV2
	Pushed bool
}

// StartServer 는 jar 를 맞춘 뒤 [scid]·[p] 로 서버를 띄운다. 서버는 shell 스트림이 살아 있는 동안 돈다(끝내기는 KillServer).
func StartServer(a *adb.Conn, scid uint32, p proto.ServerParams, timeout time.Duration) (StartResult, error) {
	cmd, err := startCommandHex(scidHex(scid), p)
	if err != nil {
		return StartResult{}, err
	}
	pushed, err := EnsureJar(a, timeout)
	if err != nil {
		return StartResult{}, err
	}
	sh, err := a.OpenShellV2(cmd, timeout)
	if err != nil {
		return StartResult{Pushed: pushed}, fmt.Errorf("server shell: %w", err)
	}
	return StartResult{Shell: sh, Pushed: pushed}, nil
}

// IsCaptureResetLine 은 서버가 캡처를 다시 시작하려 할 때(=Redroid 인코더가 EOS 를
// 내지 않아 영상이 멈출 때) 찍는 줄. `DisplayMonitor: A -> B` 는 A 와 B 가 다를 때만 친다(log_level=verbose 에서만 나온다).
func IsCaptureResetLine(line string) bool {
	if strings.Contains(line, "Video capture reset") {
		return true
	}
	at := strings.Index(line, "DisplayMonitor: ")
	if at < 0 {
		return false
	}
	body := line[at+len("DisplayMonitor: "):]
	arrow := strings.Index(body, " -> ")
	if arrow < 0 {
		return false
	}
	return strings.TrimSpace(body[:arrow]) != strings.TrimSpace(body[arrow+4:])
}
