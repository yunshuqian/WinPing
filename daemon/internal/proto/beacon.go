package proto

import "encoding/json"

// Beacon 是 UDP 发现信标的载荷，只带定位信息、绝不含短信内容。
type Beacon struct {
	App  string `json:"app"`
	Host string `json:"host"`
	Port int    `json:"port"`
	Path string `json:"path"`
}

func EncodeBeacon(b Beacon) ([]byte, error) {
	return json.Marshal(b)
}
