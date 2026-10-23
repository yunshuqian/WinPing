package proto

import "time"

// 协议级默认值（与 core.ProtocolDefaults 一致），两端共享。
const (
	Port             = 8870
	Path             = "/sms"
	BeaconPort       = 8871
	BeaconIntervalMs = 2000

	AppDir      = ".winping"
	HistoryFile = "history.jsonl"

	AppID = "winping"
)

// BeaconInterval 信标默认广播间隔。
var BeaconInterval = time.Duration(BeaconIntervalMs) * time.Millisecond
