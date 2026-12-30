package main

import (
	"context"
	"crypto/x509"
	"fmt"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

type paddedStream struct{ net.Conn }

func (*paddedStream) FrontHeadroom() int  { return 21 }
func (*paddedStream) RearHeadroom() int   { return 1400 }
func (*paddedStream) NeedHandshake() bool { return true }

func TestLiveStreamPreservesTransportPadding(t *testing.T) {
	stream := &liveStream{Conn: &paddedStream{}}
	if N.CalculateFrontHeadroom(stream) != 21 || N.CalculateRearHeadroom(stream) != 1400 || !N.NeedHandshakeForWrite(stream) {
		t.Fatal("relay cannot see the inner transport padding and handshake requirements")
	}
}

func TestRace204(t *testing.T) {
	var calls atomic.Int32
	r := race204(context.Background(), time.Second, func(ctx context.Context, u string) timing { calls.Add(1); return timing{exchange: 15} })
	if r.exchange != 15 || calls.Load() != 1 {
		t.Fatal("unnecessary backup")
	}
	r = race204(context.Background(), time.Second, func(ctx context.Context, u string) timing {
		if u == pingURL {
			return timing{exchange: -9}
		}
		return timing{exchange: 66}
	})
	if r.exchange != 66 {
		t.Fatal("fast failure stopped backup")
	}
	stopped := make(chan struct{})
	r = race204(context.Background(), 450*time.Millisecond, func(ctx context.Context, u string) timing {
		if u == pingURL {
			<-ctx.Done()
			close(stopped)
			return timing{exchange: -3}
		}
		return timing{exchange: 18}
	})
	if r.exchange != 18 {
		t.Fatal("slow primary exhausted budget")
	}
	select {
	case <-stopped:
	case <-time.After(time.Second):
		t.Fatal("primary still running")
	}
	r = race204(context.Background(), 60*time.Millisecond, func(ctx context.Context, u string) timing { <-ctx.Done(); return timing{exchange: -3} })
	if r.exchange != -3 {
		t.Fatal("ignored timeout")
	}
}

func TestSiteBoundaries(t *testing.T) {
	var hits atomic.Int32
	h := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		switch r.URL.Path {
		case "/method":
			if r.Method != "GET" || r.Header.Get("Range") != "" || !r.Close {
				t.Error("expected a single headers-only GET with connection close")
			}
			w.WriteHeader(206)
		case "/generate_204":
			w.WriteHeader(200)
		case "/blocked":
			w.WriteHeader(429)
		case "/restricted":
			w.WriteHeader(403)
		case "/redirect":
			http.Redirect(w, r, "https://different.invalid/", 302)
		default:
			w.WriteHeader(204)
		}
	}))
	defer h.Close()
	for _, tc := range []struct {
		path        string
		code, count int
	}{{"/", 204, 1}, {"/method", 206, 1}, {"/generate_204", -9, 1}, {"/blocked", 429, 1}, {"/restricted", 403, 1}, {"/redirect", 302, 1}} {
		hits.Store(0)
		if got := checkSite(context.Background(), h.Client().Transport, h.URL+tc.path); got.code != tc.code || got.first != tc.code || int(hits.Load()) != tc.count {
			t.Fatal(tc, got, hits.Load())
		}
	}
	hits.Store(0)
	if got := checkSite(context.Background(), &http.Transport{}, h.URL); got.code != -5 || hits.Load() != 0 {
		t.Fatal("certificate rejection", got)
	}
}

type localRoundTrip func(*http.Request) (*http.Response, error)

func (f localRoundTrip) RoundTrip(req *http.Request) (*http.Response, error) { return f(req) }

