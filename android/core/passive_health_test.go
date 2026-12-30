package main

import (
	"context"
	"errors"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	"strings"
	"testing"
	"time"
)

// Replay a real sequence: one service had several failures, then a
// connectivity check used the tunnel before manual review started.
func TestProbeTrafficCannotAuthorizeBackup(t *testing.T) {
	validation := []string{"www.gstatic.com", "cp.cloudflare.com", "connectivitycheck.gstatic.com", "www.google.com", "play.googleapis.com"}
	for _, host := range validation {
		t.Run(host, func(t *testing.T) {
			approvals, signals, received := 0, 0, 0
			for trial := 0; trial < 20; trial++ {
				o := newObserver("source", 1, 1, 9)
				s := &session{observer: o}
				meta := adapter.InboundContext{Network: "tcp", Destination: M.ParseSocksaddr("198.18.33.44:443")}
				flow := func(site string) {
					_, finish := s.observe(time.Now(), meta, "node", "mode", site, nil)
					finish(errors.New("proxy: unexpected status: 502"))
					if len(o.queue) != 2 {
						t.Fatal("observations", len(o.queue))
					}
					start, complete := <-o.queue, <-o.queue
					if start.event != complete.event || complete.code != -16 || complete.event.host != site || complete.state != "error" {
						t.Fatal("log did not preserve the failure", complete)
					}
					received++
				}
				for _, h := range []string{"a.files.test", "b.files.test", "a.files.test", "b.files.test", host, host} {
					flow(h)
				}
				if o.flags()&8 != 0 {
					signals++
				}
				v := o.beginReview("user").run(context.Background(), o, 0, func(context.Context) timing { return timing{exchange: -16, primary: -16, alternate: -16} })
				if v.allows(o, "user", 1) {
					approvals++
				}
				flow("meeting.voice.test")
				if o.flags()&8 == 0 {
					t.Fatal("two distinct business failures not detected")
				}
				v = o.beginReview("user").run(context.Background(), o, 0, func(context.Context) timing { return timing{exchange: -16, primary: -16, alternate: -16} })
				if !v.allows(o, "user", 1) {
					t.Fatal("legitimate review blocked")
				}
			}
			t.Logf("control=%s singleService=20 suggested=%d authorized=%d validMultiService=20 retainedFailures=%d", host, signals, approvals, received)
			if signals != 0 || approvals != 0 || received != 140 {
				t.Error("network check counted as independent user traffic")
			}
		})
	}
}
func TestPassiveWindowOnlyCanonicalIndependentNames(t *testing.T) {
	for _, name := range []string{"www.gstatic.com", "cp.cloudflare.com", "connectivitycheck.gstatic.com", "www.google.com", "play.googleapis.com", "COM", "192.0.2.22", "2001:db8::6", "x..invalid", "_dns.test", "LOCALHOST", "a.files.test", "hello.invalid?name.test"} {
		h := healthWindow{}
		now := time.Now()
		h.fail(now, "a.files.test")
		h.fail(now, "b.files.test")
		h.fail(now, strings.ToUpper(name)+".")
		if h.failing(now) {
			t.Errorf("unexpected decision from %q", name)
		}
	}
	for _, name := range []string{"cdn.google.com", "www.gstatic.com.example.org", "cdn.test.example.net", "www.cloudflare.com"} {
		h := healthWindow{}
		now := time.Now()
		h.fail(now, "a.files.test")
		h.fail(now, "B.files.TEST.")
		h.fail(now, name)
		if !h.failing(now) {
			t.Errorf("unrelated exact name not considered %q", name)
		}
	}
}
