package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/netip"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing/common/buf"
	M "github.com/sagernet/sing/common/metadata"
)

type loopDatagram struct {
	data    string
	address M.Socksaddr
}
type loopApp struct {
	dst     M.Socksaddr
	request string
	sent    bool
	stop    chan struct{}
	once    sync.Once
	reply   chan loopDatagram
}

func (a *loopApp) ReadPacket(b *buf.Buffer) (M.Socksaddr, error) {
	if !a.sent {
		a.sent = true
		_, err := b.Write([]byte(a.request))
		return a.dst, err
	}
	<-a.stop
	return M.Socksaddr{}, io.EOF
}
func (a *loopApp) WritePacket(b *buf.Buffer, dst M.Socksaddr) error {
	defer b.Release()
	select {
	case a.reply <- loopDatagram{string(b.Bytes()), dst}:
		return nil
	case <-a.stop:
		return net.ErrClosed
	}
}
func (a *loopApp) Close() error                     { a.once.Do(func() { close(a.stop) }); return nil }
func (a *loopApp) LocalAddr() net.Addr              { return &net.UDPAddr{IP: net.IPv4(172, 19, 0, 1), Port: 30099} }
func (a *loopApp) SetDeadline(time.Time) error      { return nil }
func (a *loopApp) SetReadDeadline(time.Time) error  { return nil }
func (a *loopApp) SetWriteDeadline(time.Time) error { return nil }

// Check routing on actual entries from the domestic IP table. Substitute
// both addresses with local listeners *after* classification. Public IPs
// must never receive any test packets, even on an unexpected route.
func prepareLoopFamily(t *testing.T, s *session, good6, dual, prefer6 bool, host string, port uint16, proto string, round int) M.Socksaddr {
	t.Helper()
	v4 := netip.MustParseAddr("223.5.5.5")
	v6 := netip.MustParseAddr("2400:3200::1")
	s.policy.classify.lookup = func(ctx context.Context, h string) (addressAnswer, error) {
		addrs := []netip.Addr{v4, v6}
		if round%2 != 0 {
			addrs[0], addrs[1] = addrs[1], addrs[0]
		}
		return addressAnswer{addrs, time.Minute}, nil
	}
	s.policy.resetNetwork(request{Generation: int64(2 + round), IPv4: dual || !good6, IPv6: dual || good6})
	fake, err := s.fake.Create(host, prefer6)
	if err != nil {
		t.Fatal(err)
	}
	dst := M.SocksaddrFrom(fake, port)
	k, meta, close := s.selectFlow(M.Socksaddr{}, dst, proto, nil)
	if close != nil {
		close(nil)
	}
	n := 1
	if dual {
		n = 2
	}
	first6 := good6
	if dual {
		first6 = prefer6
	}
	if k != s.direct || !meta.FakeIP || meta.OriginDestination != dst || len(meta.DestinationAddresses) != n || meta.Destination.Addr.Is6() != first6 {
		t.Fatalf("bad family selection %+v", meta)
	}
	cache := s.policy.network.Load().cache
	entry := cache.entry(host)
	entry.mu.Lock()
	for i, addr := range entry.ips {
		if addr.Is6() {
			entry.ips[i] = netip.IPv6Loopback()
		} else {
			entry.ips[i] = netip.MustParseAddr("127.0.0.1")
		}
	}
	entry.mu.Unlock()
	// On expiration, the fixture must not look up a public destination again.
	cache.lookup = func(context.Context, string) (addressAnswer, error) { return addressAnswer{}, net.ErrClosed }
	k, meta, close = s.selectFlow(M.Socksaddr{}, dst, proto, nil)
	if close != nil {
		close(nil)
	}
	if k != s.direct || len(meta.DestinationAddresses) != n || !meta.Destination.Addr.IsLoopback() {
		t.Fatal("non-loopback rejected")
	}
	for _, a := range meta.DestinationAddresses {
		if !a.IsLoopback() {
			t.Fatal("non-loopback alternative")
		}
	}
	return dst
}

func loopTCP(t *testing.T, s *session, good6, dual, prefer6 bool, round int) time.Duration {
	t.Helper()
	family, where := "tcp4", "127.0.0.1:0"
	if good6 {
		family = "tcp6"
		where = "[::1]:0"
	}
	server, err := net.Listen(family, where)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	port := uint16(server.Addr().(*net.TCPAddr).Port)
	host := fmt.Sprintf("tcp-%t-%t-%t-%d.loop-rain.example", good6, dual, prefer6, round)
	dst := prepareLoopFamily(t, s, good6, dual, prefer6, host, port, "tcp", round)
	req := fmt.Sprintf("tcp-%05d", round)
	ok := make(chan bool, 1)
	go func() {
		c, e := server.Accept()
		if e != nil {
			ok <- false
			return
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(3 * time.Second))
		data := make([]byte, len(req))
		_, e = io.ReadFull(c, data)
		if e != nil || string(data) != req {
			ok <- false
			return
		}
		_, e = io.WriteString(c, "ack."+req)
		ok <- e == nil
	}()
	start := time.Now()
	c, peer := net.Pipe()
	defer c.Close()
	c.SetDeadline(start.Add(4 * time.Second))
	closed := make(chan error, 1)
	go s.NewConnectionEx(context.Background(), peer, M.ParseSocksaddr("172.19.0.1:30099"), dst, func(e error) { closed <- e })
	if _, e := io.WriteString(c, req); e != nil {
		t.Fatal("send", e, host)
	}
	reply := make([]byte, len(req)+4)
	if _, e := io.ReadFull(c, reply); e != nil || string(reply) != "ack."+req || !<-ok {
		t.Fatal("reply", e, host, string(reply))
	}
	duration := time.Since(start)
	c.Close()
	select {
	case <-closed:
	case <-time.After(3 * time.Second):
		t.Fatal("TCP remained open")
	}
	return duration
}

