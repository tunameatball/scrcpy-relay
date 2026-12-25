package hub

// 공유 서버 하나: 띄우기(startShared)와 shell·영상·소리·조작 스트림 읽기. 읽은 패킷은 Hub 기억과 시청자 대기열로 간다.

import (
	"bufio"
	"bytes"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"log"
	"strings"
	"sync/atomic"
	"time"

	"github.com/tunameatball/scrcpy-relay/relay/internal/adb"
	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
	"github.com/tunameatball/scrcpy-relay/relay/internal/scrcpy"
)

type sharedServer struct {
	scid                  uint32
	params                proto.ServerParams
	adb                   *adb.Conn
	shell                 *adb.ShellV2
	video, audio, control *adb.Stream
	vr                    *bufio.Reader
	name                  string
	codec                 uint32
	encoder               scrcpy.Encoder // 명령에 넣은 영상 인코더
	// 띄우는 중(h.cur 가 되기 전)에 본 끝남·capture reset(hub.mu). doStart 가 올린 뒤 다시 알린다(놓치면 화면이 멈춘 채로 남는다).
	earlyWhy, earlyDetail string
	// 로그(hub.mu): 띄우기 시작한 때, 첫 키프레임을 봤는지, 이 서버의 원천 수치 합(stop·restart 줄)
	startAt  time.Time
	firstKey bool
	noKeyFor time.Duration // H.265: 키 없이 프레임이 흐른 시간과 그 프레임 수(keyLateLocked)
	noKeyN   int
	lastAt   time.Time
	src      SrcStat
	ended    chan struct{} // 서버 프로세스의 출력이 끝나면 닫힌다(readShell)
}

func (s *sharedServer) close() {
	if s.adb != nil {
		s.adb.Close(errors.New("shared server closed"))
	}
}

func randU32() uint32 {
	var b [4]byte
	_, _ = rand.Read(b[:])
	return binary.BigEndian.Uint32(b[:])
}

// openWait 는 띄운 서버가 소켓을 열 때까지 기다리는 시간. 느린 기기는 app_process 가 뜨는 데만 8초가 넘을 수 있다. 서버가 끝나 버리면 기다리지 않는다.
const openWait = 15 * time.Second

// startShared 는 서버를 띄우고 영상 → 소리 → 조작 소켓을 연 뒤 영상 머리(더미·이름·코덱)까지 읽는다. 실패하면 띄운 것을 끝낸다. [t0] 은 띄우기를 시작한 때.
func (h *Hub) startShared(ep int, params proto.ServerParams, t0 time.Time) (*sharedServer, bool, error) {
	var a *adb.Conn
	var err error
	for i, wait := range []time.Duration{0, 200 * time.Millisecond, 400 * time.Millisecond, 800 * time.Millisecond} {
		time.Sleep(wait)
		if a, err = adb.DialViewer(h.cfg.AdbAddr, 3*time.Second); err == nil {
			break
		}
		log.Printf("shared adb dial try=%d err=%v", i+1, err)
		if errors.Is(err, adb.ErrUnauthorized) {
			return nil, false, fmt.Errorf("adb_unauthorized: %w", err) // 사람이 기기에서 허용해야 한다: 곧바로 다시 해도 같다
		}
		if errors.Is(err, adb.ErrKey) {
			return nil, false, fmt.Errorf("adb_key: %w", err)
		}
	}
	if err != nil {
		return nil, false, fmt.Errorf("adb_unreachable: %w", err)
	}
	s := &sharedServer{scid: uint32(h.Prefix())<<16 | randU32()&0xffff, params: params, adb: a, ended: make(chan struct{})}
	res, err := scrcpy.StartServer(a, s.scid, params, &h.encs, func(can bool) bool { return h.chooseH265(ep, can) }, 15*time.Second)
	if err != nil {
		if s.adbLost() {
			err = fmt.Errorf("%w: %w", errAdbLost, err)
		}
		a.Close(err)
		if res.Shell != nil || strings.HasPrefix(err.Error(), "server shell") {
			h.kill(s.scid)
		}
		return nil, res.Pushed, err
	}
	s.shell, s.encoder = res.Shell, res.Encoder
	go h.readShell(s)
	var late atomic.Pointer[string] // 시간이 넘어 우리가 끊었으면 그 까닭
	cut := func(after time.Duration, why string) *time.Timer {
		return time.AfterFunc(after, func() { late.Store(&why); a.Close(errors.New(why)) })
	}
	fail := func(what string, err error) (*sharedServer, bool, error) {
		if l := late.Load(); l != nil {
			err = errors.New(*l)
		} else if s.adbLost() {
			err = fmt.Errorf("%w: %w", errAdbLost, err)
		}
		s.close()
		h.kill(s.scid)
		return nil, res.Pushed, fmt.Errorf("%s: %w", what, err)
	}
	var limit *time.Timer
	if s.encoder.H265 {
		limit = cut(h265StartLimit(time.Since(t0)), "h265 start timeout")
	}
	dest := fmt.Sprintf("localabstract:scrcpy_%08x", s.scid)
	if s.video, err = a.OpenRetry(dest, openWait, s.ended); err != nil {
		return fail("open_video", err)
	}
	if s.audio, err = a.Open(dest, 3*time.Second); err != nil {
		return fail("open_audio", err)
	}
	if s.control, err = a.Open(dest, 3*time.Second); err != nil {
		return fail("open_control", err)
	}
	s.vr = bufio.NewReaderSize(s.video, 256*1024)
	var hdr [1 + 64 + 4]byte
	t := cut(8*time.Second, "video header timeout")
	_, err = io.ReadFull(s.vr, hdr[:])
	t.Stop()
	if err != nil {
		return fail("read_video_header", err)
	}
	if hdr[0] != 0 {
		return fail("video_header", fmt.Errorf("dummy byte %d", hdr[0]))
	}
	s.name = string(hdr[1:65])
	if i := bytes.IndexByte(hdr[1:65], 0); i >= 0 {
		s.name = string(hdr[1 : 1+i])
	}
	s.codec = uint32(hdr[65])<<24 | uint32(hdr[66])<<16 | uint32(hdr[67])<<8 | uint32(hdr[68])
	if limit != nil && !limit.Stop() {
		return fail("start", errors.New("h265 start timeout"))
	}
	return s, res.Pushed, nil
}

