package scrcpy

import (
	"strings"
	"testing"

	"github.com/tunameatball/scrcpy-relay/relay/internal/proto"
)

// 개발 인코더는 운영 명령의 인코더 이름만 바꾼다. 비우면 운영 명령 그대로, 이상한 이름은 거절.
func TestDevVideoEncoder(t *testing.T) {
	p := proto.ServerParams{MaxFps: 60}
	prod, _ := startCommandHex("7ffe0001", p)
	if !strings.Contains(prod, "video_encoder=OMX.redroid.h264.encoder ") {
		t.Fatal(prod)
	}
	t.Cleanup(func() { _ = SetDevVideoEncoder("") })
	if err := SetDevVideoEncoder("c2.android.avc.encoder"); err != nil {
		t.Fatal(err)
	}
	dev, _ := startCommandHex("7ffe0001", p)
	if dev != strings.Replace(prod, "OMX.redroid.h264.encoder", "c2.android.avc.encoder", 1) {
		t.Fatal(dev)
	}
	for _, bad := range []string{"a b", "x;reboot", "$(id)", strings.Repeat("a", 65)} {
		if SetDevVideoEncoder(bad) == nil {
			t.Fatalf("accepted %q", bad)
		}
	}
	_ = SetDevVideoEncoder("")
	if again, _ := startCommandHex("7ffe0001", p); again != prod {
		t.Fatal("not restored")
	}
}

// 개발용 video_codec_options: 넣으면 명령에 붙고, 빼면 운영 명령 그대로. 허용 밖 글자는 거절.
func TestDevVideoCodecOptions(t *testing.T) {
	t.Cleanup(func() { _ = SetDevVideoCodecOptions("") })
	base, err := startCommandHex("7ffe0001", proto.ServerParams{MaxFps: 60})
	if err != nil {
		t.Fatal(err)
	}
	if err := SetDevVideoCodecOptions("i-frame-interval:float=2.5"); err != nil {
		t.Fatal(err)
	}
	cmd, _ := startCommandHex("7ffe0001", proto.ServerParams{MaxFps: 60})
	if !strings.Contains(cmd, "video_bit_rate=8000000 video_codec_options=i-frame-interval:float=2.5 ") {
		t.Fatalf("cmd=%q", cmd)
	}
	for _, bad := range []string{"a b", "x;rm", "$(id)"} {
		if SetDevVideoCodecOptions(bad) == nil {
			t.Fatalf("accepted %q", bad)
		}
	}
	_ = SetDevVideoCodecOptions("")
	if again, _ := startCommandHex("7ffe0001", proto.ServerParams{MaxFps: 60}); again != base {
		t.Fatalf("not restored: %q", again)
	}
}
