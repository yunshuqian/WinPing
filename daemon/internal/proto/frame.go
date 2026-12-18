package proto

import "encoding/json"

// 帧类型判别（wire `type` 字段，与 Kotlin @SerialName 一致）。
const (
	TypeAuth    = "auth"
	TypeAuthOk  = "auth_ok"
	TypeAuthErr = "auth_err"
	TypeSms     = "sms"
	TypeAck     = "ack"
)

// 以下回复帧的字段缺省也输出，对齐 encodeDefaults=true。
type authOkFrame struct {
	Type    string `json:"type"`
	Session string `json:"session"`
}

type authErrFrame struct {
	Type   string `json:"type"`
	Reason string `json:"reason"`
}

type ackFrame struct {
	Type      string `json:"type"`
	Id        string `json:"id"`
	Stored    bool   `json:"stored"`
	Mode      string `json:"mode"`
	Retryable bool   `json:"retryable"`
	Reason    string `json:"reason"`
}

func EncodeAuthOk(session string) ([]byte, error) {
	return json.Marshal(authOkFrame{Type: TypeAuthOk, Session: session})
}

func EncodeAuthErr(reason string) ([]byte, error) {
	return json.Marshal(authErrFrame{Type: TypeAuthErr, Reason: reason})
}

// EncodeAck 缺省 retryable=true 保持旧手机兼容；永久协议错误显式传 false。
func EncodeAck(id string, stored bool, mode string) ([]byte, error) {
	return EncodeAckResult(id, stored, mode, true, "")
}

func EncodeAckResult(id string, stored bool, mode string, retryable bool, reason string) ([]byte, error) {
	return json.Marshal(ackFrame{Type: TypeAck, Id: id, Stored: stored, Mode: mode, Retryable: retryable, Reason: reason})
}

// AuthFrame 是手机发起握手的帧数据。
type AuthFrame struct {
	Key      string
	DeviceId string
}

// SmsFrame 是手机投递信封的帧数据。
type SmsFrame struct {
	Envelope *Envelope
}

// inboundFrame 是反序列化中间态：`type` 决定其余字段是否有意义。
type inboundFrame struct {
	Type     string          `json:"type"`
	Key      string          `json:"key"`
	DeviceId string          `json:"deviceId"`
	Envelope json.RawMessage `json:"envelope"`
}

// Frame 是解码后的帧：Type 标类型，Auth/Sms 至多一个非空。
type Frame struct {
	Type string
	Auth *AuthFrame
	Sms  *SmsFrame
}

// DecodeFrame 解析手机发来的帧；未知 type 返回空 Frame（上层忽略，前向兼容）。
func DecodeFrame(raw []byte) (*Frame, error) {
	var f inboundFrame
	if err := json.Unmarshal(raw, &f); err != nil {
		return nil, err
	}
	switch f.Type {
	case TypeAuth:
		return &Frame{Type: TypeAuth, Auth: &AuthFrame{Key: f.Key, DeviceId: f.DeviceId}}, nil
	case TypeSms:
		env, err := DecodeEnvelope(f.Envelope)
		if err != nil {
			return nil, err
		}
		return &Frame{Type: TypeSms, Sms: &SmsFrame{Envelope: env}}, nil
	default:
		return &Frame{Type: f.Type}, nil
	}
}
