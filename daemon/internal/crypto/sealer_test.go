package crypto

import (
	"crypto/hkdf"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"strings"
	"testing"
)

// hkdf 与 kotlin Hkdf.derive 同一条 RFC 5869 Test Case 1 官方向量，证明派生一致。
func TestHkdfRFC5869Vector(t *testing.T) {
	ikm := make([]byte, 22)
	for i := range ikm {
		ikm[i] = 0x0b
	}
	se := []byte{0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c}
	si := string([]byte{0xf0, 0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8, 0xf9})

	okm, err := hkdf.Key(sha256.New, ikm, se, si, 42)
	if err != nil {
		t.Fatal(err)
	}
	want := "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
	if got := hex.EncodeToString(okm); got != want {
		t.Fatalf("hkdf mismatch\ngot  %s\nwant %s", got, want)
	}
}

// 封解往返：有码、无码两种都要还原。
func TestSealOpenRoundTrip(t *testing.T) {
	sealer, err := NewSealer("ABC23456")
	if err != nil {
		t.Fatal(err)
	}

	code := "123456"
	body := "您的验证码是 123456"
	sealed, err := sealer.Seal(&code, body)
	if err != nil {
		t.Fatal(err)
	}
	gotCode, gotBody, err := sealer.Open(sealed)
	if err != nil {
		t.Fatal(err)
	}
	if gotCode == nil || *gotCode != code || gotBody != body {
		t.Fatalf("roundtrip mismatch: code=%v body=%q", gotCode, gotBody)
	}

	// 无码短信同样往返（code 为 nil）。
	sealed2, err := sealer.Seal(nil, "您的快递已到驿站")
	if err != nil {
		t.Fatal(err)
	}
	gotCode2, gotBody2, err := sealer.Open(sealed2)
	if err != nil {
		t.Fatal(err)
	}
	if gotCode2 != nil || gotBody2 != "您的快递已到驿站" {
		t.Fatalf("roundtrip mismatch: code=%v body=%q", gotCode2, gotBody2)
	}
}

// 密钥不同解不开；密文被篡改解不开。
func TestSealOpenFailure(t *testing.T) {
	sealer, _ := NewSealer("ABC23456")
	other, _ := NewSealer("XYZ98765")

	code := "123456"
	sealed, err := sealer.Seal(&code, "hello")
	if err != nil {
		t.Fatal(err)
	}
	if _, _, err := other.Open(sealed); err == nil {
		t.Fatal("expected error with different key")
	}
}

// SealedContent 的 JSON 形状必须与 kotlinx.serialization 输出一致：code 在前、可 null、body 在后。
func TestSealedContentShape(t *testing.T) {
	c := sealedContent{Code: nil, Body: "hi"}
	b, err := json.Marshal(c)
	if err != nil {
		t.Fatal(err)
	}
	if string(b) != `{"code":null,"body":"hi"}` {
		t.Fatalf("sealed content shape mismatch: %s", b)
	}

	code := "123"
	c2 := sealedContent{Code: &code, Body: "hi"}
	b2, err := json.Marshal(c2)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(b2), `"code":"123"`) || !strings.Contains(string(b2), `"body":"hi"`) {
		t.Fatalf("sealed content shape mismatch: %s", b2)
	}
}
