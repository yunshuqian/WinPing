package proto

// 协议级默认值，两端共享（手机端同值常量见 core.ProtocolDefaults）。
const (
	Port       = 8870
	Path       = "/sms"
	BeaconPort = 8871

	AppDir      = ".winping"
	HistoryFile = "history.jsonl"

	AppID = "winping"
)
