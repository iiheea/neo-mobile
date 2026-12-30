package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	M "github.com/sagernet/sing/common/metadata"
	"net"
	"net/http"
	"net/http/httptrace"
	"os"
	"sync"
	"time"
)

const probeTimeout = 8 * time.Second
const connectionTimeout = 12 * time.Second
const maxWarm = 12

type probe struct {
	proxy     dialer
	transport *http.Transport
}

// net/http detaches connection attempts from request cancellation to allow
// pooling. Keep a reference to the initiating deadline for these private dials.
type ownerKey struct{}

func dialOwner(ctx context.Context) context.Context { return context.WithValue(ctx, ownerKey{}, ctx) }

// A private transport per exact outbound. The HTTP client must never fall back
// to the default direct transport, system proxy, or another node's socket.
func newProbe(p dialer, roots *x509.CertPool) *probe {
	return newProbeWithBudget(p, roots, probeTimeout)
}

func newProbeWithBudget(p dialer, roots *x509.CertPool, timeout time.Duration) *probe {
	tr := &http.Transport{
		DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			dst := M.ParseSocksaddr(address)
			ctx, cancel := context.WithTimeout(ctx, timeout)
			defer cancel()
			if owner, ok := ctx.Value(ownerKey{}).(context.Context); ok {
				stop := context.AfterFunc(owner, cancel)
				defer stop()
			}
			conn, err := p.DialContext(ctx, dst)
			if err != nil {
				return nil, err
			}
			return diagnosticConn{conn}, nil
		},
		TLSClientConfig: &tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12},
		MaxIdleConns:    1, MaxIdleConnsPerHost: 1, IdleConnTimeout: 12 * time.Second,
		TLSHandshakeTimeout: timeout, MaxResponseHeaderBytes: 32 << 10,
		DisableCompression: true,
	}
	return &probe{p, tr}
}

func (p *probe) close() { p.transport.CloseIdleConnections(); p.proxy.Close() }

type timing struct {
	exchange, reused   int
	primary, alternate int // 0 not started, -12 interrupted by other target
	winner             int
	total              int64
	offset, dial, tls  int64
	hasHandshake       bool
}

// Keep the result at its original position. Only completed measurements
// carry phase data. No host names or configurations cross this boundary.
func (t timing) report(code int) string {
	if code != t.exchange || (t.primary == 0 && t.alternate == 0) {
		return fmt.Sprint(code)
	}
	dial, handshake := int64(-1), int64(-1)
	if t.exchange > 0 && t.hasHandshake && t.reused == 0 {
		dial, handshake = t.dial, t.tls
	}
	return fmt.Sprintf("%d %d %d %d %d %d %d %d",
		code, t.winner, t.primary, t.alternate, t.total, t.offset, dial, handshake)
}

// Start measuring only once the authenticated connection is ready. The 8s
// deadline still includes dialing and TLS. RoundTrip never follows a redirect.
func (p *probe) measure(url string) timing {
	ctx, cancel := context.WithTimeout(context.Background(), probeTimeout)
	defer cancel()
	return p.sample(ctx, url)
}

