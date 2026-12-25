package scrcpy

// 영상 인코더 고르기. Redroid 의 인코더는 안드로이드의 기본으로 잡히지 않을 수 있어 이름을 넣어야 하고, 다른 기기에는 그 이름이 없다.
// 그래서 서버를 처음 띄우기 전에 scrcpy-server 에 인코더 목록을 한 번 묻는다: Redroid 것이 있으면 그 이름으로(명령은 0.2.1 과 바이트까지 같다),
// 없으면 이름을 빼서 기기의 기본 인코더를 쓴다. VIDEO_ENCODER 로 이름을 정하면 묻지 않는다.
// 목록을 못 읽었으면: 이 기기의 지난 목록에서 고른 것 → 기기가 Redroid 라고 밝히면(adb 연결 답, 그다음 ro.hardware) Redroid 이름 → 기기의 기본(H.264).

import (
	"cmp"
	"fmt"
	"log"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

const (
	redroidEncoder = "OMX.redroid.h264.encoder"

	// listCommand: cleanup=false 가 꼭 있어야 한다. 없으면 scrcpy-server 가 목록을 찍고 자기 jar 를 지운다.
	listCommand = "CLASSPATH=" + scrcpyJarPath + " app_process / com.genymobile.scrcpy.Server " + scrcpyVersion + " list_encoders=true cleanup=false"
	// listTimeout: 느린 기기에서는 묻는 데만 3초가 넘는다. 목록이 와도 고를 것이 같으면(본 적 있거나 Redroid 라고 밝힌 기기) 이것의 3/8 만 기다려
	// 서버 띄우기에 시간을 준다. 모르는 기기는 1/8 을 남겨 두고 기다린 뒤 그 안에 ro.hardware 를 묻는다.
	listTimeout = 8 * time.Second
	listLate    = time.Minute // 띄우기는 기다리지 않지만 이만큼 더 읽는다. 늦게 온 목록은 다음에 띄울 때 쓴다

	// defaultKeyInterval(초): scrcpy 의 기본은 10초다. 그러면 비트레이트 약 10Mbps 부터 중계기의 GOP 기억(12MB)을 넘고, 늦게 붙은 사람은 다음 키까지 기다려야 한다.
	// 2.5초는 Redroid 의 키 간격(60fps 에 150 프레임)과 같다.
	defaultKeyInterval = 2.5
	minKeyInterval     = 0.5
	maxKeyInterval     = 8 // 기본 비트레이트(8Mbps)로 8MB: GOP 기억 안이다. 25Mbps 면 약 4초부터 넘는다(README)
)

var (
	videoEncoder  string  // VIDEO_ENCODER
	h265Encoder   string  // VIDEO_ENCODER_H265
	h264Only      bool    // VIDEO_CODEC=h264
	keyInterval   float64 // VIDEO_KEY_INTERVAL_S, 0 은 정하지 않음
	encoderNameRe = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}$`)
	encoderLineRe = regexp.MustCompile(`(?m)^\s*--video-codec=(\S+)\s+--video-encoder=(\S+)(?:\s+\((hw|sw|hybrid)\))?`)
	// devVideoCodecOptions: 개발용(DEV_VIDEO_CODEC_OPTIONS). scrcpy video_codec_options 를 통째로 정한다(키 간격 설정보다 앞선다).
	devVideoCodecOptions string
	codecOptionsRe       = regexp.MustCompile(`^[A-Za-z0-9._:=,-]{1,128}$`)
)

// SetVideoEncoder 는 쓸 인코더의 이름(VIDEO_ENCODER). 비면 저절로 고른다. 이름은 글자·숫자·점·밑줄·빼기만.
func SetVideoEncoder(name string) error {
	if name != "" && !encoderNameRe.MatchString(name) {
		return fmt.Errorf("bad encoder name %q", name)
	}
	videoEncoder = name
	return nil
}

// SetH265 는 H.265 설정: [codec] 은 VIDEO_CODEC(빈 글·auto·h264), [encoder] 는 VIDEO_ENCODER_H265(비면 기기의 하드웨어 인코더를 찾는다).
func SetH265(codec, encoder string) error {
	if codec != "" && codec != "auto" && codec != "h264" {
		return fmt.Errorf("bad VIDEO_CODEC %q (auto or h264)", codec)
	}
	if encoder != "" && !encoderNameRe.MatchString(encoder) {
		return fmt.Errorf("bad VIDEO_ENCODER_H265 %q", encoder)
	}
	h264Only, h265Encoder = codec == "h264", encoder
	return nil
}

// SetKeyInterval 은 키프레임 간격(VIDEO_KEY_INTERVAL_S, 초). 비면 Redroid 인코더에는 넣지 않고 다른 인코더에는 defaultKeyInterval.
func SetKeyInterval(s string) error {
	keyInterval = 0
	if s == "" {
		return nil
	}
	v, err := strconv.ParseFloat(s, 64)
	if err != nil || !(v >= minKeyInterval && v <= maxKeyInterval) {
		return fmt.Errorf("bad key interval %q (%g to %d seconds)", s, minKeyInterval, maxKeyInterval)
	}
	keyInterval = v
	return nil
}

// SetDevVideoCodecOptions 는 개발용 video_codec_options. 글자·숫자·. _ : = , - 만.
func SetDevVideoCodecOptions(opts string) error {
	if opts != "" && !codecOptionsRe.MatchString(opts) {
		return fmt.Errorf("bad codec options %q", opts)
	}
	devVideoCodecOptions = opts
	return nil
}

// Encoder 는 서버를 띄울 때 쓸 영상 인코더. Name 이 비면 기기의 기본.
type Encoder struct {
	Name string
	H265 bool
}

func (e Encoder) codecArg() string {
	if e.H265 {
		return "h265"
	}
	return "h264"
}

// KeyInterval 은 명령으로 청하는 키 간격(정하지 않았으면 기본값).
func KeyInterval() time.Duration {
	s := keyInterval
	if s == 0 {
		s = defaultKeyInterval
	}
	return time.Duration(s * float64(time.Second))
}

// KeyIntervalKnown 은 키 간격을 우리가 정해 넣는지. DEV_VIDEO_CODEC_OPTIONS 가 있으면 그 글이 정하므로 모른다.
func KeyIntervalKnown() bool { return devVideoCodecOptions == "" }

// Label 은 로그에 쓰는 이름.
func (e Encoder) Label() string {
	if e.Name == "" {
		return "default"
	}
	return e.Name
}

// CapSupported 는 이 인코더가 video_bit_rate 를 지키는 것으로 보는지. Redroid 의 인코더는 무시한다. 다른 것은 지킨다고 본다(재 보지는 않는다).
func (e Encoder) CapSupported() bool { return e.Name != redroidEncoder }

// BitRateKbps 는 명령에 넣는 비트레이트. 지키지 않는 인코더에는 늘 기본값(명령이 0.2.1 과 바이트까지 같다).
func (e Encoder) BitRateKbps(p proto.ServerParams) int {
	if p.BitRateKbps == 0 || !e.CapSupported() {
		return proto.DefaultBitRateKbps
	}
	return p.BitRateKbps
}

// nameArg·optionsArg 는 명령에 넣을 칸(끝에 빈칸, 넣지 않으면 빈 글).
func (e Encoder) nameArg() string {
	if e.Name == "" {
		return ""
	}
	return "video_encoder=" + e.Name + " "
}

func (e Encoder) optionsArg() string {
	opts := devVideoCodecOptions
	if opts == "" {
		s := keyInterval
		if s == 0 && e.Name != redroidEncoder {
			s = defaultKeyInterval
		}
		if s == 0 {
			return ""
		}
		opts = "i-frame-interval:float=" + strconv.FormatFloat(s, 'f', -1, 64)
	}
	return "video_codec_options=" + opts + " "
}

// EncoderInfo 는 기기가 알려 준 인코더 하나. Kind 는 hw|sw|hybrid(안드로이드 9 이하는 모른다: 빈 글).
type EncoderInfo struct{ Codec, Name, Kind string }

// parseEncoders 는 scrcpy-server 의 `list_encoders=true` 출력에서 영상 인코더만.
func parseEncoders(out string) (list []EncoderInfo) {
	for _, m := range encoderLineRe.FindAllStringSubmatch(out, -1) {
		if encoderNameRe.MatchString(m[2]) {
			list = append(list, EncoderInfo{m[1], m[2], m[3]})
		}
	}
	return list
}

// readList 는 목록 명령의 결과. H.264 인코더가 하나도 없으면 못 읽은 것으로 본다.
func readList(r adb.ShellResult) ([]EncoderInfo, error) {
	list := parseEncoders(r.Stdout)
	for _, e := range list {
		if e.Codec == "h264" {
			return list, nil
		}
	}
	// 기기가 아직 부팅 중이면 빈 목록이 올 수 있다
	return nil, fmt.Errorf("no h264 encoder listed (exit=%d, %d bytes)", r.Exit, len(r.Stdout))
}

// choice 는 목록에서 고른 것.
type choice struct {
	h264  Encoder
	hw265 string // 하드웨어 H.265 인코더(없으면 빈 글)
}

// Encoders 는 고른 인코더의 기억. 한 번에 한 고루틴만 쓴다(hub 는 startMu 안에서).
type Encoders struct {
	ListTimeout time.Duration // 띄우기가 목록을 기다리는 시간(0 이면 listTimeout). 시험이 줄인다

	picked  bool // cur 는 목록을 읽고 고른 것이라 다시 묻지 않는다
	cur     choice
	seen    *choice // 마지막으로 읽은 목록에서 고른 것. 목록을 다시 못 읽으면 이것을 쓴다
	unread  bool    // 이번 띄우기는 목록 없이 골랐다
	badName bool    // 목록 없이 Redroid 이름으로 띄우다 실패했다: 목록을 읽을 때까지 그 이름을 쓰지 않는다
	late    chan []EncoderInfo
}

// Started 는 서버를 띄운 결과. 못 띄웠으면 기기가 바뀌었을 수 있으니 다음에 다시 묻고, 목록 없이 쓴 이름은 되풀이하지 않는다.
func (m *Encoders) Started(ok bool) {
	if !ok {
		m.picked = false
		if m.unread {
			m.seen = nil
			m.badName = m.badName || m.cur.h264.Name == redroidEncoder
		}
	}
	m.unread = false
}

// h265 는 쓸 수 있는 H.265 인코더의 이름(없으면 빈 글). [Encoders.pick] 뒤에 부른다. 소프트웨어 인코더는 느려서 저절로는 쓰지 않는다.
func (m *Encoders) h265() string {
	switch {
	case h264Only:
		return ""
	case h265Encoder != "":
		return h265Encoder
	}
	return m.cur.hw265
}

// pick 은 H.264 로 쓸 인코더. 목록을 못 읽으면 seen, Redroid 라고 밝힌 기기의 Redroid 이름, 기기의 기본 차례로 하고 다음에 다시 묻는다. 늦게라도 온 목록은 다음 pick 이 쓴다:
// 이미 나오는 화면을 끊지 않으려고 떠 있는 서버는 그대로 둔다.
func (m *Encoders) pick(a *adb.Conn) Encoder {
	if videoEncoder != "" {
		return Encoder{Name: videoEncoder}
	}
	if m.picked {
		return m.cur.h264
	}
	select {
	case list := <-m.late:
		return m.use(list, "late", 0)
	default:
	}
	t0, total := time.Now(), cmp.Or(m.ListTimeout, listTimeout)
	known := m.seen != nil || !m.badName && isRedroid(a)
	wait := total * 7 / 8
	if known {
		wait = total * 3 / 8
	}
	late := make(chan []EncoderInfo, 1)
	m.late = late
	r, err := a.ShellV2RunLate(listCommand, wait, listLate, func(r adb.ShellResult) {
		list, err := readList(r)
		log.Printf("encoder list late ms=%d ok=%t use=next_start", time.Since(t0).Milliseconds(), err == nil)
		if err == nil {
			late <- list
		}
	})
	var list []EncoderInfo
	if err == nil {
		list, err = readList(r)
	}
	if err == nil {
		return m.use(list, "list", time.Since(t0))
	}
	hardware := !known && !m.badName && isRedroidHardware(a, total/8)
	select {
	case list := <-late: // 묻는 사이에 왔다
		return m.use(list, "list", time.Since(t0))
	default:
	}
	source := "unread"
	m.cur, m.unread = choice{}, true
	switch {
	case m.seen != nil:
		source, m.cur = "seen", *m.seen
	case !m.badName && isRedroid(a):
		source, m.cur.h264.Name = "product", redroidEncoder
	case hardware:
		source, m.cur.h264.Name = "hardware", redroidEncoder
	}
	log.Printf("encoder pick name=%s source=%s ms=%d err=%q hint=\"set VIDEO_ENCODER to choose one by name\"",
		m.cur.h264.Label(), source, time.Since(t0).Milliseconds(), err.Error())
	return m.cur.h264
}

// isRedroid 는 기기가 연결할 때 스스로 Redroid 라고 밝혔는지(redroid_x86_64 등). 제품 이름을 바꾼 이미지는 isRedroidHardware 가 본다.
func isRedroid(a *adb.Conn) bool {
	return strings.HasPrefix(a.Prop("ro.product.name"), "redroid") || strings.HasPrefix(a.Prop("ro.product.device"), "redroid")
}

// isRedroidHardware 는 ro.hardware 를 묻는다. [timeout] 안에 답이 없으면 false.
func isRedroidHardware(a *adb.Conn, timeout time.Duration) bool {
	r, err := a.ShellV2Run("getprop ro.hardware", timeout)
	return err == nil && strings.TrimSpace(r.Stdout) == "redroid"
}

// use 는 읽은 목록에서 고르고 기억한다.
func (m *Encoders) use(list []EncoderInfo, source string, took time.Duration) Encoder {
	var c choice
	var names, names265 []string
	for _, e := range list {
		if e.Codec == "h265" {
			names265 = append(names265, e.Name+":"+e.Kind)
			if e.Kind == "hw" && c.hw265 == "" {
				c.hw265 = e.Name
			}
		}
		if e.Codec != "h264" {
			continue
		}
		names = append(names, e.Name+":"+e.Kind)
		if e.Name == redroidEncoder {
			c.h264 = Encoder{Name: redroidEncoder}
		}
	}
	if c.h264.Name == redroidEncoder {
		c.hw265 = "" // Redroid 에서는 늘 H.264
	}
	m.picked, m.cur, m.seen, m.badName = true, c, &c, false
	log.Printf("encoder pick name=%s source=%s ms=%d h264=%q h265=%q", c.h264.Label(), source, took.Milliseconds(), strings.Join(names, " "), strings.Join(names265, " "))
	return c.h264
}
