package main

import (
	"context"
	"encoding/csv"
	"fmt"
	M "github.com/sagernet/sing/common/metadata"
	"net/netip"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestClassificationWindowAndExpiry(t *testing.T) {
	host := "auth.sample.example"
	localIP := netip.MustParseAddr("223.5.5.5")
	foreignIP := netip.MustParseAddr("8.8.8.8")
	for range 100 {
		var calls atomic.Int32
		now := time.Now()
		c := newAddressCache(func(ctx context.Context, h string) (addressAnswer, error) {
			k := calls.Add(1)
			if k == 1 {
				return addressAnswer{[]netip.Addr{localIP}, time.Second}, nil
			}
			return addressAnswer{[]netip.Addr{foreignIP}, time.Second}, nil
		})
		c.now = func() time.Time { return now }
		if c.resolve(host) != localIP {
			t.Fatal("initial address")
		}
		now = now.Add(2 * time.Second)
		if ips, refused := c.decide(host); len(ips) > 0 || !refused {
			t.Fatal("stale IP or changed direction", ips)
		}
		now = now.Add(30 * time.Second)
		if ips, refused := c.decide(host); len(ips) > 0 || refused {
			t.Fatal("stuck")
		}
		c = newAddressCache(func(context.Context, string) (addressAnswer, error) {
			return addressAnswer{[]netip.Addr{localIP}, time.Minute}, nil
		})
		for i := 0; i < cap(c.slots); i++ {
			c.slots <- struct{}{}
		}
		if c.resolve(host).IsValid() {
			t.Fatal("over capacity")
		}
		<-c.slots
		if c.resolve(host).IsValid() {
			t.Fatal("spontaneous flip")
		}
	}
}
func TestLateClassificationCannotReverseLogin(t *testing.T) {
	for _, delay := range []int{100, 700, 900, 1800, 2100} {
		t.Run(fmt.Sprint(delay), func(t *testing.T) {
			t.Parallel()
			for i := 0; i < 100; i++ {
				// Scale the times for repeated trials. The real 850 ms timeout is covered
				// by TestUnknownNamesRequirePositiveEvidence.
				accepted := delay <= 850
				gate := make(chan struct{})
				var calls atomic.Int32
				cache := newAddressCache(func(context.Context, string) (addressAnswer, error) {
					calls.Add(1)
					<-gate
					return addressAnswer{[]netip.Addr{netip.MustParseAddr("223.5.5.5")}, time.Minute}, nil
				})
				if accepted {
					close(gate)
				} else {
					cache.budget = time.Millisecond
				}
				if cache.resolve("login.example").IsValid() != accepted {
					t.Fatal(i)
				}
				if !accepted {
					close(gate)
				}
				for j := 0; j < 10; j++ {
					if cache.resolve("LOGIN.EXAMPLE.").IsValid() != accepted {
						t.Fatal("flip", i)
					}
				}
				if calls.Load() > 1 {
					t.Fatal("repeat")
				}
			}
		})
	}
}
func TestReviewMatrix(t *testing.T) {
	path := os.Getenv("RAIN_MATRIX")
	if path == "" {
		t.Skip("provide the review corpus with RAIN_MATRIX")
	}
	f, e := os.Open(path)
	if e != nil {
		t.Fatal(e)
	}
	defer f.Close()
	rows, e := csv.NewReader(f).ReadAll()
	if e != nil || len(rows) != 1332 {
		t.Fatal(len(rows), e)
	}
	node, e := outbound("trojan://test@127.0.0.1:8443")
	if e != nil {
		t.Fatal(e)
	}
	s, e := profile(0, node, nil)
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	var w *csv.Writer
	if out := os.Getenv("RAIN_MATRIX_OUT"); out != "" {
		fout, e := os.Create(out)
		if e != nil {
			t.Fatal(e)
		}
		defer fout.Close()
		w = csv.NewWriter(fout)
		defer w.Flush()
		w.Write([]string{"id", "host", "condition", "proto", "source", "previous", "probe", "flow"})
	}
	direct := netip.MustParseAddr("223.5.5.5")
	far := netip.MustParseAddr("2001:db8::5")
	checked, model, via, diffs := 0, 0, 0, 0
	for scenario, mode := range []int32{0, 0, 0, 1, 2} {
		s.policy.mode.Store(mode)
		s.policy.classify = newAddressCache(func(context.Context, string) (addressAnswer, error) {
			ips := []netip.Addr{direct}
			if scenario == 1 {
				ips = append(ips, far)
			}
			if scenario == 2 {
				ips = nil
			}
			return addressAnswer{ips, time.Minute}, nil
		})
		for _, row := range rows[1:] {
			h := row[2]
			prior := map[string]string{"节点": "RainNode", "直连": "DIRECT"}[row[5+scenario]]
			if prior == "" {
				t.Fatal(row)
			}
			diag := siteRoute(s, "https://"+h+"/", true)
			for _, proto := range []string{"tcp", "udp"} {
				var actual, source string
				if s.policy.MatchDomain(h) {
					// No unambiguous in-band hostname for raw IP traffic.
					source = "policy-only"
					model++
					actual = s.policy.Match(&flowTarget{Host: h, NetWork: proto})
				} else {
					source = "virtual-selectFlow"
					via++
					ip, e := s.fake.Create(h, false)
					if e != nil {
						t.Fatal(e)
					}
					k, _, finish := s.selectFlow(M.ParseSocksaddr("172.19.0.1:32000"), M.SocksaddrFrom(ip, 443), proto, nil)
					if k == nil {
						t.Fatal("unexpected block", row)
					}
					if k == s.direct {
						actual = "DIRECT"
					} else {
						actual = "RainNode"
					}
					if finish != nil {
						finish(nil)
					}
				}
				if w != nil {
					w.Write([]string{row[0], h, rows[0][5+scenario], proto, source, prior, diag, actual})
				}
				if diag != actual {
					t.Fatal("inconsistent", h, scenario, proto, diag, actual)
				}
				if prior != actual {
					diffs++
					if !strings.Contains(os.Getenv("RAIN_APPROVED"), "|"+h+"|") {
						t.Fatalf("unexpected change %s %v %s %s", h, mode, prior, actual)
					}
				}
				checked++
			}
		}
	}
	t.Logf("compared=%d virtual=%d known-domain-policy-only=%d reviewed-changes=%d", checked, via, model, diffs)
}
