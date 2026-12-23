package fakeadb

// adb 인증 흉내(ro.adb.secure=1). 공개 키 풀기·서명 확인은 중계기(internal/adb)와 따로 만든다.

import (
	"bufio"
	"crypto"
	"crypto/md5"
	"crypto/rand"
	"crypto/rsa"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"io"
	"math/big"
	"net"
	"slices"
	"strings"
	"sync"
)

const aAUTH = 0x48545541

type fakeAuth struct {
	mu      sync.Mutex
	on, tls bool
	keys    []*rsa.PublicKey // "항상 허용" 한 키(adb_keys)
	prompts []*prompt
}

type prompt struct {
	key    *rsa.PublicKey
	label  string
	finger string
	answer chan bool // true: 이 연결을 허용
}

// RequireAuth 는 이 기기가 adb 인증을 요구하게 한다.
func (f *Redroid) RequireAuth() { f.auth.mu.Lock(); f.auth.on = true; f.auth.mu.Unlock() }

// RequireTLS 는 무선 디버깅 포트처럼 STLS 로 답하게 한다.
func (f *Redroid) RequireTLS() { f.auth.mu.Lock(); f.auth.tls = true; f.auth.mu.Unlock() }

// AuthPrompts 는 지금까지 뜬 허용 창의 지문과 이름.
func (f *Redroid) AuthPrompts() (out []string) {
	f.auth.mu.Lock()
	defer f.auth.mu.Unlock()
	for _, p := range f.auth.prompts {
		out = append(out, p.finger+" "+p.label)
	}
	return out
}

// Allow 는 마지막 허용 창에서 "허용"을 누른다. [always] 면 키를 기억한다.
func (f *Redroid) Allow(always bool) {
	f.auth.mu.Lock()
	defer f.auth.mu.Unlock()
	p := f.auth.prompts[len(f.auth.prompts)-1]
	if always {
		f.auth.keys = append(f.auth.keys, p.key)
	}
	p.answer <- true
}

// ForgetKeys 는 허용한 키를 모두 지운다("USB 디버깅 승인 취소").
func (f *Redroid) ForgetKeys() { f.auth.mu.Lock(); f.auth.keys = nil; f.auth.mu.Unlock() }

func (f *Redroid) authorize(c net.Conn, r *bufio.Reader, send func(msg)) bool {
	f.auth.mu.Lock()
	on, tls := f.auth.on, f.auth.tls
	f.auth.mu.Unlock()
	if tls {
		send(msg{cmd: 0x534c5453, arg0: 0x01000000})
		_, _ = io.Copy(io.Discard, r)
		return false
	}
	if !on {
		return true
	}
	for {
		token := make([]byte, 20)
		_, _ = rand.Read(token)
		send(msg{cmd: aAUTH, arg0: 1, data: token})
		m, err := readMsg(r)
		if err != nil || m.cmd != aAUTH {
			return false
		}
		switch m.arg0 {
		case 2:
			f.auth.mu.Lock()
			known := slices.ContainsFunc(f.auth.keys, func(k *rsa.PublicKey) bool { return rsa.VerifyPKCS1v15(k, crypto.SHA1, token, m.data) == nil })
			f.auth.mu.Unlock()
			if known {
				return true
			}
		case 3:
			p, err := parsePrompt(m.data)
			if err != nil {
				f.t.Errorf("fake adb: public key: %v", err)
				return false
			}
			f.auth.mu.Lock()
			f.auth.prompts = append(f.auth.prompts, p)
			f.auth.mu.Unlock()
			gone := make(chan struct{})
			go func() { _, _ = r.Peek(1); close(gone) }() // 답을 기다리는 동안 상대는 아무것도 보내지 않는다: 읽히면 끊긴 것
			select {
			case <-p.answer:
				// Peek 가 r 을 쥐고 있다: 허용 뒤 상대가 보내거나 끊으면 돌아온다
				send(msg{cmd: aCNXN, arg0: adbVersion, arg1: MaxData, data: []byte("device::features=shell_v2\x00")})
				<-gone
			case <-gone:
			}
			return false // 흉내에서는 허용된 그 연결을 더 쓰지 않는다(중계기도 곧 닫는다)
		default:
			return false
		}
	}
}

// parsePrompt 는 `base64(RSAPublicKey 구조체) 이름\0` 를 풀고, 구조체의 미리 셈한 값까지 맞는지 본다.
func parsePrompt(b []byte) (*prompt, error) {
	s, ok := strings.CutSuffix(string(b), "\x00")
	b64, label, ok2 := strings.Cut(s, " ")
	raw, err := base64.StdEncoding.DecodeString(b64)
	if !ok || !ok2 || err != nil || len(raw) != 524 {
		return nil, fmt.Errorf("shape nul=%t label=%t len=%d err=%v", ok, ok2, len(raw), err)
	}
	be := func(x []byte) *big.Int { y := slices.Clone(x); slices.Reverse(y); return new(big.Int).SetBytes(y) }
	n, rr := be(raw[8:264]), be(raw[264:520])
	if w := binary.LittleEndian.Uint32(raw); w != 64 {
		return nil, fmt.Errorf("words %d", w)
	}
	if n0, inv := binary.LittleEndian.Uint32(raw[8:]), binary.LittleEndian.Uint32(raw[4:]); n0*inv != 0xffffffff {
		return nil, fmt.Errorf("n0inv %08x", inv)
	}
	if want := new(big.Int).Exp(big.NewInt(2), big.NewInt(4096), n); want.Cmp(rr) != 0 {
		return nil, fmt.Errorf("rr")
	}
	sum := md5.Sum(raw)
	return &prompt{key: &rsa.PublicKey{N: n, E: int(binary.LittleEndian.Uint32(raw[520:]))}, label: label,
		finger: strings.ReplaceAll(fmt.Sprintf("% X", sum[:]), " ", ":"), answer: make(chan bool, 1)}, nil
}
