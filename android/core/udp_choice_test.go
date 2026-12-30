package main

import (
	"context"
	"fmt"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	"net"
	"net/netip"
	"os"
	"testing"
	"time"
)

func testPair(port uint16) adapter.InboundContext {
	v4 := netip.MustParseAddr("192.0.2.10")
	v6 := netip.MustParseAddr("2001:db8::40")
	return adapter.InboundContext{Network: "udp", FakeIP: true, Source: M.ParseSocksaddr("172.19.0.1:54321"),
		Destination: M.SocksaddrFrom(v4, port), OriginDestination: M.SocksaddrFrom(netip.MustParseAddr("198.18.0.1"), port),
		DestinationAddresses: []netip.Addr{v4, netip.MustParseAddr("192.0.2.20"), v6}}
}

func TestUDPNeverReplaysOrChangesAnotherRoute(t *testing.T) {
	for round := 0; round < 100; round++ {
		now := time.Unix(10000+int64(round), 0)
		port := uint16(400 + round)
		o := newObserver("a", 0, 1, 1)
		m := testPair(port)
		first := o.chooseUDP(&m, now)
		if first == nil || first.other {
			t.Fatal("first flow changed")
		}
		// Just selecting a route is not evidence of traffic.
		try := func(offset time.Duration, src uint16, mutate func(*adapter.InboundContext), wantAlt bool) *udpChoice {
			p := testPair(port)
			p.Source.Port = src
			if mutate != nil {
				mutate(&p)
			}
			old := p.Destination
			chosen := o.chooseUDP(&p, now.Add(offset))
			if wantAlt {
				if chosen == nil || !chosen.other || p.Destination.Addr != netip.MustParseAddr("2001:db8::40") ||
					p.DestinationAddresses[0] != p.Destination.Addr || p.DestinationAddresses[1] != old.Addr ||
					p.DestinationAddresses[2] != netip.MustParseAddr("192.0.2.20") || p.Destination.Port != port ||
					p.OriginDestination != m.OriginDestination {
					t.Fatalf("invalid %v", p)
				}
			} else if (chosen != nil && chosen.other) || p.Destination != old {
				t.Fatal("unwanted change")
			}
			return chosen
		}
		try(4*time.Second, 2000, nil, false)
		first.sent(now.Add(5 * time.Second))
		try(8*time.Second-time.Nanosecond, 2000, nil, false)
		try(8*time.Second, 54321, nil, false)
		for _, change := range []func(*adapter.InboundContext){
			func(p *adapter.InboundContext) { p.Network = "tcp" },
			func(p *adapter.InboundContext) { p.FakeIP = false },
			func(p *adapter.InboundContext) { p.DestinationAddresses = p.DestinationAddresses[:2] },
			func(p *adapter.InboundContext) { p.Destination.Port++; p.OriginDestination.Port++ },
			func(p *adapter.InboundContext) { p.OriginDestination.Addr = netip.MustParseAddr("198.18.0.101") },
			func(p *adapter.InboundContext) { p.DestinationAddresses[2] = netip.MustParseAddr("2001:db8::4") },
			func(p *adapter.InboundContext) {
				p.Destination.Addr = netip.Addr{}
				p.Destination.Fqdn = "node.example"
			},
			func(p *adapter.InboundContext) { p.Source.Port = 0 },
		} {
			try(8*time.Second, 2000, change, false)
		}
		alt := try(8*time.Second, 2000, nil, true)
		try(9*time.Second, 2001, nil, false)
		alt.sent(now.Add(10 * time.Second))
		alt.received()
		try(11*time.Second, 2002, nil, true)
		first.received()
		try(12*time.Second, 2003, nil, false)
		if !m.Destination.Addr.Is4() || !m.DestinationAddresses[0].Is4() {
			t.Fatal("first flow mutated")
		}
		o.identify("b", 0, 2, 1)
		alt.received()
		fresh := try(14*time.Second, 2000, nil, false)
		if fresh.record == alt.record {
			t.Fatal("stale owner retained")
		}
		fresh.sent(now.Add(15 * time.Second))
		try(44*time.Second, 2003, nil, false)
		if len(o.udp) != 1 {
			t.Fatal("retired key was not replaced")
		}
	}
}

func TestUDPBoundedPerNetwork(t *testing.T) {
	o := newObserver("origin", 0, 1, 1)
	now := time.Now()
	for i := range 2048 {
		dst := testPair(uint16(i + 1))
		hint := o.chooseUDP(&dst, now)
		if (hint != nil) != (i < udpChoiceLimit) {
			t.Fatal(i)
		}
	}
	if len(o.udp) != udpChoiceLimit {
		t.Fatal(len(o.udp))
	}
	p := testPair(65000)
	if o.chooseUDP(&p, now.Add(udpWindow)) == nil || len(o.udp) != 1 {
		t.Fatal("expiry")
	}
	o.identify("reset", 0, 2, 0)
	if len(o.udp) > 0 {
		t.Fatal("state left after change")
	}
}

