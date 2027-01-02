package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/binary"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

func serviceSession(t *testing.T) *session {
	t.Helper()
	node, err := outbound("trojan://fixture@127.0.0.1:8443")
	if err != nil {
		t.Fatal(err)
	}
	s, err := profile(0, node, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(s.Close)
	s.observer = newObserver("journey", 0, 1, 15)
	return s
}

// Generate the OS-equivalent handshake over an in-memory pipe and close
// before a server replies. No remote service, account or test CA is involved.
func clientHello(t *testing.T, name string) []byte {
	t.Helper()
	a, b := net.Pipe()
	defer b.Close()
	b.SetReadDeadline(time.Now().Add(3 * time.Second))
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer a.Close()
		_ = tls.Client(a, &tls.Config{ServerName: name, MinVersion: tls.VersionTLS12}).Handshake()
	}()
	var header [5]byte
	if _, err := io.ReadFull(b, header[:]); err != nil {
		t.Fatal(err)
	}
	payload := make([]byte, binary.BigEndian.Uint16(header[3:]))
	if _, err := io.ReadFull(b, payload); err != nil {
		t.Fatal(err)
	}
	b.Close()
	<-done
	return append(header[:], payload...)
}

func TestCachedTLSRoutes(t *testing.T) {
	s := serviceSession(t)
	db := s.policy.table
	for h := range strings.FieldsSeq(tlsFull) {
		if !db.service(h) || db.service("alt."+h) || db.domain(h) != remote || db.service(h+".example") {
			t.Fatal("wrong scope on shared hosting", h)
		}
	}
	for h := range strings.FieldsSeq(tlsText) {
		if !db.service(h) || !db.service("alt."+h) || db.domain(h) != remote || db.service(h+".example") || !strings.Contains(h, ".") {
			t.Fatal(h)
		}
	}
	for _, h := range []string{"www.google.com", "raw.githubusercontent.com", "api-production.8-lives-cat.io", "ACCOUNTS.GOOGLE.CO.JP", "services.googleapis.cn", "cdn.workos.com", "js.stripe.com", "auth.openai.com", "claude.ai", "challenges.cloudflare.com", "google.com.cn", "cdn.example.ai", "google.com.evil.example", "www.baidu.com", "unrelated.cloudflare.com", "www.notgoogle.com", "192.0.2.1", "other.amazonaws.com", "alt.raw.githubusercontent.com"} {
		expect := strings.ToLower(h)
		switch h {
		case "cdn.example.ai", "google.com.evil.example", "www.baidu.com", "unrelated.cloudflare.com", "www.notgoogle.com", "192.0.2.1", "other.amazonaws.com", "alt.raw.githubusercontent.com":
			expect = ""
		}
		hello := clientHello(t, h)
		// Also split a single message across separate TLS records.
		split := bytes.Clone(hello[:5])
		binary.BigEndian.PutUint16(split[3:], 33)
		split = append(split, hello[5:38]...)
		split = append(split, hello[:5]...)
		binary.BigEndian.PutUint16(split[len(split)-2:], uint16(len(hello)-38))
		split = append(split, hello[38:]...)
		for i, ip := range []string{"192.0.2.123", "223.5.5.5", "2001:db8::8", "2400:3200::1", "64:ff9b::df05:505"} {
			raw := hello
			if i%2 == 1 {
				raw = split
			}
			src, dst := M.ParseSocksaddr("172.19.0.1:45555"), M.SocksaddrFrom(netip.MustParseAddr(ip), 443)
			a, b := net.Pipe()
			go func() {
				defer a.Close()
				// TCP fragmentation is independent of TLS record boundaries.
				a.Write(raw[:2])
				a.Write(raw[2:11])
				a.Write(raw[11:])
			}()
			next, hint := s.serviceHint(context.Background(), b, dst)
			saved, err := io.ReadAll(next)
			next.Close()
			if err != nil || !bytes.Equal(raw, saved) || hint != expect {
				t.Fatalf("replay %s %s want=%q got=%q bytes=%d/%d err=%v", h, ip, expect, hint, len(saved), len(raw), err)
			}
			k, meta, f, done := s.selectObservedAt(s.capture(), time.Now(), src, dst, "tcp", hint, nil)
			if k == nil || done == nil {
				t.Fatal("missing route", h)
			}
			if expect != "" {
				if k == s.direct || meta.Destination.Fqdn != expect || meta.Destination.Port != 443 || meta.OriginDestination != dst || f.host != expect || f.why != "tls" || meta.FakeIP || (f.family == 6) != dst.Addr.Is6() {
					t.Fatal("lost service route or log", h, dst, meta.Destination, f.why)
				}
			} else if meta.Destination != dst || f.why != "ip" || f.host != ip {
				t.Fatal("overrode unrelated endpoint", h, dst, meta.Destination)
			}
			done(nil)
			done(nil)
		}
	}
	if s.observer.active.Load() != 0 || s.proxy.active.refs.Load() != 1 || len(s.helloSlots) > 0 {
		t.Fatal("leak")
	}
}

