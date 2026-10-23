// Package crypto 是端到端加密器：HKDF-SHA256 派生密钥 + AES-256-GCM 封装 body/code。
// 参数必须与 core 模块的 AesGcmSealer 逐字节一致，禁止另起一套。
package crypto

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
)

const (
	keyBytes   = 32
	nonceBytes = 12
)

var (
	// salt/info 与 core.AesGcmSealer 的派生域隔离常量一致。
	salt = []byte("winping-e2e-salt")
	info = "winping/envelope/message-key/v1"
)

// Sealer 一次构造固定一把密钥；配对密钥刷新时需由上层整体重建。
type Sealer struct {
	key []byte
}

// NewSealer 由配对密钥派生 256-bit 密钥（HKDF-SHA256, RFC 5869）。
func NewSealer(pairingKey string) (*Sealer, error) {
	key, err := hkdf.Key(sha256.New, []byte(pairingKey), salt, info, keyBytes)
	if err != nil {
		return nil, err
	}
	return &Sealer{key: key}, nil
}

// sealedContent 与 core.SealedContent 的 wire 形状一致：字段顺序 code 在前。
type sealedContent struct {
	Code *string `json:"code"`
	Body string  `json:"body"`
}

// Seal 封装 body/code，输出 base64(nonce || ciphertext || tag)。
func (s *Sealer) Seal(code *string, body string) (string, error) {
	plain, err := json.Marshal(sealedContent{Code: code, Body: body})
	if err != nil {
		return "", err
	}
	block, err := aes.NewCipher(s.key)
	if err != nil {
		return "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return "", err
	}
	// nonce 必须每次随机，复用即泄密。
	nonce := make([]byte, nonceBytes)
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	wrapped := gcm.Seal(nil, nonce, plain, nil)
	out := make([]byte, 0, len(nonce)+len(wrapped))
	out = append(out, nonce...)
	out = append(out, wrapped...)
	return base64.StdEncoding.EncodeToString(out), nil
}

// Open 解封并对密文验签；密钥错或被篡改时返回错误，上层据此回 stored=false。
func (s *Sealer) Open(sealed string) (code *string, body string, err error) {
	raw, err := base64.StdEncoding.DecodeString(sealed)
	if err != nil {
		return nil, "", err
	}
	block, err := aes.NewCipher(s.key)
	if err != nil {
		return nil, "", err
	}
	gcm, err := cipher.NewGCM(block)
	if err != nil {
		return nil, "", err
	}
	n := gcm.NonceSize()
	if len(raw) < n {
		return nil, "", errors.New("cipher too short")
	}
	plain, err := gcm.Open(nil, raw[:n], raw[n:], nil)
	if err != nil {
		return nil, "", err
	}
	var c sealedContent
	if err := json.Unmarshal(plain, &c); err != nil {
		return nil, "", err
	}
	return c.Code, c.Body, nil
}
