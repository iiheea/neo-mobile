package main

import (
	"bufio"
	"context"
	"fmt"
	D "github.com/miekg/dns"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"
)

func TestSystemResolverDiscardsOldResponses(t *testing.T) {
	r, w := io.Pipe()
	defer w.Close()
	defer r.Close()
	tr := startSystemDNS(w, request{Generation: 1})
	input := bufio.NewReader(r)
	q := new(D.Msg).SetQuestion("test.example.", D.TypeA)
	type answer struct {
		m *D.Msg
		e error
	}
	for i := int64(1); i <= 20; i++ {
		run := func() (uint64, chan answer) {
			got := make(chan answer, 1)
			go func() { m, e := tr.exchange(context.Background(), q); got <- answer{m, e} }()
			line, e := input.ReadString('\n')
			if e != nil {
				t.Fatal(e)
			}
			var id uint64
			var gen int64
			if _, e = fmt.Sscanf(line, "lookup %d %d", &id, &gen); e != nil || gen != tr.generation.Load() {
				t.Fatal(line)
			}
			return id, got
		}
		id, old := run()
		tr.invalidate(i+1, true, false)
		tr.reply(request{LookupID: id, Generation: i, Addresses: []string{"192.0.2.1"}})
		if a := <-old; a.e == nil || a.m != nil {
			t.Fatal("stale reply accepted")
		}
		id, current := run()
		tr.reply(request{LookupID: id, Generation: i, Addresses: []string{"192.0.2.1"}})
		if i%2 == 0 {
			ans := new(D.Msg).SetReply(q)
			ans.Answer = []D.RR{&D.A{Hdr: D.RR_Header{Name: "test.example.", Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 20}, A: net.IPv4(192, 0, 2, 2)}}
			raw, _ := ans.Pack()
			tr.reply(request{LookupID: id, Generation: i + 1, Answer: raw})
		} else {
			tr.reply(request{LookupID: id, Generation: i + 1, Addresses: []string{"192.0.2.2", "2001:db8::1"}})
		}
		if a := <-current; a.e != nil || a.m.Answer[0].(*D.A).A.String() != "192.0.2.2" {
			t.Fatal("fresh failed", a.e)
		}
	}
	tr.invalidate(22, true, true)
	if _, e := tr.exchange(context.Background(), q); e == nil {
		t.Fatal("offline lookup")
	}
	if len(tr.slots) != 0 {
		t.Fatal("slots")
	}
}
func TestPrivateNetworkNeverUsesClassificationOrRemoteFallback(t *testing.T) {
	node, e := outbound("trojan://test@127.0.0.1:8443")
	if e != nil {
		t.Fatal(e)
	}
	s, e := profile(0, node, nil)
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	s.policy.classify = newAddressCache(func(context.Context, string) (addressAnswer, error) {
		t.Error("unauthorized lookup")
		return addressAnswer{}, nil
	})
	systemDNS = startSystemDNS(io.Discard, request{Generation: 1})
	defer func() { systemDNS = nil }()
	for n := int64(2); n <= 21; n++ {
		if s.refreshNetwork(request{Generation: n, Private: true}) != 0 {
			t.Fatal(n)
		}
		if s.refreshNetwork(request{Generation: n - 1}) != -12 {
			t.Fatal("accepted old")
		}
		if pathFor(s.policy, flowTarget{Host: "demo.example", Fake: true}) != "RainNode" {
			t.Fatal("unexpected direct")
		}
		ctx, cancel := context.WithTimeout(context.Background(), time.Second)
		a, err := s.answer(ctx, new(D.Msg).SetQuestion("demo.example.", D.TypeTXT))
		cancel()
		if err != nil || a.Rcode != D.RcodeRefused {
			t.Fatal("leaked TXT")
		}
	}
}
func TestCustomNAT64AndIPv6Only(t *testing.T) {
	p := &routingPolicy{table: index(), classify: newAddressCache(func(context.Context, string) (addressAnswer, error) {
		return addressAnswer{[]netip.Addr{netip.MustParseAddr("223.5.5.5"), netip.MustParseAddr("2400:3200::1")}, time.Minute}, nil
	})}
	p.resetNetwork(request{Generation: 2, IPv6: true, NAT64: "fd11:22::/96"})
	for i := 0; i < 30; i++ {
		for _, network := range []string{"tcp", "udp"} {
			if pathFor(p, flowTarget{DstIP: netip.MustParseAddr("fd11:22::808:808"), NetWork: network}) != "RainNode" {
				t.Fatal("NAT64 mistaken for local")
			}
			m := flowTarget{Host: "dual.example", Fake: true, NetWork: network}
			if p.Match(&m) != "DIRECT" || !m.DstIP.Is6() {
				t.Fatal(m)
			}
		}
	}
}