func TestSameServiceRedirectAndConfirmation(t *testing.T) {
	for _, target := range []string{"https://en.wikipedia.org/wiki/", "http://en.wikipedia.org/", "https://en.wikipedia.org.example.com/", "https://en.wikipedia.org:8080/", "https://name@en.wikipedia.org/"} {
		hits := 0
		tr := localRoundTrip(func(r *http.Request) (*http.Response, error) {
			hits++
			resp := &http.Response{Request: r, StatusCode: 200, Body: http.NoBody, Header: make(http.Header)}
			if hits == 1 {
				resp.StatusCode = 302
				resp.Header.Set("Location", target)
			}
			return resp, nil
		})
		code := checkSite(context.Background(), tr, "https://www.wikipedia.org/").code
		if strings.HasSuffix(target, "/wiki/") {
			if code != 200 || hits != 2 {
				t.Fatal(target, code, hits)
			}
		} else if code != 302 || hits != 1 {
			t.Fatal(target, code, hits)
		}
	}
	count := 0
	tr := localRoundTrip(func(r *http.Request) (*http.Response, error) {
		count++
		if count == 1 {
			return nil, io.ErrUnexpectedEOF
		}
		return &http.Response{Request: r, StatusCode: 204, Body: http.NoBody}, nil
	})
	if code := checkSite(context.Background(), tr, pingURL); code.code != 204 || code.first != -7 || !code.retried || count != 2 {
		t.Fatal(code, count)
	}
}

// Each isolated proxy labels responses. No traffic is forwarded externally.
func localProxy(t *testing.T, tag byte) dialer {
	h := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "CONNECT" || r.Host != "fixture.invalid:80" {
			w.WriteHeader(403)
			return
		}
		c, rw, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		defer c.Close()
		fmt.Fprint(c, "HTTP/1.1 200 Connection Established\r\n\r\n")
		for {
			b, e := rw.Reader.ReadByte()
			if e != nil {
				return
			}
			if b == 'H' || b == 'G' {
				for {
					s, e := rw.Reader.ReadString('\n')
					if e != nil {
						return
					}
					if s == "\r\n" {
						break
					}
				}
				fmt.Fprintf(c, "HTTP/1.1 %d OK\r\nConnection: close\r\n\r\n", 200+tag)
				return
			}
			c.Write([]byte{tag})
		}
	}))
	t.Cleanup(h.Close)
	_, port, _ := net.SplitHostPort(h.Listener.Addr().String())
	n, err := outbound(fmt.Sprintf(`{"type":"http","server":"127.0.0.1","port":%s}`, port))
	if err != nil {
		t.Fatal(err)
	}
	p, err := buildBox(n, nil, false)
	if err != nil {
		t.Fatal(err)
	}
	return p
}

func TestLiveHandoffAndHealthPath(t *testing.T) {

	r := newRoute(localProxy(t, 1))
	live := r
	defer r.Close()
	client := newProbe(live, x509.NewCertPool())
	defer client.transport.CloseIdleConnections()
	verify := func(want int) {
		t.Helper()
		if got := checkSite(context.Background(), client.transport, "http://fixture.invalid/").code; got != want {
			t.Fatalf("actual adapter returned %d instead of %d", got, want)
		}
	}
	verify(201)
	old := r.active
	meta := M.ParseSocksaddr("fixture.invalid:80")
	c, err := live.DialContext(context.Background(), meta)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(3 * time.Second))
	marker := func() {
		t.Helper()
		var b [1]byte
		if _, err := c.Write([]byte{7}); err != nil {
			t.Fatal(err)
		}
		if _, err := io.ReadFull(c, b[:]); err != nil || b[0] != 1 {
			t.Fatal("old stream interrupted", b, err)
		}
	}
	marker()
	bad := prepareCandidate(context.Background(), request{Key: "bad", Nodes: []string{"invalid"}}, "")
	if bad.ms >= 0 || bad.proxy != nil {
		t.Fatal("invalid candidate accepted")
	}
	verify(201)
	r.replace(localProxy(t, 2))
	verify(202)
	marker()
	if old.refs.Load() != 1 {
		t.Fatal("old adapter not retained", old.refs.Load())
	}
	c.Close()
	if old.refs.Load() != 0 {
		t.Fatal("old adapter leaked")
	}
	if slices.Contains(r.active.p.(*kernel).out.Network(), "udp") {
		t.Fatal("unsupported UDP leaked")
	}
}

