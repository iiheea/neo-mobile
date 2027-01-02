package main

import (
	"context"
	"encoding/binary"
	"io"
	"net"
	"net/netip"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/buf"
	B "github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

// VpnService publishes these two DNS endpoints inside the TUN. Port 53
// is handled above the outbound router. Other ports (including TLS probes
// on 853) must never fall through to a physical LAN or a proxy.
var tunnelDNS4 = netip.MustParseAddr("172.19.0.2")
var tunnelDNS6 = netip.MustParseAddr("fdfe:dcba:9876::2")

func tunnelDNS(ip netip.Addr, prefix netip.Prefix) bool {
	if !ip.IsValid() {
		return false
	}
	ip = ip.Unmap()
	if ip.Is4() {
		return ip == tunnelDNS4
	}
	return ip.WithZone("") == tunnelDNS6 || translatedAddress(ip, nat64) == tunnelDNS4 || translatedAddress(ip, prefix) == tunnelDNS4
}

func (s *session) reservedDNS(ip netip.Addr) bool {
	var prefix netip.Prefix
	if link := s.policy.network.Load(); link != nil {
		prefix = link.custom
	}
	return tunnelDNS(ip, prefix)
}

var _ tun.Handler = (*session)(nil)
var upCounter = []*atomic.Int64{&uploaded}
var downCounter = []*atomic.Int64{&downloaded}

func (s *session) JudgeFlow(proto uint8, source, dest netip.AddrPort, first []byte) tun.FlowVerdict {
	if proto == 17 && dest.Port() == 53 {
		return tun.FlowVerdict{Action: tun.ActionHijackDNS}
	}
	return tun.FlowVerdict{Action: tun.ActionAccept}
}
func (s *session) NewDNSPacket(packet []byte, src, dst M.Socksaddr, w N.PacketWriter) {
	data := append([]byte(nil), packet...)
	go func() {
		if response := s.query(data, false); len(response) > 0 {
			w.WritePacket(buf.As(response), dst)
		}
	}()
}
func (s *session) dnsStream(c net.Conn) error {
	var length [2]byte
	for {
		c.SetDeadline(time.Now().Add(15 * time.Second))
		if _, e := io.ReadFull(c, length[:]); e != nil {
			return e
		}
		packet := make([]byte, binary.BigEndian.Uint16(length[:]))
		if _, e := io.ReadFull(c, packet); e != nil {
			return e
		}
		reply := s.query(packet, true)
		if len(reply) == 0 || len(reply) > 65535 {
			return invalid
		}
		binary.BigEndian.PutUint16(length[:], uint16(len(reply)))
		if _, e := c.Write(append(length[:], reply...)); e != nil {
			return e
		}
	}
}

// On IPv6-only networks a client can synthesize a NAT64 destination from
// one of our virtual A answers. Apply the same ownership check before
// selecting any outbound, even in direct mode. Keep ordinary IPs unchanged.
func (s *session) virtualAddress(ip netip.Addr) netip.Addr {
	if !ip.Is6() || s.fake.Contains(ip) {
		return ip
	}
	if state := s.policy.network.Load(); state != nil {
		if mapped := translatedAddress(ip, state.custom); s.fake.Contains(mapped) {
			return mapped
		}
	}
	if mapped := translatedAddress(ip, nat64); s.fake.Contains(mapped) {
		return mapped
	}
	return ip
}

type routeNote struct{ host, reason string }

// Pin the chosen box from the first packet until sing-box calls onClose.
// The embedded router owns both directions of relay, including Vision and UDP NAT.
func (s *session) routeFlow(src, dst M.Socksaddr, network, serverName string, note *routeNote, onClose N.CloseHandlerFunc) (*kernel, adapter.InboundContext, N.CloseHandlerFunc) {
	meta := adapter.InboundContext{Inbound: "Rain", InboundType: "tun", Source: src, Destination: dst, Network: network}
	if s.reservedDNS(dst.Addr) {
		return nil, meta, onClose
	}
	target := flowTarget{DstIP: dst.Addr, NetWork: network}
	if virtual := s.virtualAddress(dst.Addr); s.fake.Store().Contains(virtual) {
		host, ok := s.fake.Store().Lookup(virtual)
		if !ok {
			return nil, meta, onClose
		}
		target.Host = host
		target.DstIP = netip.Addr{}
		target.Fake = true
		target.Prefer6 = dst.Addr.Is6()
		meta.OriginDestination = dst
		meta.FakeIP = true
	} else if serverName != "" && network == "tcp" && s.publicTLS(dst) {
		// Recheck the mode and address after reading the header. Preserve
		// the app's real destination if direct mode or a LAN route wins.
		target.Host = serverName
	}
	originalHost := target.Host
	name, reason := s.policy.match(&target)
	if note != nil && target.Fake {
		*note = routeNote{originalHost, reason}
	}
	if name == "BLOCK" {
		return nil, meta, onClose
	}
	if target.Fake {
		if target.DstIP.IsValid() {
			meta.Destination = M.SocksaddrFrom(target.DstIP, dst.Port)
			meta.DestinationAddresses = target.Addresses
		} else {
			meta.Destination = M.Socksaddr{Fqdn: target.Host, Port: dst.Port}
		}
	}
	if name == "DIRECT" {
		return s.direct, meta, onClose
	}
	if !target.Fake && target.Host != "" {
		meta.OriginDestination = dst
		meta.Domain = target.Host
		meta.Destination = M.Socksaddr{Fqdn: target.Host, Port: dst.Port}
	}
	e := s.proxy.acquire()
	k, ok := e.p.(*kernel)
	if !ok {
		e.release()
		return nil, meta, onClose
	}
	return k, meta, N.OnceClose(func(err error) {
		if onClose != nil {
			onClose(err)
		}
		e.release()
	})
}
func (s *session) observedRoute(epoch int64, start time.Time, k *kernel, meta adapter.InboundContext, note routeNote, choice *udpChoice, done N.CloseHandlerFunc) (*observation, N.CloseHandlerFunc) {
	if s.observer == nil {
		return nil, done
	}
	host := ""
	why := "ip"
	if meta.Domain != "" {
		host, why = meta.Domain, "tls"
	} else if meta.FakeIP {
		host, why = note.host, note.reason
	}
	path := "node"
	if k == nil {
		path = "reject"
		why = "unmapped"
		if !meta.FakeIP && s.reservedDNS(meta.Destination.Addr) {
			why = "tundns"
		}
	} else if k == s.direct {
		path = "direct"
	}
	if k != nil && s.policy.mode.Load() != 0 {
		why = "mode"
	}
	if choice != nil && choice.other {
		why = "retry4"
		if meta.Destination.Addr.Is6() {
			why = "retry6"
		}
	}
	f, close := s.observeAt(epoch, start, meta, path, why, host, done)
	if f != nil {
		f.udp = choice
	}
	return f, close
}

func (s *session) selectObserved(src, dst M.Socksaddr, proto string, done N.CloseHandlerFunc) (*kernel, adapter.InboundContext, *observation, N.CloseHandlerFunc) {
	return s.selectObservedAt(s.capture(), time.Now(), src, dst, proto, "", done)
}

// A classification may still be waiting on DNS when the route is changed.
// Take a reference first, then verify its owner without blocking a switch on
// that lookup. Only one final close callback belongs to the application.
func (s *session) selectObservedAt(epoch int64, start time.Time, src, dst M.Socksaddr, proto, serverName string, done N.CloseHandlerFunc) (*kernel, adapter.InboundContext, *observation, N.CloseHandlerFunc) {
	o := s.observer
	if o == nil {
		k, meta, close := s.routeFlow(src, dst, proto, serverName, nil, done)
		return k, meta, nil, close
	}
	for range 3 {
		owner := o.identity.Load()
		var note routeNote
		k, meta, release := s.routeFlow(src, dst, proto, serverName, &note, nil)
		o.guard.Lock()
		if owner != o.identity.Load() {
			o.guard.Unlock()
			if release != nil {
				release(nil)
			}
			continue
		}
		tail := done
		if release != nil {
			tail = func(err error) {
				release(err)
				if done != nil {
					done(err)
				}
			}
		}
		var choice *udpChoice
		if proto == "udp" && k != nil && k == s.direct && owner.mode == 0 {
			choice = o.chooseUDP(&meta, time.Now())
		}
		f, close := s.observedRoute(epoch, start, k, meta, note, choice, tail)
		o.guard.Unlock()
		return k, meta, f, close
	}
	meta := adapter.InboundContext{Inbound: "Rain", InboundType: "tun", Source: src, Destination: dst, Network: proto}
	f, close := s.observeAt(epoch, start, meta, "reject", "unmapped", "", done)
	return nil, meta, f, close
}
func (s *session) NewConnectionEx(ctx context.Context, c net.Conn, src, dst M.Socksaddr, done N.CloseHandlerFunc) {
	if dst.Port == 53 {
		err := s.dnsStream(c)
		c.Close()
		if done != nil {
			done(err)
		}
		return
	}
	// Pin the log epoch before reading any bytes, even if capture starts
	// during a slow handshake. Include the look-ahead in flow timing.
	epoch, start := s.capture(), time.Now()
	c, serverName := s.serviceHint(ctx, c, dst)
	k, meta, f, done := s.selectObservedAt(epoch, start, src, dst, "tcp", serverName, done)
	if k == nil {
		N.CloseOnHandshakeFailure(c, done, invalid)
		return
	}
	var in net.Conn
	if f == nil {
		in = B.NewInt64CounterConn(c, upCounter, downCounter)
	} else {
		in = B.NewCounterConn(c, []N.CountFunc{f.sent}, []N.CountFunc{f.received})
	}
	k.Router().RouteConnectionEx(ctx, in, meta, done)
}
func (s *session) NewPacketConnectionEx(ctx context.Context, c N.PacketConn, src, dst M.Socksaddr, done N.CloseHandlerFunc) {
	k, meta, f, done := s.selectObserved(src, dst, "udp", done)
	if k == nil {
		N.CloseOnHandshakeFailure(c, done, invalid)
		return
	}
	var in N.PacketConn
	if f == nil {
		in = B.NewInt64CounterPacketConn(c, upCounter, nil, downCounter, nil)
	} else {
		delivery := &packetDelivery{PacketConn: B.NewCounterPacketConn(c, []N.CountFunc{f.sent}, []N.CountFunc{f.received}), done: done}
		in, done = delivery, delivery.finish
	}
	k.Router().RoutePacketConnectionEx(ctx, in, meta, done)
}