// readShell: 서버 출력을 줄마다 남기고 캡처 리셋·끝남을 알아챈다.
func (h *Hub) readShell(s *sharedServer) {
	defer close(s.ended)
	var pend [3][]byte
	for {
		id, d, err := s.shell.ReadPacket()
		if err != nil {
			h.serverGone(s, "exit", fmt.Sprintf("err=%q", err.Error()))
			return
		}
		switch id {
		case adb.ShellStdout, adb.ShellStderr:
			pend[id] = append(pend[id], d...)
			for {
				i := bytes.IndexByte(pend[id], '\n')
				if i < 0 {
					break
				}
				line := strings.TrimRight(string(pend[id][:i]), "\r")
				pend[id] = pend[id][i+1:]
				stream := "stdout"
				if id == adb.ShellStderr {
					stream = "stderr"
				}
				log.Printf("shared out scid=%08x stream=%s line=%q", s.scid, stream, line)
				if s.encoder.H265 && scrcpy.IsEncoderFailLine(line) { // H.264 면 scrcpy 가 스스로 다시 해 본다
					h.serverGone(s, "encoder_error", fmt.Sprintf("line=%q", line))
				}
				if scrcpy.IsCaptureResetLine(line) {
					h.serverGone(s, "capture_reset", fmt.Sprintf("line=%q", line))
				}
			}
		case adb.ShellExit:
			code := -1
			if len(d) > 0 {
				code = int(d[0])
			}
			log.Printf("shared exit scid=%08x code=%d", s.scid, code)
			h.serverGone(s, "exit", fmt.Sprintf("code=%d", code))
			return
		}
	}
}

func (h *Hub) readVideo(s *sharedServer) {
	for {
		p, err := proto.ReadVideoPacket(s.vr)
		if err != nil {
			h.serverGone(s, "exit", fmt.Sprintf("err=%q", err.Error()))
			return
		}
		h.onVideo(s, p)
	}
}

