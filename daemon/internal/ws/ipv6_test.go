package ws

import (
	"net"
	"strconv"
	"testing"

	"winping/daemon/internal/crypto"
	"winping/daemon/internal/proto"
)

func TestListenOnIPv6Loopback(t *testing.T) {
	testIPv6Auth(t, "::1")
}

func TestListenOnIPv6LinkLocal(t *testing.T) {
	ifaces, err := net.Interfaces()
	if err != nil {
		t.Skip(err)
	}
	for _, iface := range ifaces {
		addresses, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, item := range addresses {
			ipNet, ok := item.(*net.IPNet)
			if ok && ipNet.IP.IsLinkLocalUnicast() {
				testIPv6Auth(t, ipNet.IP.String()+"%"+strconv.Itoa(iface.Index))
				return
			}
		}
	}
	t.Skip("no usable IPv6 link-local interface")
}

func testIPv6Auth(t *testing.T, host string) {
	t.Helper()
	sealer, err := crypto.NewSealer(testKey)
	if err != nil {
		t.Fatal(err)
	}
	srv := NewServer(host, 0, proto.Path, 8, testKey, sealer, &memSink{}, nil, nil)
	if err := srv.Start(); err != nil {
		t.Skipf("IPv6 %s unavailable: %v", host, err)
	}
	port := srv.Addr().(*net.TCPAddr).Port
	conn := dialTestConn(t, net.JoinHostPort(host, strconv.Itoa(port)))
	writeText(t, conn, `{"type":"auth","key":"`+testKey+`","deviceId":"phone-ipv6"}`)
	if f := readFrameType(t, conn); f["type"] != proto.TypeAuthOk {
		t.Fatalf("IPv6 auth failed: %v", f)
	}
}
