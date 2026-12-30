package main

import (
	"fmt"
	M "github.com/sagernet/sing/common/metadata"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestTranslatedVirtualLocations(t *testing.T) {
	raw, e := outbound("trojan://test@127.0.0.1:8443")
	if e != nil {
		t.Fatal(e)
	}
	s, e := profile(0, raw, nil)
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	const site = "www.github.com"
	ipv4, e := s.fake.Create(site, false)
	if e != nil {
		t.Fatal(e)
	}
	s.observer = newObserver("home", 0, 1, 0)
	src := M.ParseSocksaddr("[2001:db8::100]:43200")
	for _, prefix := range []string{"64:ff9b::/96", "fd11:22::/96", "2001:db8::/32", "2001:db8:2400::/40", "2001:db8:2400::/48", "2001:db8:2400:1100::/56", "2001:db8:2400:1100::/64"} {
		p := netip.MustParsePrefix(prefix)
		s.policy.resetNetwork(request{Generation: 2, IPv6: true, NAT64: prefix})
		asV6 := func(ip netip.Addr) M.Socksaddr {
			b := p.Addr().As16()
			start := p.Bits() / 8
			for i, x := range ip.As4() {
				at := start + i
				if at >= 8 && start <= 8 {
					at++
				}
				b[at] = x
			}
			return M.SocksaddrFrom(netip.AddrFrom16(b), 443)
		}
		for mode := range 3 {
			s.policy.mode.Store(int32(mode))
			for _, proto := range []string{"tcp", "udp"} {
				for trial := range 30 {
					for _, stale := range []string{"198.18.0.1", "198.19.255.254"} {
						k, _, close := s.selectFlow(src, asV6(netip.MustParseAddr(stale)), proto, nil)
						if close != nil {
							close(nil)
						}
						if k != nil {
							t.Fatalf("mode=%d proto=%s prefix=%s stale=%s was assigned to an outbound", mode, proto, prefix, stale)
						}
					}
					k, meta, f, done := s.selectObserved(src, asV6(ipv4), proto, nil)
					if done != nil {
						done(nil)
					}
					if k == nil || (k == s.direct) != (mode == 2) || meta.Destination.Fqdn != site || f.host != site || f.family != 6 || !meta.FakeIP {
						t.Fatalf("translated mapping: %d/%d %v", mode, trial, meta.Destination)
					}
				}
			}
		}
	}
	t.Log("7 prefixes x 3 modes x 2 protocols x 30: 2520 stale destinations refused, 1260 mapped to the original domain")
}

// Start a new copy of the Go test binary per round. It receives only a path,
// a round number, and the preceding nonroutable virtual address pair.
func TestRealProcessMapping(t *testing.T) {
	if dir := os.Getenv("RAIN_PROCESS_CASE"); dir != "" {
		old := strings.Fields(os.Getenv("RAIN_PROCESS_OLD"))
		raw, e := outbound("trojan://test@127.0.0.1:8443")
		if e != nil {
			t.Fatal(e)
		}
		s, e := profile(1, raw, nil)
		if e != nil {
			t.Fatal(e)
		}
		defer s.Close()
		s.fake, e = openPool(filepath.Join(dir, "leases"), time.Now)
		if e != nil {
			t.Fatal(e)
		}
		src := M.ParseSocksaddr("172.19.0.1:21800")
		check := func(addr netip.Addr, expected string) {
			for _, proto := range []string{"tcp", "udp"} {
				for mode := range 3 {
					s.policy.mode.Store(int32(mode))
					k, m, done := s.selectFlow(src, M.SocksaddrFrom(addr, 443), proto, nil)
					if done != nil {
						done(nil)
					}
					if expected == "" {
						if k != nil {
							t.Fatal("stale mapping", addr)
						}
					} else if k == nil || (mode == 2) != (k == s.direct) || m.Destination.Fqdn != expected {
						t.Fatal("wrong destination", addr, m.Destination)
					}
				}
			}
		}
		for _, v := range old {
			check(netip.MustParseAddr(v), "")
		}
		for _, six := range []bool{false, true} {
			other, e := s.fake.Create("www.youtube.com", six)
			if e != nil {
				t.Fatal(e)
			}
			check(other, "www.youtube.com")
		}
		for _, v := range old {
			check(netip.MustParseAddr(v), "")
		}
		var now []string
		for _, six := range []bool{false, true} {
			here, e := s.fake.Create("WWW.GITHUB.COM.", six)
			if e != nil {
				t.Fatal(e)
			}
			check(here, "www.github.com")
			now = append(now, here.String())
		}
		if e = os.WriteFile(filepath.Join(dir, "last"), []byte(strings.Join(now, " ")), 0600); e != nil {
			t.Fatal(e)
		}
		return
	}
	if os.Getenv("RAIN_TIMED_STUDY") != "1" {
		t.Skip("requires isolated subprocess study")
	}
	dir := t.TempDir()
	old := ""
	for i := range 101 {
		cmd := exec.Command(os.Args[0], "-test.run=^TestRealProcessMapping$", "-test.timeout=20s")
		cmd.Env = append(os.Environ(), "RAIN_PROCESS_CASE="+dir, "RAIN_PROCESS_OLD="+old)
		if b, e := cmd.CombinedOutput(); e != nil {
			t.Fatalf("round %d: %v %s", i, e, b)
		}
		b, e := os.ReadFile(filepath.Join(dir, "last"))
		if e != nil || len(strings.Fields(string(b))) != 2 || old == string(b) {
			t.Fatal(e, string(b))
		}
		old = string(b)
		if i%10 == 0 {
			t.Log(fmt.Sprintf("process restarts=%d", i))
		}
	}
	t.Log("100 restarts, 2400 stale attempts before/after other allocation denied, 1200 new target associations checked, TCP/UDP IPv4/IPv6 all modes")
}