func loopUDP(t *testing.T, s *session, good6, dual, prefer6 bool, round int) time.Duration {
	t.Helper()
	family, where, alternate, other := "udp4", "127.0.0.1:0", "udp6", "::1"
	if good6 {
		family = "udp6"
		where = "[::1]:0"
		alternate = "udp4"
		other = "127.0.0.1"
	}
	server, err := net.ListenPacket(family, where)
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	port := uint16(server.LocalAddr().(*net.UDPAddr).Port)
	silent, err := net.ListenPacket(alternate, net.JoinHostPort(other, fmt.Sprint(port)))
	if err != nil {
		t.Fatal(err)
	}
	defer silent.Close()
	host := fmt.Sprintf("udp-%t-%t-%t-%d.loop-rain.example", good6, dual, prefer6, round)
	dst := prepareLoopFamily(t, s, good6, dual, prefer6, host, port, "udp", round)
	req := fmt.Sprintf("udp-%05d", round)
	app := &loopApp{dst: dst, request: req, stop: make(chan struct{}), reply: make(chan loopDatagram, 1)}
	defer app.Close()
	closed := make(chan error, 1)
	start := time.Now()
	go s.NewPacketConnectionEx(context.Background(), app, M.ParseSocksaddr("172.19.0.1:30099"), dst, func(e error) { closed <- e })
	responder := server
	expectSilent := dual && prefer6 != good6
	if expectSilent {
		responder = silent
	}
	responder.SetReadDeadline(start.Add(2 * time.Second))
	var b [100]byte
	n, remote, e := responder.ReadFrom(b[:])
	if e != nil || string(b[:n]) != req {
		select {
		case why := <-closed:
			t.Fatalf("UDP ended: %v on %s", why, host)
		default:
		}
		t.Fatalf("UDP not received at expected family %s: %v", host, e)
	}
	if expectSilent {
		server.SetReadDeadline(time.Now().Add(45 * time.Millisecond))
		if _, _, err = server.ReadFrom(b[:]); err == nil {
			t.Fatal("unsafe replay of arbitrary UDP")
		}
		select {
		case <-app.reply:
			t.Fatal("false UDP reply")
		default:
		}
	} else {
		if _, e = responder.WriteTo([]byte("ack."+req), remote); e != nil {
			t.Fatal(e)
		}
		select {
		case v := <-app.reply:
			if v.data != "ack."+req || v.address != dst {
				t.Fatal("wrong reverse map", v, dst)
			}
		case <-time.After(2 * time.Second):
			t.Fatal("no UDP response", host)
		}
	}
	duration := time.Since(start)
	app.Close()
	select {
	case <-closed:
	case <-time.After(3 * time.Second):
		t.Fatal("UDP remained open")
	}
	return duration
}

func TestApplicationDualLoop(t *testing.T) {
	for _, good6 := range []bool{false, true} {
		for _, scenario := range []string{"only", "preferred", "alternate"} {
			for _, proto := range []string{"tcp", "udp"} {
				t.Run(fmt.Sprintf("%s/live6=%t/%s", proto, good6, scenario), func(t *testing.T) {
					s, e := profile(2, nil, nil)
					if e != nil {
						t.Fatal(e)
					}
					defer s.Close()
					s.policy.mode.Store(0)
					s.observer = newObserver("op", 0, 1, 91)
					dual := scenario != "only"
					prefer6 := good6
					if scenario != "preferred" {
						prefer6 = !good6
					}
					silent := dual && good6 != prefer6 && proto == "udp"
					for round := range 30 {
						var elapsed time.Duration
						if proto == "tcp" {
							elapsed = loopTCP(t, s, good6, dual, prefer6, round)
						} else {
							elapsed = loopUDP(t, s, good6, dual, prefer6, round)
						}
						if s.observer.active.Load() != 0 {
							t.Fatal("active flows not released")
						}
						var end sample
						for len(s.observer.queue) > 0 {
							end = <-s.observer.queue
						}
						if end.event == nil || end.event.path != "direct" || (silent && end.down > 0) || (!silent && end.down == 0) {
							t.Fatal("incorrect final evidence", end)
						}
						t.Logf("family=%s live6=%t scenario=%s round=%d us=%d up=%d down=%d complete=%t", proto, good6, scenario, round, elapsed.Microseconds(), end.up, end.down, !silent)
					}
				})
			}
		}
	}
}