func (p *probe) sample(ctx context.Context, url string) timing {
	var mu sync.Mutex
	begin := time.Now()
	var ready, handshakeStart, handshakeEnd time.Time
	var reused int
	trace := &httptrace.ClientTrace{
		TLSHandshakeStart: func() {
			mu.Lock()
			handshakeStart = time.Now()
			handshakeEnd = time.Time{}
			mu.Unlock()
		},
		TLSHandshakeDone: func(_ tls.ConnectionState, err error) {
			if err == nil {
				mu.Lock()
				handshakeEnd = time.Now()
				mu.Unlock()
			}
		},
		GotConn: func(i httptrace.GotConnInfo) {
			mu.Lock()
			defer mu.Unlock()
			ready = time.Now()
			reused = 0
			if i.Reused {
				reused = 1
			}
		},
	}
	req, err := http.NewRequestWithContext(httptrace.WithClientTrace(dialOwner(ctx), trace), http.MethodHead, url, nil)
	if err != nil {
		return timing{exchange: -2}
	}
	req.Header.Set("Cache-Control", "no-cache, no-store")
	resp, err := p.transport.RoundTrip(req)
	end := time.Now()
	if err != nil {
		return timing{exchange: failureCode(err)}
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusNoContent {
		return timing{exchange: -9}
	}
	mu.Lock()
	defer mu.Unlock()
	if ready.IsZero() {
		return timing{exchange: -1}
	}
	result := timing{exchange: max(1, int(end.Sub(ready).Milliseconds())), reused: reused}
	if reused == 0 && !handshakeStart.Before(begin) && !handshakeEnd.Before(handshakeStart) && !handshakeEnd.After(ready) {
		result.hasHandshake = true
		result.dial = handshakeStart.Sub(begin).Milliseconds()
		result.tls = handshakeEnd.Sub(handshakeStart).Milliseconds()
	}
	return result
}

// Race two independent, verified HTTPS endpoints within one deadline. A healthy
// primary normally costs just one HEAD. Never fall back to a different route.
func (p *probe) validate(parent context.Context) timing {
	return race204(parent, probeTimeout, p.sample)
}

// Connection setup is interactive and must tolerate a slow first handshake.
// Keep the shorter latency-test budget for the list's batch measurements.
func (p *probe) preflight(parent context.Context) timing {
	return race204(parent, connectionTimeout, p.sample)
}

// Direct mode should not depend on access to either foreign 204 endpoint.
// These are the two direct HTTPS sentinels used by the previous Android app.
func (p *probe) validateDirect(parent context.Context) timing {
	return raceTargets(parent, connectionTimeout, "https://www.baidu.com/", "https://www.qq.com/", func(ctx context.Context, url string) timing {
		start := time.Now()
		code := siteRequest(ctx, p.transport, url)
		if code >= 200 && code < 300 {
			return timing{exchange: max(1, int(time.Since(start).Milliseconds()))}
		}
		if code > 0 {
			code = -9
		}
		return timing{exchange: code}
	})
}

func race204(parent context.Context, budget time.Duration, sample func(context.Context, string) timing) timing {
	return raceTargets(parent, budget, pingURL, "https://cp.cloudflare.com/generate_204", sample)
}

func raceTargets(parent context.Context, budget time.Duration, primary, backup string, sample func(context.Context, string) timing) timing {
	ctx, cancel := context.WithTimeout(parent, budget)
	defer cancel()
	begin := time.Now()
	results := make(chan timing, 2)
	scores := [2]int{}
	finish := func(r timing) timing {
		r.primary, r.alternate = scores[0], scores[1]
		r.total = time.Since(begin).Milliseconds()
		return r
	}
	// Timer notifications can be delivered late under load. A delayed
	// success must never approve a candidate past the actual deadline.
	deadline, _ := ctx.Deadline()
	expired := func() bool { return ctx.Err() != nil || !time.Now().Before(deadline) }
	interrupted := func() timing {
		if errors.Is(ctx.Err(), context.Canceled) {
			return finish(timing{exchange: incomplete})
		}
		for i, c := range scores {
			if c == incomplete {
				scores[i] = -3
			}
		}
		return finish(timing{exchange: -3})
	}
	if expired() {
		return interrupted()
	}
	launch := func(url string) {
		index := 0
		if url == backup {
			index = 1
		}
		scores[index] = incomplete
		go func() {
			offset := time.Since(begin).Milliseconds()
			if expired() {
				results <- timing{exchange: incomplete, winner: index + 1}
				return
			}
			r := sample(ctx, url)
			r.offset = offset
			r.winner = index + 1
			results <- r
		}()
	}
	launch(primary)
	// An interactive connection should not spend 2.67s on a single
	// unresponsive test site. Keep the overall HTTPS deadline and the
	// normal, low-traffic stagger for batch latency measurements.
	stagger := min(budget, probeTimeout) / 3
	if budget == connectionTimeout {
		stagger = 800 * time.Millisecond
	}
	second := time.NewTimer(stagger)
	defer second.Stop()
	var started bool
	failed := 0
	var first timing
	for {
		select {
		case <-ctx.Done():
			return interrupted()
		case <-second.C:
			if expired() {
				return interrupted()
			}
		case r := <-results:
			if expired() {
				return interrupted()
			}
			scores[r.winner-1] = r.exchange
			if r.exchange > 0 || r.exchange == -10 || r.exchange == -2 {
				return finish(r)
			}
			failed++
			if failed == 2 {
				first.winner = 0
				return finish(first)
			}
			first = r
		}
		if !started {
			started = true
			launch(backup)
		}
	}
}

func check204(p dialer, url string) int {
	client := newProbe(p, roots)
	defer client.transport.CloseIdleConnections() // VPN keeps ownership of p
	return client.measure(url).exchange
}

func measureNode(raw string, client *probe, keep bool) (result timing, warm *probe) {
	defer func() {
		if recover() != nil {
			result = timing{exchange: -2}
			warm = nil
		}
		if client != nil && warm == nil {
			client.close()
		}
	}()
	if client == nil {
		node, err := outbound(raw)
		if err != nil {
			return timing{exchange: -2}, nil
		}
		p, err := buildBox(node, bootstrap, false)
		if err != nil {
			return timing{exchange: -2}, nil
		}
		client = newProbe(p, roots)
	}
	result = client.validate(context.Background())
	if keep && result.exchange > 0 {
		warm = client
	}
	return
}

func probeBatch(nodes []string, previous map[string]*probe, parallel int) map[string]*probe {
	return runProbes(nodes, previous, parallel, measureNode, func(i int, result timing, duration int64) {
		fmt.Println(i, result.exchange, result.reused, result.winner, result.primary, result.alternate, duration)
	})
}
func runProbes(nodes []string, previous map[string]*probe, parallel int,
	measure func(string, *probe, bool) (timing, *probe), report func(int, timing, int64)) map[string]*probe {
	var jobs sync.WaitGroup
	if parallel != 1 && parallel != 2 && parallel != 4 {
		parallel = 4
	}
	slots := make(chan struct{}, parallel)
	saved := make([]*probe, len(nodes))
	for i, raw := range nodes {
		client := previous[raw]
		delete(previous, raw)
		slots <- struct{}{}
		jobs.Add(1)
		go func() {
			defer jobs.Done()
			defer func() { <-slots }()
			start := time.Now()
			result, warm := measure(raw, client, len(nodes) <= maxWarm)
			saved[i] = warm
			report(i, result, time.Since(start).Milliseconds())
		}()
	}
	for _, unused := range previous {
		unused.close()
	}
	jobs.Wait()
	next := make(map[string]*probe)
	for i, p := range saved {
		if p == nil {
			continue
		}
		if dup := next[nodes[i]]; dup != nil {
			dup.close()
		}
		next[nodes[i]] = p
	}
	return next
}

func probeLoop(nodes []string, input *bufio.Scanner, parallel int) {
	// A closed owner pipe must stop in-flight dials as well as the idle pool.
	more := make(chan request)
	go func() {
		for input.Scan() {
			var next request
			if json.Unmarshal(input.Bytes(), &next) != nil {
				break
			}
			if answerDNS(next) {
				continue
			}
			if next.Op != "probe" || len(next.Roots) > 0 {
				break
			}
			more <- next
		}
		os.Exit(0)
	}()
	var previous map[string]*probe
	for len(nodes) > 0 && len(nodes) <= 3000 {
		previous = probeBatch(nodes, previous, parallel)
		if len(nodes) > maxWarm {
			break
		}
		select {
		case next := <-more:
			nodes, parallel = next.Nodes, next.Parallel
		case <-time.After(18 * time.Second):
			return
		}
	}
	for _, client := range previous {
		client.close()
	}
}
