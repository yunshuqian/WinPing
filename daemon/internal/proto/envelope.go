// Package proto 是 wire 契约的 Go 侧实现，与 core 的 Envelope/Frame/Beacon 逐字段对齐。
package proto

import (
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"unicode/utf8"
)

const (
	// Version 对应当前发送版本；v1 明文、v2 密文（sealed 非空）。
	Version = 2

	// VersionLegacy 是旧手机的明文版本，仍在接收白名单内（对齐 core.Envelope.SUPPORTED_VERSIONS）。
	VersionLegacy = 1

	// MaxBodyLength 与 core.Envelope.MAX_BODY_LENGTH 一致。
	MaxBodyLength = 4096

	RouteLan   = "lan"
	RouteCloud = "cloud"
)

// Envelope 是两端唯一的业务数据结构，字段名与顺序必须与 core.Envelope 一致。
// Code/Sealed 用 *string 表示可空（nil 序列化为 null，对齐 encodeDefaults=true）。
type Envelope struct {
	V        int     `json:"v"`
	Id       string  `json:"id"`
	DeviceId string  `json:"deviceId"`
	Seq      int64   `json:"seq"`
	SentAt   int64   `json:"sentAt"`
	From     string  `json:"from"`
	Body     string  `json:"body"`
	Code     *string `json:"code"`
	Route    string  `json:"route"`
	Sealed   *string `json:"sealed"`
}

// EncodeEnvelope 序列化为 wire JSON。
func EncodeEnvelope(e *Envelope) ([]byte, error) {
	return json.Marshal(e)
}

// DecodeEnvelope 反序列化 wire JSON；接收方宽容，坏数据由上层兜底。
func DecodeEnvelope(raw []byte) (*Envelope, error) {
	var e Envelope
	if err := json.Unmarshal(raw, &e); err != nil {
		return nil, err
	}
	return &e, nil
}

// Validate 校验 wire 字段，与 core.Envelope 的 init 块逐项对齐，杜绝「Kotlin 严、Go 松」（审查 R-54）。
// body 上限按解封后的实际正文判：v2 的 wire body 是占位空串，真实正文在 sealed 里。
// body 长度按 Unicode 码点计，对齐 schema 的 maxLength 口径（CJK 与 Kotlin 等价）。
func (e *Envelope) Validate() error {
	switch e.V {
	case VersionLegacy, Version:
	default:
		return fmt.Errorf("unsupported envelope version: %d", e.V)
	}
	if strings.TrimSpace(e.Id) == "" {
		return errors.New("envelope id must not be blank")
	}
	if e.Seq <= 0 {
		return errors.New("seq must be positive")
	}
	if utf8.RuneCountInString(e.Body) > MaxBodyLength {
		return fmt.Errorf("body too long: %d > %d", utf8.RuneCountInString(e.Body), MaxBodyLength)
	}
	if e.Route != RouteLan && e.Route != RouteCloud {
		return fmt.Errorf("unsupported route: %s", e.Route)
	}
	return nil
}