func TestDeferredServiceHello(t *testing.T) {
	s := serviceSession(t)
	dst := M.ParseSocksaddr("192.0.2.123:443")
	raw := clientHello(t, "auth.claude.com")
	a, b := net.Pipe()
	defer b.Close()
	go func() {
		defer a.Close()
		time.Sleep(330 * time.Millisecond)
		a.Write(raw)
	}()
	next, name := s.serviceHint(context.Background(), b, dst)
	got, err := io.ReadAll(next)
	next.Close()
	if err != nil || !bytes.Equal(raw, got) || name != "auth.claude.com" {
		t.Fatal("delayed client hello", name, err)
	}
	// A shorter upstream budget takes precedence. Its expiry does not
	// leave a deadline installed on the application connection.
	a, b = net.Pipe()
	defer a.Close()
	defer b.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Millisecond)
	defer cancel()
	t0 := time.Now()
	next, name = s.serviceHint(ctx, b, dst)
	if name != "" || time.Since(t0) >= 600*time.Millisecond {
		t.Fatal("shorter context deadline ignored")
	}
	go a.Write([]byte("ok"))
	got = make([]byte, 2)
	if _, err = io.ReadFull(next, got); err != nil || string(got) != "ok" {
		t.Fatal("deadline not cleared", err)
	}
}

func TestServiceHintBoundaries(t *testing.T) {
	s := serviceSession(t)
	s.policy.resetNetwork(request{Generation: 2, NAT64: "fd01::/96"})
	for _, ip := range strings.Fields("10.1.2.3 100.64.0.5 127.0.0.1 169.254.0.1 172.19.0.2 192.168.0.1 198.18.0.3 198.19.0.1 ::1 fc00::1 fe80::1 fdfe:dcba:9878::9 fdfe:dcba:9877::8 fdfe:dcba:9876::2 ::ffff:10.1.1.1 64:ff9b::c613:1 64:ff9b::ac13:2 fd01::c613:1 fd01::ac13:2 fd01::a00:1") {
		if s.publicTLS(M.SocksaddrFrom(netip.MustParseAddr(ip), 443)) {
			t.Fatal("unsafe local or stale address", ip)
		}
	}
	for _, port := range []uint16{53, 80, 853, 8443, 5228} {
		if s.publicTLS(M.SocksaddrFrom(netip.MustParseAddr("192.0.2.1"), port)) {
			t.Fatal("wrong port", port)
		}
	}
	dst := M.ParseSocksaddr("192.0.2.123:443")
	s.policy.mode.Store(2)
	if s.publicTLS(dst) {
		t.Fatal("direct mode must not read")
	}
	k, meta, done := s.routeFlow(M.Socksaddr{}, dst, "tcp", "www.google.com", nil, nil)
	if k != s.direct || meta.Destination != dst || done != nil {
		t.Fatal("hint survived mode switch")
	}
	s.policy.mode.Store(0)
	for _, raw := range [][]byte{[]byte("opaque"), {22, 3, 3, 255, 255, 0, 1}, {22, 3, 3, 0, 0}, {22, 3}, {22, 3, 3, 0, 40, 1, 2, 3}} {
		a, b := net.Pipe()
		go func() { defer a.Close(); a.Write(raw) }()
		next, name := s.serviceHint(context.Background(), b, dst)
		got, err := io.ReadAll(next)
		next.Close()
		if err != nil || name != "" || !bytes.Equal(raw, got) {
			t.Fatal("malformed bytes lost", raw, got, err)
		}
	}
	a, b := net.Pipe()
	defer a.Close()
	t0 := time.Now()
	go a.Write([]byte{22, 3})
	next, name := s.serviceHint(context.Background(), b, dst)
	defer next.Close()
	if name != "" || time.Since(t0) > 2*time.Second {
		t.Fatal("lookahead deadline")
	}
	go a.Write([]byte("more"))
	got := make([]byte, 6)
	if _, err := io.ReadFull(next, got); err != nil || !bytes.Equal(got, []byte{22, 3, 'm', 'o', 'r', 'e'}) {
		t.Fatal("deadline leaked", err, got)
	}
	for range cap(s.helloSlots) {
		s.helloSlots <- struct{}{}
	}
	if c, name := s.serviceHint(context.Background(), b, dst); c != b || name != "" {
		t.Fatal("lookahead limit")
	}
	for range cap(s.helloSlots) {
		<-s.helloSlots
	}
}

