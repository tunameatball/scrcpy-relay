package relay

// 개발용 웹 서버(시험이 아니다): 가짜 Redroid(fakeadb)가 H.264 파일을 60fps 로 되풀이해 보내고, 중계기가 웹 입구로 낸다.
// 실서버 없이 브라우저(Playwright)로 화면·입력을 볼 때 쓴다. 환경변수가 없으면 건너뛴다.
//
//	cd web && npm run build
//	DEV_WEB_H264=/path/test.h264 DEV_WEB_ADDR=127.0.0.1:27280 go test -run TestDevWebServer -timeout 0 ./internal/relay/
//
// H.264 는 접근 단위마다 AUD(NAL 9)가 있어야 한다(ffmpeg -x264-params repeat-headers=1:aud=1, 1536x720 — 가짜 메타 크기).
// 받은 조작 메시지는 `devweb ctrl …` 줄로 찍는다(입력 시험용).
// DEV_WEB_ADB_AUTH=1 이면 기기가 이 중계기를 허용하지 않은 것처럼 한다.
// DEV_WEB_PHONE_ENC=1 이면 비트레이트를 지키는 인코더의 기기(기본은 그것을 무시하는 Redroid).
// DEV_WEB_H265=/path/test.h265 이면 중계기가 H.265 로 띄운 서버는 이것을 보낸다(AUD 가 있어야 한다: x265 aud=1). DEV_WEB_PHONE_ENC=1 과 함께.
// DEV_WEB_STILL_AFTER_S 면 서버가 뜨고 그만큼 뒤에 영상을 그친다(멈춘 화면 시험).
// DEV_WEB_SLOW_S 면 아주 느린 기기: 인코더 목록은 늦고, 띄운 서버는 그만큼(초, 15 아래) 뒤에야 소켓을 연다. DEV_WEB_PHONE_ENC=1 과 함께면 목록도 끝까지 기다린다.
// DEV_WEB_AUDIO=1 이면 소리도 낸다: raw PCM 440Hz(1초마다 0.2초 쉼), 1024 프레임씩 21.33ms 마다. DEV_WEB_AUDIO_JITTER_MS 면
// 그 안에서 고르게 흔들고, DEV_WEB_AUDIO_GAP_EVERY_S·DEV_WEB_AUDIO_GAP_MS 면 그 간격마다 그만큼 몰아 늦춘다(목표·hold 시험).
// 맥 빌드(-tags noaudioenc)는 부호기가 없어 W_OK audio 가 raw 로 내려온다.

import (
	"bytes"
	"encoding/binary"
	"fmt"
	"log"
	"math"
	"math/rand"
	"net"
	"os"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/fakeadb"
)

// splitAUD 는 AUD NAL(머리의 첫 바이트 [head]: H.264 9, H.265 0x46)마다 나눈다.
func splitAUD(b []byte, head byte) [][]byte {
	aud := []byte{0, 0, 0, 1, head}
	var out [][]byte
	for {
		i := bytes.Index(b[1:], aud)
		if i < 0 {
			if len(b) > 0 {
				out = append(out, b)
			}
			return out
		}
		out = append(out, b[:i+1])
		b = b[i+1:]
	}
}

// describeCtrl 는 scrcpy 조작 메시지를 한 줄씩(터치·키·뒤로·휠).
func describeCtrl(b []byte) (string, int) {
	switch b[0] {
	case 2:
		if len(b) < 32 {
			return "", 0
		}
		return fmt.Sprintf("touch action=%d id=%d x=%d y=%d w=%d h=%d p=%d btn=%d/%d", b[1], int64(binary.BigEndian.Uint64(b[2:])),
			int32(binary.BigEndian.Uint32(b[10:])), int32(binary.BigEndian.Uint32(b[14:])), binary.BigEndian.Uint16(b[18:]), binary.BigEndian.Uint16(b[20:]),
			binary.BigEndian.Uint16(b[22:]), binary.BigEndian.Uint32(b[24:]), binary.BigEndian.Uint32(b[28:])), 32
	case 0:
		if len(b) < 14 {
			return "", 0
		}
		return fmt.Sprintf("key action=%d code=%d repeat=%d meta=%#x", b[1], binary.BigEndian.Uint32(b[2:]), binary.BigEndian.Uint32(b[6:]), binary.BigEndian.Uint32(b[10:])), 14
	case 4:
		if len(b) < 2 {
			return "", 0
		}
		return fmt.Sprintf("back action=%d", b[1]), 2
	case 1: // INJECT_TEXT
		if len(b) < 5 {
			return "", 0
		}
		n := int(binary.BigEndian.Uint32(b[1:]))
		if len(b) < 5+n {
			return "", 0
		}
		return fmt.Sprintf("text %q", b[5:5+n]), 5 + n
	case 9: // SET_CLIPBOARD
		if len(b) < 14 {
			return "", 0
		}
		n := int(binary.BigEndian.Uint32(b[10:]))
		if len(b) < 14+n {
			return "", 0
		}
		return fmt.Sprintf("clipboard paste=%d %q", b[9], b[14:14+n]), 14 + n
	case 3:
		if len(b) < 21 {
			return "", 0
		}
		return fmt.Sprintf("scroll x=%d y=%d h=%d v=%d", int32(binary.BigEndian.Uint32(b[1:])), int32(binary.BigEndian.Uint32(b[5:])),
			int16(binary.BigEndian.Uint16(b[13:])), int16(binary.BigEndian.Uint16(b[15:]))), 21
	}
	return fmt.Sprintf("unknown type=%d", b[0]), len(b)
}