func runNewUDPAttempt(t *testing.T, s *session, good6 bool, round int) {
	t.Helper()
	side, at, other, addr := "udp4", "127.0.0.1:0", "udp6", "::1"
	why := "retry4"
	if good6 {
		side, at, other, addr, why = "udp6", "[::1]:0", "udp4", "127.0.0.1", "retry6"
	}
	good, e := net.ListenPacket(side, at)
	if e != nil {
		t.Fatal(e)
	}
	defer good.Close()
	port := uint16(good.LocalAddr().(*net.UDPAddr).Port)
	silent, e := net.ListenPacket(other, net.JoinHostPort(addr, fmt.Sprint(port)))
	if e != nil {
		t.Fatal(e)
	}
	defer silent.Close()
	name := fmt.Sprintf("udp-alt-%t-%d.loop-rain.example", good6, round)
	dst := prepareLoopFamily(t, s, good6, true, !good6, name, port, "udp", round)
	after := make(chan error, 2)
	startFlow := func(token string, source uint16) *loopApp {
		conn := &loopApp{dst: dst, request: token, stop: make(chan struct{}), reply: make(chan loopDatagram, 1)}
		go s.NewPacketConnectionEx(context.Background(), conn, M.SocksaddrFrom(netip.MustParseAddr("172.19.0.1"), source), dst, func(e error) { after <- e })
		return conn
	}
	token1, token2 := fmt.Sprintf("a-%d", round), fmt.Sprintf("b-%d", round)
	a := startFlow(token1, 31001)
	defer a.Close()
	b := make([]byte, 96)
	silent.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, e := silent.ReadFrom(b)
	if e != nil || string(b[:n]) != token1 {
		t.Fatal(n, e)
	}
	begin := time.Now()
	// No copy or preflight is permitted before an independent second request.
	good.SetReadDeadline(begin.Add(udpQuiet + 100*time.Millisecond))
	if n, _, e = good.ReadFrom(b); e == nil || n != 0 {
		t.Fatal("unexpected UDP content on alternate")
	}
	if err, ok := e.(net.Error); !ok || !err.Timeout() {
		t.Fatal(e)
	}
	second := time.Now()
	c := startFlow(token2, 31002)
	defer c.Close()
	good.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, remote, e := good.ReadFrom(b)
	if e != nil || string(b[:n]) != token2 {
		t.Fatal("no distinct second request", n, e)
	}
	if _, e := good.WriteTo([]byte("ack."+token2), remote); e != nil {
		t.Fatal(e)
	}
	select {
	case r := <-c.reply:
		if r.address != dst || r.data != "ack."+token2 {
			t.Fatal("wrong mapped response")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("response absent")
	}
	firstByte := time.Since(second)
	select {
	case <-a.reply:
		t.Fatal("unobserved response reported")
	default:
	}
	for _, conn := range []net.PacketConn{good, silent} {
		conn.SetReadDeadline(time.Now().Add(20 * time.Millisecond))
		if _, _, e = conn.ReadFrom(b); e == nil {
			t.Fatal("replayed UDP")
		}
	}
	a.Close()
	c.Close()
	for range 2 {
		select {
		case <-after:
		case <-time.After(2 * time.Second):
			t.Fatal("unclosed flow")
		}
	}
	if s.observer.active.Load() != 0 {
		t.Fatal("unreleased flows")
	}
	gotQuiet, gotNew := false, false
	for len(s.observer.queue) != 0 {
		r := <-s.observer.queue
		if r.event.path != "direct" || r.event.host != name {
			t.Fatal("wrong path", r)
		}
		if r.event.why == why && r.down > 0 {
			gotNew = true
		}
		if r.event.why == "classified" && r.down == 0 && r.up > 0 {
			gotQuiet = true
		}
	}
	if !gotQuiet || !gotNew || s.observer.flags() != 0 {
		t.Fatal(gotQuiet, gotNew, s.observer.flags())
	}
	t.Logf("udp_reselect live6=%t round=%d primaryNoReply=1 newResponse=1 duplicate=0 nodeSwitch=0 firstUS=%d elapsedMS=%d", good6, round, firstByte.Microseconds(), time.Since(begin).Milliseconds())
}
func TestNewUDPFlowMayUseOtherFamily(t *testing.T) {
	n := 1
	if os.Getenv("RAIN_UDP_STUDY") == "full" {
		n = 30
	}
	for _, good := range []bool{false, true} {
		t.Run(fmt.Sprint("live6=", good), func(t *testing.T) {
			s, e := profile(2, nil, nil)
			if e != nil {
				t.Fatal(e)
			}
			defer s.Close()
			s.policy.mode.Store(0)
			s.observer = newObserver("udp", 0, 1, 10)
			for i := range n {
				runNewUDPAttempt(t, s, good, i)
			}
		})
	}
}
