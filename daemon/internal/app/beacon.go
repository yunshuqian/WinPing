package app

import (
	"net"
	"sync"
	"sync/atomic"
	"time"
)

// Beacon 是 UDP 广播信标，只携带定位信息。
type Beacon struct {
	port    int
	payload []byte
	log     func(string)

	intervalMs atomic.Int64
	running    atomic.Bool

	mu   sync.Mutex
	conn *net.UDPConn
	stop chan struct{}
}

func NewBeacon(port int, payload []byte, intervalMs int64, log func(string)) *Beacon {
	if log == nil {
		log = func(string) {}
	}
	return &Beacon{
		port:    port,
		payload: payload,
		log:     log,
		stop:    make(chan struct{}),
	}
}

// SetIntervalMs 调慢/恢复广播，run 每轮重取。
func (b *Beacon) SetIntervalMs(ms int64) { b.intervalMs.Store(ms) }

func (b *Beacon) Start(intervalMs int64) {
	b.intervalMs.Store(intervalMs)
	if !b.running.CompareAndSwap(false, true) {
		return
	}
	conn, err := net.ListenUDP("udp4", nil)
	if err != nil {
		b.running.Store(false)
		b.log("discovery: " + err.Error())
		return
	}
	b.mu.Lock()
	b.conn = conn
	b.mu.Unlock()
	go b.run(conn)
}

// targetRefresh 广播目标重算间隔：网卡/网段变化后旧广播地址会永久失效，必须定期重取。
const targetRefresh = 30 * time.Second

func (b *Beacon) run(conn *net.UDPConn) {
	defer conn.Close()
	targets := broadcastAddrs(b.port)
	refreshedAt := time.Now()
	for b.running.Load() {
		if time.Since(refreshedAt) >= targetRefresh {
			targets = broadcastAddrs(b.port)
			refreshedAt = time.Now()
		}
		for _, t := range targets {
			if _, err := conn.WriteToUDP(b.payload, t); err != nil && b.running.Load() {
				b.log("discovery: broadcast failed: " + err.Error())
			}
		}
		interval := time.Duration(b.intervalMs.Load()) * time.Millisecond
		select {
		case <-b.stop:
			return
		case <-time.After(interval):
		}
	}
}

// Stop 关闭 socket 并中断循环，立即释放端口与线程。
func (b *Beacon) Stop() {
	if !b.running.CompareAndSwap(true, false) {
		return
	}
	close(b.stop)
	b.mu.Lock()
	if b.conn != nil {
		b.conn.Close()
		b.conn = nil
	}
	b.mu.Unlock()
}

// broadcastAddrs 枚举各网卡的子网广播地址；取不到回退全局广播。
func broadcastAddrs(port int) []*net.UDPAddr {
	seen := make(map[string]struct{})
	var addrs []*net.UDPAddr

	ifaces, err := net.Interfaces()
	if err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
				continue
			}
			ifAddrs, err := iface.Addrs()
			if err != nil {
				continue
			}
			for _, a := range ifAddrs {
				ipnet, ok := a.(*net.IPNet)
				if !ok {
					continue
				}
				ip4 := ipnet.IP.To4()
				if ip4 == nil || len(ipnet.Mask) != 4 {
					continue
				}
				bcast := make(net.IP, 4)
				for i := 0; i < 4; i++ {
					bcast[i] = ip4[i] | ^ipnet.Mask[i]
				}
				key := bcast.String()
				if _, dup := seen[key]; dup {
					continue
				}
				seen[key] = struct{}{}
				addrs = append(addrs, &net.UDPAddr{IP: bcast, Port: port})
			}
		}
	}

	if len(addrs) == 0 {
		addrs = append(addrs, &net.UDPAddr{IP: net.IPv4bcast, Port: port})
	}
	return addrs
}
