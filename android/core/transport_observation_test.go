package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"fmt"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// Business status is known only to this independent HTTPS client. The
// production relay only sees transport counters and the proxy handshake.
func TestBusinessAndProxyEvidence(t *testing.T) {
	for _, tc := range []struct {
		name                string
		origin, proxy, want int
		partial             bool
	}{
		{"ok", 200, 200, 0, false}, {"site403", 403, 200, 0, false},
		{"site503", 503, 200, 0, false}, {"half", 200, 200, 0, true},
		{"beforeTLS", 0, 200, 0, false}, {"proxy403", 0, 403, -15, false},
		{"proxy407", 0, 407, -14, false}, {"proxy502", 0, 502, -16, false},
		{"cachedName", 200, 200, 0, false}, {"cachedRefusal", 0, 407, -14, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var visited, forwarded atomic.Int32
			target, serverName, mode := "site.example.invalid", "127.0.0.1", 1
			cached := strings.HasPrefix(tc.name, "cached")
			if cached {
				// Go's local httptest certificate covers *.example.com.
				target, serverName, mode = "service.example.com", "service.example.com", 0
			}
			origin := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if cached && (r.Host != target || r.TLS == nil || r.TLS.ServerName != serverName) {
					t.Error("unexpected Host or TLS server name")
				}
				visited.Add(1)
				w.Header().Set("Content-Length", "10")
				w.Header().Set("Connection", "close")
				w.WriteHeader(tc.origin)
				if tc.partial {
					io.WriteString(w, "12345")
				} else {
					io.WriteString(w, "1234567890")
				}
			}))
			defer origin.Close()
			gateway := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method != "CONNECT" || r.Host != target+":443" {
					t.Error("unexpected target")
					w.WriteHeader(400)
					return
				}
				forwarded.Add(1)
				if tc.proxy != 200 {
					w.WriteHeader(tc.proxy)
					return
				}
				c, _, err := w.(http.Hijacker).Hijack()
				if err != nil {
					t.Error(err)
					return
				}
				defer c.Close()
				c.SetDeadline(time.Now().Add(5 * time.Second))
				fmt.Fprint(c, "HTTP/1.1 200 Connection Established\r\n\r\n")
				if tc.origin == 0 {
					return
				}
				upstream, err := net.DialTimeout("tcp", origin.Listener.Addr().String(), 2*time.Second)
				if err != nil {
					t.Error(err)
					return
				}
				defer upstream.Close()
				upstream.SetDeadline(time.Now().Add(5 * time.Second))
				go func() { io.Copy(upstream, c); upstream.(*net.TCPConn).CloseWrite() }()
				io.Copy(c, upstream)
			}))
			defer gateway.Close()
			_, port, _ := net.SplitHostPort(gateway.Listener.Addr().String())
			node, err := outbound(fmt.Sprintf(`{"type":"http","server":"127.0.0.1","port":%s}`, port))
			if err != nil {
				t.Fatal(err)
			}
			s, err := profile(mode, node, nil)
			if err != nil {
				t.Fatal(err)
			}
			defer s.Close()
			if cached {
				// Only this private fixture uses the local service name.
				table := *s.policy.table
				table.tls = sortedDomains(target + "\n")
				table.proxy = table.tls
				s.policy.table = &table
			}
			o := newObserver("business", mode, 1, 19)
			s.observer = o
			s.reportCapability()
			if o.flags()&16 == 0 {
				t.Fatal("HTTP-only adapter reported UDP")
			}
			dst, err := s.fake.Create(target, false)
			if err != nil {
				t.Fatal(err)
			}
			for i := range 10 {
				if cached {
					dst = netip.MustParseAddr([]string{"192.0.2.123", "2001:db8::1"}[i%2])
				}
				client, peer := net.Pipe()
				client.SetDeadline(time.Now().Add(5 * time.Second))
				finished := make(chan error, 1)
				go s.NewConnectionEx(context.Background(), peer, M.ParseSocksaddr("172.19.0.1:31033"), M.SocksaddrFrom(dst, 443), func(e error) { finished <- e })
				config := origin.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
				config.ServerName = serverName
				if config.InsecureSkipVerify {
					t.Fatal("certificate validation disabled")
				}
				conn := tls.Client(client, config)
				code, n, complete := 0, 0, false
				if err = conn.Handshake(); err == nil {
					fmt.Fprint(conn, "GET / HTTP/1.1\r\nHost: "+target+"\r\nConnection: close\r\n\r\n")
					response, readErr := http.ReadResponse(bufio.NewReader(conn), nil)
					if readErr != nil {
						t.Fatal(readErr)
					}
					code = response.StatusCode
					content, bodyErr := io.ReadAll(response.Body)
					n = len(content)
					complete = bodyErr == nil
					response.Body.Close()
				}
				client.Close()
				var relayErr error
				select {
				case relayErr = <-finished:
				case <-time.After(5 * time.Second):
					t.Fatal("relay did not terminate")
				}
				rows := len(o.queue)
				if rows < 2 || rows > 3 || o.active.Load() != 0 {
					t.Fatal("missing observation", i, rows)
				}
				var last sample
				for range rows {
					last = <-o.queue
				}
				if code != tc.origin || code != 0 && (complete == tc.partial || n != 10 && !tc.partial || n != 5 && tc.partial) {
					t.Fatal("wrong client outcome", i, code, n, complete)
				}
				if cached && (last.event.why != "tls" || (last.event.family == 6) != dst.Is6()) {
					t.Fatal("missing recovered service evidence", last.event)
				}
				if last.event.host != target || last.event.path != "node" || last.code > 0 || strings.Contains(last.state, "success") || last.state == "first" || last.state == "open" {
					t.Fatal("reported unobserved result", last)
				}
				if code != 0 && (last.down == 0 || last.up == 0) || code == 0 && last.down != 0 {
					t.Fatal("missing evidence", last)
				}
				if tc.want != 0 && last.code != tc.want {
					t.Fatalf("proxy=%d fixture error=%v observation=%d", tc.proxy, relayErr, last.code)
				}
				if o.flags()&8 != 0 {
					t.Fatal("one destination triggered outage")
				}
				t.Logf("trial=%d app=%d body=%d complete=%v proxy=%d log=%s code=%d up=%d down=%d", i+1, code, n, complete, tc.proxy, last.state, last.code, last.up, last.down)
			}
			if forwarded.Load() != 10 || tc.origin != 0 && visited.Load() != 10 || tc.origin == 0 && visited.Load() != 0 {
				t.Fatal("server count", forwarded.Load(), visited.Load())
			}
			if tc.want != 0 {
				for i := range 10 {
					c, err := s.proxy.DialContext(context.Background(), M.ParseSocksaddr(target+":443"))
					if c != nil {
						c.Close()
						t.Fatal("unexpected proxy stream")
					}
					if err == nil || failureCode(err) != tc.want {
						t.Fatalf("probe %d expected %d err=%v", i, tc.want, err)
					}
				}
				if forwarded.Load() != 20 || visited.Load() != 0 {
					t.Fatal("proxy refused, origin must not be contacted")
				}
			}

		})
	}
}