func TestDevWebServer(t *testing.T) {
	path, addr := os.Getenv("DEV_WEB_H264"), os.Getenv("DEV_WEB_ADDR")
	if path == "" || addr == "" {
		t.Skip("DEV_WEB_H264·DEV_WEB_ADDR 가 없다")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	aus264, aus265 := splitAUD(raw, 9), [][]byte(nil)
	if p := os.Getenv("DEV_WEB_H265"); p != "" {
		if raw, err = os.ReadFile(p); err != nil {
			t.Fatal(err)
		}
		aus265 = splitAUD(raw, 0x46)
	}
	f := fakeadb.NewRedroid(t)
	if os.Getenv("DEV_WEB_ADB_AUTH") == "1" {
		f.RequireAuth()
	}
	if os.Getenv("DEV_WEB_PHONE_ENC") == "1" {
		f.SetEncoders(fakeadb.PhoneEncoders)
		f.SetProduct("oriole", "Phone", "oriole")
		f.SetHardware("oriole")
	}
	_, all, _ := net.ParseCIDR("127.0.0.0/8")
	_, lan, _ := net.ParseCIDR("10.0.0.0/8")
	host := "http://" + addr
	_, port, _ := net.SplitHostPort(addr)
	origins := []string{WebOrigin, host, "http://localhost:" + port, "http://127.0.0.1:" + port}
	allow := []*net.IPNet{all, lan}
	if os.Getenv("DEV_WEB_ALLOW_ALL") == "1" { // Docker 안(맥 → 컨테이너 출발 주소가 192.168.65.x 등)
		_, any4, _ := net.ParseCIDR("0.0.0.0/0")
		allow = []*net.IPNet{any4}
	}
	cfg := Config{Listen: "127.0.0.1:0", AdbAddr: f.Addr(), Allow: allow, IdleAfter: 15 * time.Second, SharedIdle: 5 * time.Second,
		HTTPListen: addr, WebOrigins: origins, WebFS: os.DirFS("../../webui/dist"),
		// WebTransport: DEV_WEB_WT=127.0.0.1:27283 이면 WebTransport 입구. DEV_WEB_LOSS_PCT 는 보내기 손실(UDP·WT 모두).
		WTListen: os.Getenv("DEV_WEB_WT"), TestLoss: float64(envInt("DEV_WEB_LOSS_PCT")) / 100,
		// DEV_WEB_LOG_UPLOAD=1 이면 웹 로그를 가짜 Redroid 에 올린다(LOG_INFO 답·Clock 줄 시험).
		LogUpload: os.Getenv("DEV_WEB_LOG_UPLOAD") == "1",
		// DEV_WEB_RESYNC=off 면 다시 맞추기를 끈다(중계기 RESYNC=off 와 같다) — 전후 견주기
		ResyncOff: os.Getenv("DEV_WEB_RESYNC") == "off"}
	srv, err := NewServer(cfg)
	if err != nil {
		t.Fatal(err)
	}
	if os.Getenv("DEV_WEB_WT_BLACKHOLE") == "1" && srv.wt != nil {
		// 방화벽(DROP) 흉내: WT 포트에 온 UDP 를 모두 말없이 버린다 → 브라우저는 3초 뒤 /ws/media 로 내려가야 한다.
		srv.wt.conn.ok = func(net.Addr) bool { return false }
	}
	if n := envInt("DEV_WEB_WT_CLOSE_AFTER_S"); n > 0 {
		// 보던 중 WT 닫힘 흉내: 붙은 뒤 n 초마다 열린 WT 를 모두 닫는다 → 브라우저는 /ws/media 로 이어 가야 한다.
		go func() {
			for range time.Tick(time.Duration(n) * time.Second) {
				srv.mu.Lock()
				for _, ss := range srv.sessions {
					if w := ss.wmWT(); w != nil {
						log.Printf("devweb wt_close session=%08x", ss.id)
						w.close("devweb_test")
					}
				}
				srv.mu.Unlock()
			}
		}()
	}
	if n := envInt("DEV_WEB_MEDIA_DROP_EVERY_S"); n > 0 {
		// 미디어 길만 끊김 흉내: n 초마다 열린 WS /ws/media 를 닫는다(조작 길은 산다) → 브라우저는 다시 ATTACH 한다(media_lost→reattach).
		go func() {
			for range time.Tick(time.Duration(n) * time.Second) {
				srv.mu.Lock()
				for _, ss := range srv.sessions {
					if ss.wm != nil {
						if c := ss.wm.cur.Load(); c != nil {
							log.Printf("devweb media_drop session=%08x", ss.id)
							c.CloseNow()
						}
					}
				}
				srv.mu.Unlock()
			}
		}()
	}
	go srv.Serve()
	defer srv.Shutdown()
	log.Printf("devweb listen=%s app=%s frames=%d wt_port=%d", host, srv.cfg.Listen, len(aus264), srv.WTPort())
	if n := envInt("DEV_WEB_SLOW_S"); n > 0 {
		list, server := f.HoldEncoders(), f.HoldServer()
		go func() {
			for f.Instances() == 0 {
				time.Sleep(50 * time.Millisecond)
			}
			time.Sleep(time.Duration(n) * time.Second)
			log.Printf("devweb slow release")
			server()
			list()
		}()
	}
	seen := 0
	for {
		n := f.Instances()
		if n <= seen {
			time.Sleep(50 * time.Millisecond)
			continue
		}
		inst := f.Instance(n - 1)
		seen = n
		log.Printf("devweb server #%d up", n)
		aus := aus264
		if aus265 != nil && strings.Contains(inst.Cmd, " video_codec=h265 ") {
			aus = aus265
		}
		if os.Getenv("DEV_WEB_AUDIO") == "1" {
			go devAudio(inst)
		}
		tick := time.NewTicker(time.Second / 60)
		ctrlOff := 0
		for i := 0; !inst.IsDead(); i++ {
			<-tick.C
			if n := envInt("DEV_WEB_STILL_AFTER_S"); n == 0 || i < n*60 {
				inst.SendVideo(uint64(i)*16667, aus[i%len(aus)])
			}
			c := inst.Ctrl()
			for ctrlOff < len(c) {
				s, used := describeCtrl(c[ctrlOff:])
				if used == 0 {
					break
				}
				log.Printf("devweb ctrl %s", s)
				ctrlOff += used
			}
			if n := f.Instances(); n > seen {
				break // 다시 띄웠다
			}
		}
		tick.Stop()
	}
}

func envInt(k string) int { v, _ := strconv.Atoi(os.Getenv(k)); return v }

// devAudio 는 raw PCM 시험 소리를 서버가 죽을 때까지 보낸다(pts 는 샘플 수로, 도착은 흔들림·몰아 늦춤을 넣어).
func devAudio(inst *fakeadb.Scrcpy) {
	const frames = 1024
	jitter := time.Duration(envInt("DEV_WEB_AUDIO_JITTER_MS")) * time.Millisecond
	gapEvery := time.Duration(envInt("DEV_WEB_AUDIO_GAP_EVERY_S")) * time.Second
	gap := time.Duration(envInt("DEV_WEB_AUDIO_GAP_MS")) * time.Millisecond
	log.Printf("devweb audio raw 440Hz jitter=%s gap=%s/%s", jitter, gap, gapEvery)
	start := time.Now()
	var hold time.Time // 이때까지 보낼 것은 몰아서
	nextGap := start.Add(gapEvery)
	buf := make([]byte, frames*4)
	for i := 0; !inst.IsDead(); i++ {
		due := start.Add(time.Duration(float64(i*frames) / 48000 * float64(time.Second)))
		if jitter > 0 {
			due = due.Add(time.Duration(rand.Int63n(int64(jitter))))
		}
		if gapEvery > 0 && due.After(nextGap) {
			hold = nextGap.Add(gap)
			nextGap = nextGap.Add(gapEvery)
		}
		if due.Before(hold) {
			due = hold
		}
		time.Sleep(time.Until(due))
		for f := 0; f < frames; f++ {
			n := i*frames + f
			v := 0.0
			if n%48000 < 38400 {
				v = 0.2 * math.Sin(2*math.Pi*440*float64(n)/48000)
			}
			x := int16(v * 32767)
			binary.LittleEndian.PutUint16(buf[f*4:], uint16(x))
			binary.LittleEndian.PutUint16(buf[f*4+2:], uint16(x))
		}
		inst.SendAudio(uint64(i*frames)*1_000_000/48000, append([]byte(nil), buf...))
	}
}