func TestInteractivePreflightFallback(t *testing.T) {
	start := time.Now()
	cancelled := make(chan struct{})
	result := race204(context.Background(), connectionTimeout, func(ctx context.Context, url string) timing {
		if url != pingURL {
			return timing{exchange: 324}
		}
		<-ctx.Done()
		close(cancelled)
		return timing{exchange: -3}
	})
	elapsed := time.Since(start)
	if elapsed > 1500*time.Millisecond || result.exchange != 324 {
		t.Fatal("fallback delayed or measurement altered", elapsed, result)
	}
	select {
	case <-cancelled:
	case <-time.After(time.Second):
		t.Fatal("first probe still alive")
	}
	t.Log("healthy fallback response", elapsed)
}

// A timer callback can be scheduled after its deadline under contention.
type delayedDeadline struct {
	context.Context
	at time.Time
}

func (c delayedDeadline) Deadline() (time.Time, bool) { return c.at, true }
func TestNoStalePreflight(t *testing.T) {
	var calls atomic.Int32
	handler := func(context.Context, string) timing { calls.Add(1); return timing{exchange: 5} }
	cancelled, cancel := context.WithCancel(context.Background())
	cancel()
	past := delayedDeadline{context.Background(), time.Now().Add(-time.Millisecond)}
	var late, wrongCancel int
	for i := 0; i < 100; i++ {
		if a := race204(past, time.Second, handler); a.exchange != -3 {
			late++
		}
		if b := race204(cancelled, time.Second, handler); b.exchange != incomplete {
			wrongCancel++
		}
	}
	time.Sleep(15 * time.Millisecond)
	t.Logf("received late=%d wrongCancel=%d unnecessary=%d", late, wrongCancel, calls.Load())
	if late != 0 || wrongCancel != 0 || calls.Load() != 0 {
		t.Fatal("stale work accepted or started")
	}
}

func TestVerifiedPhaseBoundaries(t *testing.T) {
	var count atomic.Int32
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		count.Add(1)
		time.Sleep(16 * time.Millisecond)
		w.WriteHeader(204)
	}))
	defer srv.Close()
	cfg, err := profile(2, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer cfg.Close()
	pool := x509.NewCertPool()
	pool.AddCert(srv.Certificate())
	p := newProbe(cfg.path("DIRECT"), pool)
	defer p.close()
	for i := 0; i < 10; i++ {
		p.transport.CloseIdleConnections()
		for _, warm := range []int{0, 1} {
			r := raceTargets(context.Background(), connectionTimeout, srv.URL, "https://secondary.invalid/", p.sample)
			line := strings.Fields(r.report(r.exchange))
			if len(line) != 8 || r.winner != 1 || r.exchange < 15 || r.primary != r.exchange || r.alternate != 0 || r.reused != warm {
				t.Fatalf("unexpected timing %+v", r)
			}
			if warm == 0 {
				if !r.hasHandshake || r.offset+r.dial+r.tls+int64(r.exchange) > r.total+1 || line[6] == "-1" || line[7] == "-1" {
					t.Fatalf("unexpected new connection %+v", r)
				}
			} else if r.hasHandshake || line[6] != "-1" || line[7] != "-1" {
				t.Fatalf("invented handshake %+v", r)
			}
			if r.report(incomplete) != "-12" {
				t.Fatal("revocation carried a usable result")
			}
		}
	}
	if count.Load() != 20 {
		t.Fatal("unexpected requests", count.Load())
	}
	if (timing{}).report(0) != "0" {
		t.Fatal("mode-only change should have no preflight")
	}
	t.Log("10 cold and 10 reused HTTPS samples, verified response delay and no handshakes attributed to reused connections")
}

func TestDeadlineBetweenStartAndReply(t *testing.T) {
	var missed atomic.Int32
	for i := 0; i < 20; i++ {
		ctx := delayedDeadline{context.Background(), time.Now().Add(10 * time.Millisecond)}
		r := race204(ctx, connectionTimeout, func(context.Context, string) timing {
			time.Sleep(25 * time.Millisecond)
			return timing{exchange: 2}
		})
		if r.exchange != -3 || r.winner != 0 || r.primary > 0 || r.alternate != 0 {
			missed.Add(1)
		}
	}
	if missed.Load() != 0 {
		t.Fatal("expired checks counted", missed.Load())
	}
	t.Log("20 delayed timer notifications, accepted late results 0")
}
