package fakeadb

import (
	"regexp"
	"strings"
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
	if !strings.Contains(cmd, " cleanup=false") {
		delete(f.fs, jar)
	}
	f.mu.Unlock()
	code := byte(0)
	if ok {
		s.writeShell(shellStdout, []byte(f.encoderList()))
	} else {
		code = 1
	}
	s.writeShell(shellExit, []byte{code})
	s.finish()
}
