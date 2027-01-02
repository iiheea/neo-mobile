package main

import (
	"context"
	"encoding/base64"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"

	D "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

// Fixtures with no TLS handshake exercise the DNS/IP-only path.
func (s *session) selectFlow(src, dst M.Socksaddr, network string, done N.CloseHandlerFunc) (*kernel, adapter.InboundContext, N.CloseHandlerFunc) {
	return s.routeFlow(src, dst, network, "", nil, done)
}

func TestPhysicalDNS(t *testing.T) {
	a, b := physicalDNS([]string{"fdfe:dcba:9876::2", "172.19.0.2", "bad", "2001:db8::1", "192.168.1.1", "192.168.1.1"})
	if a != "192.168.1.1" || b != "2001:db8::1" {
		t.Fatal(a, b)
	}
	if a, b = physicalDNS([]string{"2001:db8::1"}); a != "2001:db8::1" || b != "" {
		t.Fatal(a, b)
	}
}

func TestSessionDNSAndUDPFlowOwnership(t *testing.T) {
	n, err := outbound("trojan://test@127.0.0.1:8443")
	if err != nil {
		t.Fatal(err)
	}
	s, err := profile(0, n, []string{"127.0.0.1"})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	src := M.ParseSocksaddr("172.19.0.1:32300")
	for _, family := range []uint16{D.TypeA, D.TypeAAAA} {
		msg := new(D.Msg).SetQuestion("www.instagram.com.", family)
		payload, _ := msg.Pack()
		reply := new(D.Msg)
		if err := reply.Unpack(s.query(payload, false)); err != nil || reply.Id != msg.Id || len(reply.Answer) != 1 {
			t.Fatal(err)
		}
		var addr netip.Addr
		switch r := reply.Answer[0].(type) {
		case *D.A:
			addr = netip.MustParseAddr(r.A.String())
		case *D.AAAA:
			addr = netip.MustParseAddr(r.AAAA.String())
		}
		for _, port := range []uint16{443, 8443} {
			dst := M.SocksaddrFrom(addr, port)
			k, m, done := s.selectFlow(src, dst, "udp", nil)
			if k == nil || k == s.direct || m.Destination.Fqdn != "www.instagram.com" || m.Destination.Port != port || m.OriginDestination != dst || !m.FakeIP {
				t.Fatal(m.Destination)
			}
			done(nil)
			done(nil)
		}
	}
	if s.proxy.active.refs.Load() != 1 {
		t.Fatal("leaked or underflowed UDP owner")
	}
	if k, _, _ := s.selectFlow(src, M.ParseSocksaddr("223.5.5.5:123"), "udp", nil); k != s.direct {
		t.Fatal("domestic flow reused proxy")
	}
	if k, _, _ := s.selectFlow(src, M.ParseSocksaddr("198.18.254.253:443"), "udp", nil); k != nil {
		t.Fatal("unmapped fake IP forwarded")
	}
}

func TestSingBoxRouterCarriesStreamAndCountsOnce(t *testing.T) {
	s, err := profile(2, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	l, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	go func() {
		c, e := l.Accept()
		if e != nil {
			return
		}
		defer c.Close()
		io.CopyN(c, c, 20000)
	}()
	c, peer := net.Pipe()
	defer c.Close()
	c.SetDeadline(time.Now().Add(3 * time.Second))
	start := readTotals()
	done := make(chan error, 1)
	go s.NewConnectionEx(context.Background(), peer, M.ParseSocksaddr("172.19.0.1:31000"), M.ParseSocksaddr(l.Addr().String()), func(e error) { done <- e })
	go c.Write(make([]byte, 20000))
	if _, e := io.CopyN(io.Discard, c, 20000); e != nil {
		t.Fatal(e)
	}
	c.Close()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("router did not close")
	}
	end := readTotals()
	if end.up-start.up != 20000 || end.down-start.down != 20000 {
		t.Fatal(start, end)
	}
}

func TestBoxProtocolImports(t *testing.T) {
	const id = "38d247a8-4ca2-4e6e-a697-e885762f5096"
	for protocol, raw := range map[string]string{
		"vless":     "vless://" + id + "@127.0.0.1:443?type=ws&host=example.com&path=%2Ftest&security=tls&sni=example.com",
		"vision":    "vless://" + id + "@127.0.0.1:443?type=tcp&security=reality&flow=xtls-rprx-vision&pbk=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&sid=00123456&sni=example.com&fp=chrome",
		"vmess":     "vmess://" + base64.StdEncoding.EncodeToString([]byte(`{"add":"127.0.0.1","port":"443","id":"`+id+`","net":"grpc","path":"xyz","tls":"tls","sni":"example.com"}`)),
		"ss":        "ss://" + base64.RawURLEncoding.EncodeToString([]byte("aes-128-gcm:example")) + "@127.0.0.1:443",
		"tuic":      "tuic://" + id + ":password@127.0.0.1:443?congestion_control=cubic&udp_relay_mode=native&sni=example.com&alpn=h3",
		"hysteria2": "hy2://password@127.0.0.1:443?sni=example.com&obfs=salamander&obfs-password=example",
		"hysteria":  `{"type":"hysteria","server":"127.0.0.1","port":443,"auth-str":"test","up":5,"down":15,"sni":"example.com"}`,
		"trojan":    "trojan://pass%3Aword@127.0.0.1:443?sni=example.com",
		"anytls":    "anytls://test@127.0.0.1:443?sni=example.com",
		"http":      `{"type":"http","server":"127.0.0.1","port":8080}`,
		"socks":     "socks5://user:pass@127.0.0.1:1080",
	} {
		t.Run(protocol, func(t *testing.T) {
			node, e := outbound(raw)
			if e != nil {
				t.Fatal(e)
			}
			k, e := buildBox(node, nil, false)
			if e != nil {
				t.Fatal(e)
			}
			defer k.Close()
			if k.out.Tag() != "RainNode" || k.out.Type() != node["type"] || inspect(raw) != 0 {
				t.Fatal("wrong outbound")
			}
		})
	}
}