func (h *Hub) onVideo(s *sharedServer, p proto.Packet) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.cur != s {
		return
	}
	p.H265 = s.encoder.H265
	it := Item{kind: qVideo, p: p}
	switch {
	case p.IsMeta():
		// 새 영상(처음·크기 바뀜): 옛 GOP·설정은 쓸 수 없다.
		h.meta = &p
		h.vconf = nil
		h.gop, h.gopBytes, h.gopOK = nil, 0, false
		h.keyIntMs = 0
		h.src.reset()
	case p.IsConfig():
		if !h.lastWasConfig {
			h.vconf = nil
		}
		h.vconf = append(h.vconf, p)
	default:
		it.key = p.IsKey()
		if s.encoder.H265 && s.keyLateLocked(p.At, it.key) {
			go h.serverGone(s, "no_key", fmt.Sprintf("no_key_ms=%d no_key_n=%d", s.noKeyFor.Milliseconds(), s.noKeyN))
		}
		o := h.src.observe(s, p, it.key)
		s.src.add(o)
		if o.key {
			h.observeKeyIntLocked(o.keyIntMs)
		}
		for v := range h.viewers {
			if v.active {
				v.srcWin.add(o)
				v.srcAll.add(o)
			}
		}
		if it.key && !s.firstKey {
			// 띄우기 시작부터 첫 키프레임까지(시작 줄 ms 는 영상 머리까지)
			s.firstKey = true
			log.Printf("shared first_key scid=%08x ms=%d", s.scid, time.Since(s.startAt).Milliseconds())
		}
		if it.key {
			h.gop, h.gopBytes, h.gopOK, h.gopAt = []proto.Packet{p}, p.WireLen(), true, p.At
			for v := range h.viewers {
				v.stillWait = "" // 기다리던 키가 왔다
			}
		} else if h.gopOK {
			if h.gopBytes+p.WireLen() > gopMaxBytes {
				h.gop, h.gopBytes, h.gopOK = nil, 0, false
				h.gopOverflowN++
			} else {
				h.gop = append(h.gop, p)
				h.gopBytes += p.WireLen()
			}
		}
	}
	h.lastWasConfig = p.IsConfig()
	// GOP 기억은 위에서 이 패킷까지 고쳤다: 넘친 bit6 시청자를 다시 맞추면 방금 넣은 것까지 GOP 로 간다.
	for v := range h.viewers {
		if v.active && v.vq.pushAsk(it, v.autoResync) {
			if !h.resyncLocked(v, "overflow", time.Now()).Send {
				v.vq.overflowSkip() // 기다리기: 지금까지처럼 다음 키까지 건너뛴다
			}
		}
	}
}

func (h *Hub) readAudio(s *sharedServer) {
	ar := bufio.NewReaderSize(s.audio, 64*1024)
	var cb [4]byte
	if _, err := io.ReadFull(ar, cb[:]); err != nil {
		// 영상 쪽이 서버 끝남을 알린다. 코덱도 못 읽었으면(서버 하나에 한 번) 남긴다.
		log.Printf("shared audio scid=%08x err=%q", s.scid, err.Error())
		return
	}
	codec := uint32(cb[0])<<24 | uint32(cb[1])<<16 | uint32(cb[2])<<8 | uint32(cb[3])
	h.mu.Lock()
	if h.cur == s {
		h.announceCodecLocked(codec)
	}
	h.mu.Unlock()
	if codec == 0 || codec == 1 {
		log.Printf("shared audio scid=%08x codec=%d (off/error)", s.scid, codec)
		_, _ = io.Copy(io.Discard, ar)
		return
	}
	for {
		p, err := proto.ReadAudioPacket(ar)
		if err != nil {
			// 깨진 소리 패킷이면 모든 시청자의 소리가 다음 다시 띄우기까지 멈춘다: 서버를 다시 띄운다. 닫힘(EOF 등)은 영상 쪽이 알린다.
			if !strings.HasPrefix(err.Error(), "audio read:") {
				h.serverGone(s, "exit", fmt.Sprintf("audio=%q", err.Error()))
			}
			return
		}
		h.mu.Lock()
		if h.cur != s {
			h.mu.Unlock()
			return
		}
		// 쓰는 꼴마다 한 번 바꾸고, 그 꼴을 받는 시청자에게 나눈다. raw 는 곧바로, flac·opus 는 부호기 고루틴이 끝낸 뒤(deliverAudio).
		for c, t := range h.tracks {
			if outs := t.feed(p); len(outs) > 0 {
				h.pushAudioLocked(c, outs, 0)
			}
		}
		h.mu.Unlock()
	}
}

// readControl: 기기 → 앱 메시지(클립보드 등)는 버린다(공유 서버는 clipboard_autosync=false).
func (h *Hub) readControl(s *sharedServer) {
	_, _ = io.Copy(io.Discard, s.control)
}
