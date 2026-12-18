package app

import (
	"net"
	"strconv"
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

	mu    sync.Mutex
	conn  *net.UDPConn
	conn6 *net.UDPConn
	stop  chan struct{}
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
	conn4, err4 := net.ListenUDP("udp4", nil)
	conn6, err6 := net.ListenUDP("udp6", nil)
	if err4 != nil && err6 != nil {
		b.running.Store(false)
		b.log("discovery: " + err4.Error() + "; " + err6.Error())
		return
	}
	b.mu.Lock()
	b.conn = conn4
	b.conn6 = conn6
	b.mu.Unlock()
	go b.run(conn4, conn6)
}

// targetRefresh 广播目标重算间隔：网卡/网段变化后旧广播地址会永久失效，必须定期重取。
const targetRefresh = 30 * time.Second

func (b *Beacon) run(conn4, conn6 *net.UDPConn) {
	defer func() {
		if conn4 != nil {
			conn4.Close()
		}
		if conn6 != nil {
			conn6.Close()
		}
	}()
	targets4, targets6 := broadcastAddrs(b.port)
	refreshedAt := time.Now()
	for b.running.Load() {
		if time.Since(refreshedAt) >= targetRefresh {
			targets4, targets6 = broadcastAddrs(b.port)
			refreshedAt = time.Now()
		}
		for _, t := range targets4 {
			if conn4 != nil {
				if _, err := conn4.WriteToUDP(b.payload, t); err != nil && b.running.Load() {
					b.log("discovery: IPv4 broadcast failed: " + err.Error())
				}
			}
		}
		for _, t := range targets6 {
			if conn6 != nil {
				if _, err := conn6.WriteToUDP(b.payload, t); err != nil && b.running.Load() {
					b.log("discovery: IPv6 multicast failed: " + err.Error())
				}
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
	if b.conn6 != nil {
		b.conn6.Close()
		b.conn6 = nil
	}
	b.mu.Unlock()
}

// broadcastAddrs 返回 IPv4 子网广播及带 Zone 的 IPv6 链路本地 All-Nodes 组播。
func broadcastAddrs(port int) (addrs4, addrs6 []*net.UDPAddr) {
	seen := make(map[string]struct{})

	ifaces, err := net.Interfaces()
	if err == nil {
		for _, iface := range ifaces {
			if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 || iface.Flags&net.FlagMulticast == 0 {
				continue
			}
			key6 := iface.Name
			if _, dup := seen["6/"+key6]; !dup {
				seen["6/"+key6] = struct{}{}
				addrs6 = append(addrs6, &net.UDPAddr{IP: net.ParseIP("ff02::1"), Port: port, Zone: strconv.Itoa(iface.Index)})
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
				seen["4/"+key] = struct{}{}
				addrs4 = append(addrs4, &net.UDPAddr{IP: bcast, Port: port})
			}
		}
	}

	if len(addrs4) == 0 {
		addrs4 = append(addrs4, &net.UDPAddr{IP: net.IPv4bcast, Port: port})
	}
	return addrs4, addrs6
}
