package proto

import (
	"encoding/hex"
	"strings"
	"testing"
)

func b16(t *testing.T, s string) []byte {
	t.Helper()
	b, err := hex.DecodeString(strings.ReplaceAll(s, " ", ""))
	if err != nil {
		t.Fatal(err)
	}
	return b
}

// 손으로 적은 바이트(PROTOCOL.md 의 표대로): 코드가 만든 vectors.json 이 표와 어긋나도 알아본다.
func TestSettingsTailBytes(t *testing.T) {
	want := b16(t, "53524c59 01 00000000 1234 ff 3c 01 0000 00002ee0 00 03 00 10")
	h := Hello{Prefix: 0x1234, Audio: true, UDP: true, Attach: true, Apply: true, Ime: true, RemoteIme: true, Resync: true, MaxFps: 60, AudioCodec: AudioCodecRaw,
		Settings: &HelloSettings{BitRateKbps: 12000, Codecs: 3, OwnIfAlone: true}}
	if got := h.Encode(); string(got) != string(want) {
		t.Fatalf("hello\n got %x\nwant %x", got, want)
	}
	// 예약 자리와 뒤에 더 붙은 바이트는 무시한다.
	odd := append(append([]byte(nil), want...), 1, 2, 3)
	odd[20], odd[21], odd[23] = 9, 0xf3, 0xff
	got, err := DecodeHello(odd)
	if err != nil || got.Settings == nil || *got.Settings != (HelloSettings{12000, 0xf3, 0, true}) {
		t.Fatalf("%+v %v", got.Settings, err)
	}
	for n := 16; n < 24; n++ {
		if _, err := DecodeHello(want[:n]); err == nil {
			t.Fatalf("%d bytes with bit7 accepted", n)
		}
	}
	// bit7 이 없으면 뒤 바이트를 읽지 않는다(0.2.x 앱).
	old := append([]byte(nil), want...)
	old[11] &^= helloFlagSettings
	if got, err := DecodeHello(old); err != nil || got.Settings != nil || got.Params(8000) != (ServerParams{MaxFps: 60}) {
		t.Fatalf("%+v %v", got, err)
	}

	o := AttachOK{OK: OK{VideoCodec: CodecH264}, MaxFps: 60, AudioCodec: 1, Viewers: 1, Features: OKFeatureResync,
		Settings: &OKSettings{BitRateKbps: 8000, Encoder: "OMX.redroid.h264.encoder", CodecAvail: CodecBitH264, HasPick: true}}
	tail := b16(t, "68323634 3c 01 0000 01 2b 00001f40 00 18 4f4d582e726564726f69642e683236342e656e636f646572 00 01 00 00")
	if b := o.Encode(); len(b) != 118 || string(b[74:]) != string(tail) {
		t.Fatalf("ok %d\n got %x\nwant %x", len(b), b[74:], tail)
	}
	o.Settings = nil
	if b := o.Encode(); len(b) != 84 || b[83] != 1 {
		t.Fatalf("0.2.1 ok changed: %x", b[74:])
	}
}

func TestHelloParams(t *testing.T) {
	for _, c := range []struct {
		in   HelloSettings
		kbps int
		pref uint8
	}{
		{HelloSettings{}, 9000, CodecPrefAuto},
		{HelloSettings{BitRateKbps: 2000, CodecPref: CodecPrefH264}, 2000, CodecPrefH264},
		{HelloSettings{BitRateKbps: 1}, 2000, CodecPrefAuto},
		{HelloSettings{BitRateKbps: 25001, CodecPref: 3}, 25000, CodecPrefAuto},
		{HelloSettings{BitRateKbps: 0xffffffff, CodecPref: CodecPrefH265}, 25000, CodecPrefH265},
	} {
		p := Hello{MaxFps: 60, Settings: &c.in}.Params(9000)
		if p.BitRateKbps != c.kbps || p.CodecPref != c.pref || p.Validate() != nil {
			t.Errorf("%+v: %+v", c.in, p)
		}
	}
	if (Hello{Settings: &HelloSettings{Codecs: CodecBitH265}}).SettingsOK() || !(Hello{Settings: &HelloSettings{Codecs: 1}}).SettingsOK() || !(Hello{}).SettingsOK() {
		t.Error("H.264 must be required")
	}
}