func TestOldRuleFilesRemainUsable(t *testing.T) {
	p := &routingPolicy{table: index()}
	for i, path := range []string{"../app/src/test/resources/1.rainrules", "../app/src/test/resources/2.rainrules", "../app/src/main/assets/local.rainrules"} {
		content, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		pack := strings.Fields(string(content))[4:]
		req := request{RuleVersion: int64(i + 1), Pack: pack, Personal: map[string]string{"sub.airtable.com": "direct", "www.ruanyifeng.com": "node", "custom.example": "direct"}}
		if !p.loadRules(req, false) {
			t.Fatal(path, "restore failed")
		}
		for _, h := range pack {
			if p.table.domain(h) != remote || pathFor(p, flowTarget{Host: h, Fake: true}) != "RainNode" {
				t.Fatal("lost builtin", h)
			}
		}
		if pathFor(p, flowTarget{Host: "sub.airtable.com", Fake: true}) != "RainNode" || pathFor(p, flowTarget{Host: "www.ruanyifeng.com", Fake: true}) != "DIRECT" || pathFor(p, flowTarget{Host: "custom.example", Fake: true}) != "DIRECT" {
			t.Fatal("preset precedence")
		}
		if len(req.Personal) != 3 || len(p.extra.Load().personal) != 1 {
			t.Fatal("modified original configuration")
		}
		edit := map[string]string{"sub.airtable.com": "direct", "www.ruanyifeng.com": "node", "custom.example": "node"}
		if !p.loadRules(request{Personal: edit}, true) || len(p.extra.Load().inactive) != 2 ||
			pathFor(p, flowTarget{Host: "custom.example", Fake: true}) != "RainNode" ||
			pathFor(p, flowTarget{Host: "sub.airtable.com", Fake: true}) != "RainNode" ||
			pathFor(p, flowTarget{Host: "www.ruanyifeng.com", Fake: true}) != "DIRECT" {
			t.Fatal("unchanged legacy settings blocked a live edit or changed a protected route")
		}
		if p.loadRules(request{Personal: map[string]string{"sub.airtable.com": "node"}}, true) ||
			!p.loadRules(request{}, true) || len(p.extra.Load().inactive) != 0 ||
			p.loadRules(request{Personal: req.Personal}, true) || p.loadRules(request{Personal: map[string]string{"www.google.com": "drop"}}, false) || p.loadRules(request{RuleVersion: 2, Pack: []string{"www.google.com", "www.google.com"}}, false) {
			t.Fatal("invalid override accepted")
		}
	}
}
