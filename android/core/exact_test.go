package main

import (
	"context"
	M "github.com/sagernet/sing/common/metadata"
	"net/netip"
	"strings"
	"testing"
	"time"
)

func TestPersonalAndPack(t *testing.T) {
	node, err := outbound("trojan://test@127.0.0.1:8443")
	if err != nil {
		t.Fatal(err)
	}
	s, err := profile(0, node, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	p := s.policy
	h := "xn--fsqu00a.example"
	sibling := "a." + h
	p.classify = newAddressCache(func(context.Context, string) (addressAnswer, error) {
		return addressAnswer{[]netip.Addr{netip.MustParseAddr("223.5.5.5")}, time.Minute}, nil
	})
	if !p.loadRules(request{RuleVersion: 1, Pack: []string{"news.example"}}, false) {
		t.Fatal("pack")
	}
	for _, bad := range []string{"", "name", "one..example", "bad.-example", "me@you.example", "a.123", "*.example", "1.2.3.4", "127.1", "www.baidu.com", "www.google.com", "printer.local", "a.recaptcha.net", "cdn.workos.com", "news.example", "WWW.EXAMPLE.", "https://example.com", "::1"} {
		if p.loadRules(request{Personal: map[string]string{bad: "direct"}}, true) {
			t.Fatal("accepted", bad)
		}
	}
	for host := range frozen {
		if p.table.eligibility(host) == 0 {
			t.Fatal("unfrozen", host)
		}
	}
	if p.loadRules(request{Pack: []string{"test.example", "test.example"}, RuleVersion: 3}, false) ||
		p.loadRules(request{Pack: []string{"test.example"}, RuleVersion: 3}, true) ||
		p.loadRules(request{Personal: map[string]string{h: "drop"}}, true) {
		t.Fatal("bad transaction")
	}
	match := func(name string) string { return p.Match(&flowTarget{Host: name, Fake: true}) }
	for i := 0; i < 30; i++ {
		for _, v := range []string{"node", "direct"} {
			if !p.loadRules(request{Personal: map[string]string{h: v}}, true) {
				t.Fatal("idn")
			}
			expect := map[string]string{"node": "RainNode", "direct": "DIRECT"}[v]
			if match(strings.ToUpper(h)+".") != expect || match(sibling) != "DIRECT" || match("other.example") != "DIRECT" || match("news.example") != "RainNode" || match("sub.news.example") != "DIRECT" || p.MatchDomain(h) {
				t.Fatal("scope")
			}
			for _, six := range []bool{false, true} {
				ip, err := s.fake.Create(h, six)
				if err != nil {
					t.Fatal(err)
				}
				for _, proto := range []string{"tcp", "udp"} {
					k, meta, finish := s.selectFlow(M.ParseSocksaddr("172.19.0.1:32000"), M.SocksaddrFrom(ip, 443), proto, nil)
					if k == nil || (k == s.direct) != (v == "direct") || meta.Destination.Fqdn != h {
						t.Fatal("flow", proto, six, v)
					}
					if finish != nil {
						finish(nil)
					}
				}
			}
			p.mode.Store(1)
			if match(h) != "RainNode" {
				t.Fatal("global")
			}
			p.mode.Store(2)
			if match(h) != "DIRECT" {
				t.Fatal("direct")
			}
			p.mode.Store(0)
			if !p.loadRules(request{}, true) || match(h) != "DIRECT" || match("news.example") != "RainNode" {
				t.Fatal("undo")
			}
		}
	}
	if p.loadRules(request{RuleVersion: 2, Pack: []string{"test.example", "baidu.com"}}, false) || p.extra.Load().version != 1 {
		t.Fatal("partial replacement")
	}
	t.Log("30 x 2 exceptions x 2 families x TCP/UDP = 240; protected, frozen, sibling, suffix, IDN, mode, undo")
}
