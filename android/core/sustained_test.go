package main

import (
	"bufio"
	"context"
	"crypto/x509"
	"errors"
	"fmt"
	"github.com/sagernet/sing-box/adapter"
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

func TestBurstPreservesOpenBeforeClose(t *testing.T) {
	for range 20 {
		o := newObserver("a", 0, 1, 5)
		s := &session{observer: o}
		o.queue = make(chan sample, 1)
		meta := adapter.InboundContext{Network: "tcp"}
		_, end := s.observe(time.Now(), meta, "node", "default", "www.example.org", nil)
		end(errors.New("connection refused"))
		if len(o.queue) != 1 || len(o.urgent) != 1 {
			t.Fatal("expected overflow")
		}
		r, w := io.Pipe()
		ctx, cancel := context.WithCancel(context.Background())
		go o.run(ctx, w)
		scan := bufio.NewReader(r)
		for _, stage := range []string{" open ", " error "} {
			line, err := scan.ReadString('\n')
			if err != nil || !strings.Contains(line, stage) {
				t.Fatal(stage, err, line)
			}
		}
		cancel()
		w.Close()
		r.Close()
		o.details.Store(8)
		f, done := s.observeAt(5, time.Now(), meta, "node", "default", "late.example.org", nil)
		f.received(50)
		done(nil)
		s.observeDNS("late.example.org", 1, "system", 0, time.Now(), 5, o.identity.Load())
		if len(o.queue)+len(o.urgent) != 0 {
			t.Fatal("old records resurrected")
		}
		if observedFailure(net.ErrClosed) != 0 {
			t.Fatal("ordinary close")
		}
	}
}
func TestRateIdleEmission(t *testing.T) {
	var state rateChanges
	n := 0
	for range 57600 {
		if state.emit(0, 0) {
			n++
		}
	}
	if n != 1 || !state.emit(5, 0) || !state.emit(5, 0) || !state.emit(0, 0) || state.emit(0, 0) {
		t.Fatal("idle", n)
	}
	t.Log("57600 empty samples, writes", n)
}
func TestProbeBatchBounds(t *testing.T) {
	for _, limit := range []int{1, 2, 4} {
		for _, n := range []int{0, 1, 4, 12, 13, 50, 3000} {
			for range 10 {
				var peak, active atomic.Int32
				reports := make([]atomic.Int32, n)
				names := make([]string, n)
				for i := range names {
					names[i] = fmt.Sprint(i)
				}
				next := runProbes(names, nil, limit, func(raw string, p *probe, keep bool) (timing, *probe) {
					if keep != (n <= maxWarm) {
						t.Error("unbounded cache")
					}
					a := active.Add(1)
					for old := peak.Load(); a > old && !peak.CompareAndSwap(old, a); old = peak.Load() {
					}
					if n < 50 {
						time.Sleep(100 * time.Microsecond)
					}
					active.Add(-1)
					return timing{exchange: -3}, nil
				}, func(i int, t timing, ms int64) { reports[i].Add(1) })
				if peak.Load() > int32(limit) || active.Load() != 0 || len(next) > maxWarm {
					t.Fatal(limit, n, peak.Load())
				}
				for i := range reports {
					if reports[i].Load() != 1 {
						t.Fatal("duplicate/missing", i)
					}
				}
			}
		}
		t.Logf("concurrency %d x 7 sizes x 10; all completion and slot counts exact", limit)
	}
}
func TestFailingCandidatesPreserveRealAdapter(t *testing.T) {
	r := newRoute(localProxy(t, 1))
	defer r.Close()
	client := newProbe(r, x509.NewCertPool())
	defer client.transport.CloseIdleConnections()
	old := r.active
	for i := range 10 {
		b := prepareCandidate(context.Background(), request{Key: "bad", Nodes: []string{"invalid"}}, "")
		if b.ms != -2 || b.proxy != nil || r.active != old {
			t.Fatal(i)
		}
		if code := checkSite(context.Background(), client.transport, "http://fixture.invalid/").code; code != 201 {
			t.Fatal(i, code)
		}
	}
	t.Log("10 rejected configurations, actual original HTTP 201 after each")
}

func TestAdapterErrorsAndClosedBusiness(t *testing.T) {
	// HTTPS status belongs to the instrumented client. The transport may only
	// describe observed bytes and adapter errors.
	for _, code := range []int{200, 403, 503, 206} {
		srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(code); w.Write([]byte("test")) }))
		client := srv.Client()
		for range 10 {
			resp, err := client.Get(srv.URL)
			if err != nil || resp.StatusCode != code {
				t.Fatal(err)
			}
			payload, _ := io.ReadAll(resp.Body)
			resp.Body.Close()
			o := newObserver("a", 0, 1, 1)
			s := &session{observer: o}
			f, done := s.observe(time.Now(), adapter.InboundContext{Network: "tcp"}, "node", "default", "example.org", nil)
			f.received(int64(len(payload)))
			done(nil)
			<-o.queue
			<-o.queue
			final := <-o.queue
			if final.state != "received" || final.code != 0 || !slices.Equal(payload, []byte("test")) {
				t.Fatal(final)
			}
		}
		srv.Close()
	}
	for range 10 {
		for reason, code := range map[string]int{"proxy: 403": -15, "proxy authentication required": -14, "proxy: 502": -16, "tls: handshake failed": -11} {
			if actual := observedFailure(errors.New(reason)); actual != code {
				t.Fatal(actual, code)
			}
		}
	}
}
