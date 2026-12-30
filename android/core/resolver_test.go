package main

import (
	"context"
	D "github.com/miekg/dns"
	M "github.com/sagernet/sing/common/metadata"
	"net"
	"testing"
	"time"
)

func TestPhysicalSecondResolverForDial(t *testing.T) {
	first, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer first.Close()
	port := first.LocalAddr().(*net.UDPAddr).Port
	second, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 2), Port: port})
	if err != nil {
		t.Fatal(err)
	}
	defer second.Close()

	dnsServer := &D.Server{PacketConn: second, Handler: D.HandlerFunc(func(w D.ResponseWriter, q *D.Msg) {
		reply := new(D.Msg).SetReply(q)
		if q.Question[0].Qtype == D.TypeA {
			reply.Answer = []D.RR{&D.A{Hdr: D.RR_Header{Name: q.Question[0].Name, Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 30}, A: net.IPv4(127, 0, 0, 1)}}
		}
		_ = w.WriteMsg(reply)
	})}
	go dnsServer.ActivateAndServe()
	defer dnsServer.Shutdown()
	dst, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer dst.Close()
	k, err := buildBoxAt(nil, "127.0.0.1", "127.0.0.2", uint16(port), false)
	if err != nil {
		t.Fatal(err)
	}
	defer k.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 1400*time.Millisecond)
	defer cancel()
	start := time.Now()
	c, err := k.DialContext(ctx, M.Socksaddr{Fqdn: "rain.test", Port: uint16(dst.Addr().(*net.TCPAddr).Port)})
	if err != nil {
		t.Fatalf("secondary DNS not used for direct dial after %s: %v", time.Since(start), err)
	}
	c.Close()
	t.Logf("direct dial via secondary: %s", time.Since(start))
}

// Use a real socket even for negative responses: multiple outstanding
// A/AAAA lookups must not consume another question's reply.
func TestPhysicalResolverFastAndNegative(t *testing.T) {
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer pc.Close()
	port := pc.LocalAddr().(*net.UDPAddr).Port
	standby, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 2), Port: port})
	if err != nil {
		t.Fatal(err)
	}
	defer standby.Close()
	srv := &D.Server{PacketConn: pc, Handler: D.HandlerFunc(func(w D.ResponseWriter, q *D.Msg) {
		result := new(D.Msg).SetReply(q)
		if q.Question[0].Name == "missing.test." {
			result.Rcode = D.RcodeNameError
		}
		_ = w.WriteMsg(result)
	})}
	go srv.ActivateAndServe()
	defer srv.Shutdown()
	k, err := buildBoxAt(nil, "127.0.0.1", "127.0.0.2", uint16(port), false)
	if err != nil {
		t.Fatal(err)
	}
	defer k.Close()
	tr, ok := k.servers.Transport("bootstrap")
	if !ok {
		t.Fatal("bootstrap missing")
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	for _, host := range []string{"missing.test.", "empty.test."} {
		q := new(D.Msg).SetQuestion(host, D.TypeAAAA)
		reply, err := tr.Exchange(ctx, q)
		if err != nil || reply == nil || (reply.Rcode == D.RcodeNameError) != (host == "missing.test.") {
			t.Fatal(host, reply, err)
		}
	}
	cancel()
	if _, err := tr.Exchange(ctx, new(D.Msg).SetQuestion("late.test.", D.TypeA)); err != context.Canceled {
		t.Fatal(err)
	}
	standby.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
	if _, _, err := standby.ReadFrom(make([]byte, 1024)); err == nil {
		t.Fatal("backup contacted for a final answer or cancelled request")
	}
}

func TestNodeImportWithoutUserInfo(t *testing.T) {
	for _, scheme := range []string{"socks", "socks5"} {
		if result := inspect(scheme + "://127.0.0.1:31001#Example"); result != 0 {
			t.Errorf("%s: %d", scheme, result)
		}
	}
	for _, scheme := range []string{"trojan", "vless", "tuic", "anytls", "hysteria2"} {
		if _, err := share(scheme + "://127.0.0.1:31001#Example"); err == nil {
			t.Errorf("accepted missing user for %s", scheme)
		}
	}
}
