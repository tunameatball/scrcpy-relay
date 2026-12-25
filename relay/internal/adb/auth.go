package adb

// adb 인증(ro.adb.secure=1 인 기기). 기기가 AUTH TOKEN 을 보내면 그 20바이트를 우리 RSA 키로 서명해 답한다. 아는 키면 기기가 CNXN 으로 이어 가고,
// 모르는 키면 TOKEN 을 다시 보낸다. 그때 공개 키를 보내면 기기 화면에 "USB 디버깅을 허용할까요?" 창이 뜬다.
// 인증을 요구하지 않는 기기(ro.adb.secure=0)는 AUTH 를 보내지 않으므로 이 파일의 코드가 돌지 않고, 키도 만들지 않는다.
//
// 창을 띄우는 것(ask)은 Dial 과 따로다: 중계기는 상태 확인·입력기 길 등으로 자주 붙으므로, 붙을 때마다 물으면 거절한 사람에게도 창이 자꾸 뜬다.
// 기기는 거절을 알려 주지 않는다(답이 없을 뿐이다). 그래서 거절과 아직 누르지 않은 것은 가릴 수 없고, 둘 다 ErrUnauthorized 다.

import (
	"crypto"
	"crypto/md5"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/pem"
	"errors"
	"fmt"
	"log"
	"math/big"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
)

const (
	aSTLS = 0x534c5453

	authToken     = 1
	authSignature = 2
	authPublicKey = 3
	tokenSize     = 20

	keyFile  = "adbkey"
	keyBits  = 2048 // 안드로이드 공개 키 꼴이 이 크기만 받는다
	keyLabel = "scrcpy-relay"
)

var (
	// ErrUnauthorized: 기기는 답하지만 이 중계기의 키를 허용하지 않았다(거절했거나 아직 누르지 않았다).
	ErrUnauthorized = errors.New("adb: device has not allowed this relay (accept \"Allow USB debugging\" on its screen)")
	// ErrKey: 기기가 인증을 요구했는데 중계기가 자기 키(STATE_DIR 의 adbkey)를 읽지 못했다. 이 글은 시청자에게도 가므로 경로와 자세한 까닭은 로그에만 남긴다.
	ErrKey = errors.New("adb: the relay can't read its adb key (see the relay log)")
	errTLS = errors.New("adb: this is a wireless debugging (TLS) port, which is not supported; use the port of \"adb tcpip\"")
)

var (
	// askWait 는 허용 창의 답을 기다리는 시간. 끊은 뒤에 "항상 허용"을 눌러도 키는 저장되므로 다음 연결부터 된다.
	askWait = 60 * time.Second
	// askGap 은 창을 다시 띄우기까지의 가장 짧은 간격.
	askGap = 30 * time.Second
)

// auth 는 프로세스에 하나: 키와, 기기마다 창을 띄운 때.
var auth struct {
	mu    sync.Mutex
	dir   string
	key   *rsa.PrivateKey
	src   string // new|saved|memory
	asked map[string]*asking
	// 키를 못 읽은 까닭을 마지막으로 남긴 때(상태 확인이 2초마다 와도 로그는 1분에 한 줄)
	keyErrAt time.Time
}

type asking struct {
	at   time.Time
	busy bool
}

// SetKeyDir 는 키(adbkey)를 둘 폴더를 정한다. 비면 메모리에만 둔다(중계기를 다시 띄우면 기기가 다시 묻는다). 키는 기기가 처음 인증을 요구할 때 읽거나 만든다.
func SetKeyDir(dir string) {
	auth.mu.Lock()
	defer auth.mu.Unlock()
	auth.dir, auth.key, auth.src, auth.asked, auth.keyErrAt = dir, nil, "", nil, time.Time{}
}

func authKey() (*rsa.PrivateKey, error) {
	auth.mu.Lock()
	defer auth.mu.Unlock()
	if auth.key != nil {
		return auth.key, nil
	}
	path := filepath.Join(auth.dir, keyFile)
	if auth.dir != "" {
		k, err := loadKey(path)
		if err == nil {
			auth.key, auth.src = k, "saved"
			return k, nil
		}
		if !errors.Is(err, os.ErrNotExist) {
			return nil, keyFail(err) // 있는데 못 읽는 키를 덮어쓰지 않는다
		}
	}
	k, err := rsa.GenerateKey(rand.Reader, keyBits)
	if err != nil {
		return nil, keyFail(err)
	}
	auth.key, auth.src = k, "memory"
	if auth.dir != "" {
		if err := saveKey(path, k); err != nil {
			log.Printf("adb key save_fail err=%q", err.Error())
		} else {
			auth.src = "new"
		}
	}
	return k, nil
}

// keyFail 은 까닭을 로그에 남기고 ErrKey 를 돌려준다(auth.mu).
func keyFail(err error) error {
	if auth.keyErrAt.IsZero() || time.Since(auth.keyErrAt) >= time.Minute {
		auth.keyErrAt = time.Now()
		log.Printf("adb key read_fail err=%q hint=\"fix the file, or delete it to make a new key\"", err.Error())
	}
	return ErrKey
}

