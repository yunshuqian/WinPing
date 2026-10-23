// Package proto 是 wire 契约的 Go 侧实现，与 core 的 Envelope/Frame/Beacon 逐字段对齐。
package proto

import "encoding/json"

const (
	// Version 对应当前发送版本；v1 明文、v2 密文（sealed 非空）。
	Version = 2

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
