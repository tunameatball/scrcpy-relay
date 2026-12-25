package fakeadb

import (
	"regexp"
	"strings"
	"sync"
)

// 인코더 목록: scrcpy-server 5.0.1 의 `list_encoders=true` 출력 꼴(LogUtils.buildEncoderListMessage).
const (
	RedroidEncoders = `[server] INFO: List of video encoders:
    --video-codec=h264 --video-encoder=OMX.redroid.h264.encoder        (hybrid) [vendor]
    --video-codec=h264 --video-encoder=c2.android.avc.encoder          (sw)
    --video-codec=h264 --video-encoder=OMX.google.h264.encoder         (sw) (alias for c2.android.avc.encoder)
    --video-codec=h265 --video-encoder=c2.android.hevc.encoder         (sw)
[server] INFO: List of audio encoders:
    --audio-codec=opus --audio-encoder=c2.android.opus.encoder         (sw)
`
	PhoneEncoders = `[server] INFO: List of video encoders:
    --video-codec=h264 --video-encoder=c2.vendor.avc.encoder           (hw) [vendor]
    --video-codec=h264 --video-encoder=c2.android.avc.encoder          (sw)
    --video-codec=h265 --video-encoder=c2.vendor.hevc.encoder          (hw) [vendor]
[server] INFO: List of audio encoders:
    --audio-codec=aac --audio-encoder=c2.android.aac.encoder           (sw)
`
	// NoEncoders 는 부팅 중인 기기처럼 빈 목록.
	NoEncoders = "[server] INFO: List of video encoders:\n[server] INFO: List of audio encoders:\n"
)

var videoEncoderRe = regexp.MustCompile(` video_encoder=(\S+)`)

// SetEncoders 는 이 기기의 인코더 목록을 바꾼다(기본 RedroidEncoders).
func (f *Redroid) SetEncoders(list string) { f.mu.Lock(); f.encoders = list; f.mu.Unlock() }

// HoldEncoders 는 아주 느린 기기처럼 목록의 답을 미룬다. 돌려준 함수를 부르면 미룬 답까지 그때의 목록으로 보낸다.
func (f *Redroid) HoldEncoders() (release func()) {
	hold := make(chan struct{})
	f.mu.Lock()
	f.encodersHold = hold
	f.mu.Unlock()
	return sync.OnceFunc(func() {
		f.mu.Lock()
		f.encodersHold = nil
		f.mu.Unlock()
		close(hold)
	})
}

// BreakEncoder 는 그 이름의 인코더를 열지 못하게 한다(목록에는 그대로 있다). 빈 글이면 푼다.
func (f *Redroid) BreakEncoder(name string) { f.BreakEncoderAs(name, nil) }

// BreakEncoderAs 는 그 인코더로 띄운 서버가 소켓 셋을 받은 뒤 [fail] 을 하게 한다(nil 이면 진짜 서버처럼 오류를 찍고 끝난다). 영상 머리는 보내지 않는다.
func (f *Redroid) BreakEncoderAs(name string, fail func(*Scrcpy)) {
	f.mu.Lock()
	f.broken, f.brokenFail = name, fail
	f.mu.Unlock()
}

// DropAdb 는 이 서버를 띄운 adb 연결을 끊는다.
func (s *Scrcpy) DropAdb() { s.shell.drop() }

func (f *Redroid) isBroken(name string) (bool, func(*Scrcpy)) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.broken == name, f.brokenFail
}

func (f *Redroid) encoderList() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.encoders == "" {
		return RedroidEncoders
	}
	return f.encoders
}

// listEncoders: 진짜 서버처럼 cleanup=false 가 없으면 목록을 찍고 jar 를 지운다.
func (f *Redroid) listEncoders(cmd string, s *fStream) {
	jar, _, _ := strings.Cut(strings.TrimPrefix(cmd, "CLASSPATH="), " ")
	f.mu.Lock()
	_, ok := f.fs[jar]
	hold := f.encodersHold
	if !strings.Contains(cmd, " cleanup=false") {
		delete(f.fs, jar)
	}
	f.mu.Unlock()
	if hold != nil {
		go func() {
			select {
			case <-hold:
				f.sendEncoders(ok, s)
			case <-s.closed:
			}
		}()
		return
	}
	f.sendEncoders(ok, s)
}

func (f *Redroid) sendEncoders(ok bool, s *fStream) {
	code := byte(0)
	if ok {
		s.writeShell(shellStdout, []byte(f.encoderList()))
	} else {
		code = 1
	}
	s.writeShell(shellExit, []byte{code})
	s.finish()
}