// loadKey 는 PEM 키를 읽는다. adb 도구의 ~/.android/adbkey 와 같은 꼴이라 이미 허용된 키를 가져다 둘 수도 있다. 오류에 키 내용은 넣지 않는다.
func loadKey(path string) (*rsa.PrivateKey, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	if fi, err := os.Stat(path); err == nil && fi.Mode().Perm()&0o077 != 0 {
		log.Printf("adb key mode=%04o fixed=%t", fi.Mode().Perm(), os.Chmod(path, 0o600) == nil)
	}
	p, _ := pem.Decode(b)
	if p == nil {
		return nil, fmt.Errorf("%s: not a PEM file", path)
	}
	var k any
	if k, err = x509.ParsePKCS8PrivateKey(p.Bytes); err != nil {
		if k, err = x509.ParsePKCS1PrivateKey(p.Bytes); err != nil {
			return nil, fmt.Errorf("%s: not an RSA private key", path)
		}
	}
	r, ok := k.(*rsa.PrivateKey)
	if !ok || r.N.BitLen() != keyBits {
		return nil, fmt.Errorf("%s: not a %d-bit RSA private key", path, keyBits)
	}
	return r, nil
}

// saveKey 는 0600 으로 쓴다(임시 파일 → 이름 바꾸기: 쓰다 멈춰도 반쪽 키가 남지 않게).
func saveKey(path string, k *rsa.PrivateKey) error {
	der, err := x509.MarshalPKCS8PrivateKey(k)
	if err != nil {
		return err
	}
	f, err := os.CreateTemp(filepath.Dir(path), keyFile+".tmp*") // CreateTemp 는 0600 으로 만든다
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	err = pem.Encode(f, &pem.Block{Type: "PRIVATE KEY", Bytes: der})
	if err == nil {
		err = f.Sync()
	}
	if e := f.Close(); err == nil {
		err = e
	}
	if err != nil {
		return err
	}
	return os.Rename(f.Name(), path)
}

// publicKey 는 안드로이드의 공개 키 꼴(RSAPublicKey 구조체, 리틀 엔디언): 낱말 수 · -1/n[0] mod 2^32 · n · R^2 mod n(R=2^2048) · e.
func publicKey(k *rsa.PublicKey) []byte {
	const size = keyBits / 8
	word := new(big.Int).Lsh(big.NewInt(1), 32)
	inv := new(big.Int).ModInverse(new(big.Int).Mod(k.N, word), word)
	rr := new(big.Int).Lsh(big.NewInt(1), 2*keyBits)
	rr.Mod(rr, k.N)
	le := func(n *big.Int) []byte { b := n.FillBytes(make([]byte, size)); slices.Reverse(b); return b }
	out := binary.LittleEndian.AppendUint32(nil, size/4)
	out = binary.LittleEndian.AppendUint32(out, uint32(new(big.Int).Sub(word, inv).Uint64()))
	out = append(out, le(k.N)...)
	out = append(out, le(rr)...)
	return binary.LittleEndian.AppendUint32(out, uint32(k.E))
}

// fingerprint 는 기기의 허용 창에 보이는 지문과 같은 꼴(공개 키의 MD5). 창이 이 중계기의 것인지 로그와 견주는 데만 쓴다.
func fingerprint(pub []byte) string {
	s := md5.Sum(pub)
	return strings.ReplaceAll(fmt.Sprintf("% X", s[:]), " ", ":")
}

// signToken 은 토큰을 SHA-1 요약으로 보고 서명한다(adb 규약이 그렇다).
func signToken(m adbMsg) ([]byte, error) {
	if m.arg0 != authToken || len(m.data) != tokenSize {
		return nil, fmt.Errorf("adb: bad auth request type=%d len=%d", m.arg0, len(m.data))
	}
	k, err := authKey()
	if err != nil {
		return nil, err
	}
	return rsa.SignPKCS1v15(nil, k, crypto.SHA1, m.data)
}

// ask 는 기기에 허용 창을 띄운다(뒤에서, 한 번에 하나). 이 프로세스에서 처음이면 누가 불러도 띄우고, 그다음부터는 시청자가 붙으려 할 때([viewer])만 띄운다.
func ask(addr string, timeout time.Duration, viewer bool) {
	auth.mu.Lock()
	defer auth.mu.Unlock()
	if auth.key == nil {
		return
	}
	a := auth.asked[addr]
	if a != nil && (a.busy || !viewer || time.Since(a.at) < askGap) {
		return
	}
	if auth.asked == nil {
		auth.asked = map[string]*asking{}
	}
	a = &asking{at: time.Now(), busy: true}
	auth.asked[addr] = a
	pub := publicKey(&auth.key.PublicKey)
	log.Printf("adb auth ask addr=%s key=%s fingerprint=%s wait_s=%.0f hint=\"on the device, tick 'Always allow from this computer' and press Allow\"",
		addr, auth.src, fingerprint(pub), askWait.Seconds())
	wait := askWait
	go func() {
		result := askOnce(addr, timeout, wait, append([]byte(base64.StdEncoding.EncodeToString(pub)+" "+keyLabel), 0))
		log.Printf("adb auth %s addr=%s ms=%d", result, addr, time.Since(a.at).Milliseconds())
		auth.mu.Lock()
		a.busy = false
		auth.mu.Unlock()
	}()
}

func askOnce(addr string, timeout, wait time.Duration, pub []byte) string {
	c, _, _, err := handshake(addr, timeout, func(c deadliner) error {
		_ = c.SetDeadline(time.Now().Add(wait))
		return writeMsg(c, adbMsg{cmd: aAUTH, arg0: authPublicKey, data: pub})
	})
	if err != nil {
		return fmt.Sprintf("not_allowed err=%q", err.Error())
	}
	c.Close()
	// "항상 허용"을 고르지 않으면 방금 그 연결만 허용된다. 중계기는 여러 번 붙으므로 다시 붙어 확인한다.
	if c, _, _, err = handshake(addr, timeout, nil); err != nil {
		if errors.Is(err, ErrUnauthorized) {
			return "allowed_once hint=\"tick 'Always allow from this computer'; the relay opens several connections\""
		}
		return fmt.Sprintf("allowed check_err=%q", err.Error())
	}
	c.Close()
	return "allowed"
}