func TestUDPProofRequiresSameFlow(t *testing.T) {
	for range 20 {
		o := newObserver("udp", 0, 1, 0)
		s := &session{observer: o}
		meta := adapter.InboundContext{Network: "udp"}
		first, doneA := s.observe(time.Now(), meta, "node", "protected", "a.example.org", nil)
		second, doneB := s.observe(time.Now(), meta, "node", "protected", "b.example.net", nil)
		first.sent(30)
		second.received(12)
		if o.flags()&6 != 2 {
			t.Fatal("unrelated one-way observations combined", o.flags())
		}
		second.sent(32)
		if o.flags()&6 != 6 {
			t.Fatal("missed reverse-order confirmation")
		}
		doneA(nil)
		doneB(nil)
		if o.flags()&9 != 0 {
			t.Fatal("udp changed tcp verdict")
		}
	}
}

func TestNoProxyStatusFromHostOrSite(t *testing.T) {
	for _, msg := range []string{"unexpected status: 403 Forbidden", "connect proxy403.example.invalid:443: timeout", "proxy: 4030", "https://proxy.example.org/?code=502", "authentication required", "site 407 Proxy Authentication Required"} {
		if proxyHandshakeCode(msg) != 0 {
			t.Fatal("inferred proxy error", msg)
		}
	}
}
