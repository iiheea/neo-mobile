package main

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	M "github.com/sagernet/sing/common/metadata"
	"io"
	"net"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

// Keep the TUN, rules, DNS proxy name and rate counters stable. Each dial and
// established stream holds its adapter until it closes, including UDP mappings.
type route struct {
	mu      sync.Mutex
	active  *endpoint
	standby chan struct{}
	retired atomic.Int64
}

type endpoint struct {
	p       dialer
	refs    atomic.Int64
	retired *atomic.Int64
}

func (e *endpoint) release() {
	if e != nil && e.refs.Add(-1) == 0 {
		e.p.Close()
		if e.retired != nil {
			e.retired.Add(-1)
		}
	}
}
func (r *route) retire(e *endpoint) {
	if e == nil {
		return
	}
	r.retired.Add(1)
	e.retired = &r.retired
	e.release()
}

func newRoute(p dialer) *route {
	r := &route{standby: make(chan struct{}, 2)}
	r.replace(p)
	return r
}

func (r *route) replace(p dialer) {
	next := &endpoint{p: p}
	next.refs.Store(1)
	r.mu.Lock()
	old := r.active
	r.active = next
	r.mu.Unlock()
	r.retire(old)
}

func (r *route) acquire() *endpoint {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.active.refs.Add(1)
	return r.active
}

type liveStream struct {
	net.Conn
	release func()
}

func (c *liveStream) Close() error { defer c.release(); return c.Conn.Close() }

// sing-box walks Upstream to calculate transport headroom (notably Vision
// padding) and early handshake requirements before relaying a TUN stream.
func (c *liveStream) Upstream() any           { return c.Conn }
func (c *liveStream) ReaderReplaceable() bool { return true }
func (c *liveStream) WriterReplaceable() bool { return true }

func (r *route) Close() error {
	r.mu.Lock()
	old := r.active
	r.active = &endpoint{p: blocked{}}
	r.active.refs.Store(1)
	r.mu.Unlock()
	r.retire(old)
	return nil
}
func (r *route) Type() string { return "selector" }
func (r *route) DialContext(ctx context.Context, m M.Socksaddr) (net.Conn, error) {
	e := r.acquire()
	// A page can open dozens of sockets. Let the core handle each application
	// dial once; never start competing handshakes when the line is congested.
	// Only explicit HTTPS diagnostics get the bounded second attempt.
	if ctx.Value(ownerKey{}) == nil || e.p.Type() != "vless" {
		return e.dial(ctx, m)
	}
	return r.connect(ctx, e, m, 4*time.Second)
}

func (e *endpoint) dial(ctx context.Context, m M.Socksaddr) (net.Conn, error) {
	c, err := e.p.DialContext(ctx, m)
	if err != nil {
		e.release()
		return nil, err
	}
	return &liveStream{c, sync.OnceFunc(e.release)}, nil
}

type dialStatsKey struct{}

// If a diagnostic's TCP/TLS setup stalls, allow one more setup on that same
// endpoint. Only the winning connection will carry the request.
func (r *route) connect(parent context.Context, e *endpoint, m M.Socksaddr, delay time.Duration) (net.Conn, error) {
	defer e.release()
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	type result struct {
		conn net.Conn
		err  error
	}
	ready := make(chan result)
	launch := func(backup bool) {
		e.refs.Add(1)
		meta := m
		go func() {
			if backup {
				defer func() { <-r.standby }()
			}
			c, err := e.dial(ctx, meta)
			select {
			case ready <- result{c, err}:
			case <-ctx.Done():
				if c != nil {
					c.Close()
				}
			}
		}()
	}
	if parent.Err() != nil {
		return nil, parent.Err()
	}
	launch(false)
	timer := time.NewTimer(delay)
	defer timer.Stop()
	waiting := 1
	for {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-timer.C:
			select {
			case r.standby <- struct{}{}:
				if stats, ok := ctx.Value(dialStatsKey{}).(*atomic.Bool); ok {
					stats.Store(true)
				}
				waiting++
				launch(true)
			default:
			}
		case d := <-ready:
			if ctx.Err() != nil {
				if d.conn != nil {
					d.conn.Close()
				}
				return nil, ctx.Err()
			}
			waiting--
			if d.err == nil || waiting == 0 {
				return d.conn, d.err
			}
			switch failureCode(d.err) {
			case -2, -5, -10:
				return nil, d.err
			}
		}
	}
}

type candidate struct {
	details timing
	backup  string
	key     string
	proxy   dialer
	ms      int
	mode    int
	raw     string
}

func prepareCandidate(ctx context.Context, req request, verifiedRaw string) (c candidate) {
	c.key = req.Key
	c.backup = req.Backup
	c.mode = req.Mode
	c.ms = -2
	defer func() {
		if recover() != nil {
			c.ms = -2
		}
	}()
	if req.Mode == 2 {
		c.ms = 0
		return
	}
	if req.Mode < 0 || req.Mode > 1 || len(req.Nodes) != 1 || req.Nodes[0] == "" {
		return
	}
	// A mode change on a verified adapter is a local operation. Never reuse a
	// node merely by label or ID: a feed can replace its actual credentials.
	if req.Nodes[0] == verifiedRaw {
		c.ms = 0
		return
	}
	c.raw = req.Nodes[0]
	node, err := outbound(req.Nodes[0])
	if err != nil {
		return
	}
	p, err := buildBox(node, bootstrap, false)
	if err != nil {
		return
	}
	c.proxy = p
	client := newProbeWithBudget(p, roots, connectionTimeout)
	defer client.transport.CloseIdleConnections()
	c.details = client.preflight(ctx)
	c.ms = c.details.exchange
	return
}

// Read the same private owner pipe through preflight and the entire session.
// EOF must tear down the tunnel even if the parent dies before receiving ready.
func commands(input *bufio.Scanner) <-chan request {
	queue := make(chan request, 16)
	go func() {
		for input.Scan() {
			var req request
			if json.Unmarshal(input.Bytes(), &req) != nil {
				break
			}
			if answerDNS(req) {
				continue
			}
			if len(req.Key) != 36 {
				break
			}
			queue <- req
		}
		os.Exit(0)
	}()
	return queue
}

type routeChecks struct {
	current func(review, context.Context, *observer, *route) review
	next    func(context.Context, request, string) candidate
}

func controlLoop(queue <-chan request, r *route, cfg *session, verifiedRaw string, output io.Writer) {
	routeChecks{current: review.probe, next: prepareCandidate}.control(queue, r, cfg, verifiedRaw, output)
}

// Keep probe I/O separate from the serialized prepare / commit protocol.
// The worker always uses the real network checks. No request field can
// override the probes or give a candidate permission to commit.
func (checks routeChecks) control(queue <-chan request, r *route, cfg *session, verifiedRaw string, output io.Writer) {
	policy := cfg.policy
	var directSince time.Time
	var cancelCheck, cancelSwitch context.CancelFunc
	var active review
	completions := make(chan review)
	var cancelReview context.CancelFunc
	disarm := func() {
		if cancelReview != nil {
			cancelReview()
			cancelReview = nil
		}
		active = review{}
	}
	defer disarm()
	var next candidate
	verified := make(chan candidate)
	done := make(chan struct{})
	defer func() {
		close(done)
		if cancelSwitch != nil {
			cancelSwitch()
		}
		if cancelCheck != nil {
			cancelCheck()
		}
		if next.proxy != nil {
			next.proxy.Close()
		}
	}()
	for {
		select {
		case req, open := <-queue:
			if !open {
				return
			}
			switch req.Op {
			case "cancel-review":
				if active.key == req.Key {
					disarm()
				}
			case "review":
				disarm()
				if cfg.observer == nil || policy.mode.Load() == 2 {
					fmt.Fprintln(output, "review", req.Key, incomplete)
					continue
				}
				ctx, cancel := context.WithCancel(context.Background())
				cancelReview = cancel
				active = cfg.observer.beginReview(req.Key)
				go func(v review) {
					completed := checks.current(v, ctx, cfg.observer, r)
					select {
					case completions <- completed:
					case <-ctx.Done():
					case <-done:
					}
				}(active)
			case "binding":
				code := incomplete
				if o := cfg.observer; o != nil && req.Key == o.identity.Load().operation {
					code = 0
				}
				fmt.Fprintln(output, "binding", req.Key, code)
			case "personal":
				code := -2
				o := cfg.observer
				if o != nil {
					o.guard.Lock()
				}
				if policy.loadRules(req, true) {
					code = 0
					if o != nil {
						e := o.identity.Load()
						o.identifyLocked(e.operation, e.mode, e.version, e.policy)
					}
				}
				if o != nil {
					o.guard.Unlock()
				}
				if code == 0 {
					disarm()
					cfg.reportCapability()
				}
				fmt.Fprintln(output, "personal", req.Key, code)
			case "details":
				if cfg.observer != nil {
					cfg.observer.setDetails(req.Details)
				}
				fmt.Fprintln(output, "details", req.Key, req.Details)
			case "network":
				disarm()
				if cancelCheck != nil {
					cancelCheck()
				}
				if cancelSwitch != nil {
					cancelSwitch()
				}
				if next.proxy != nil {
					next.proxy.Close()
				}
				next = candidate{}
				code := cfg.refreshNetwork(req)
				if code == 0 {
					verifiedRaw = ""
					if o := cfg.observer; o != nil {
						e := o.identity.Load()
						o.identify(e.operation, e.mode, req.Generation, e.policy)
						cfg.reportCapability()
					}
				}
				fmt.Fprintln(output, "network", req.Key, code, req.Generation)
			case "cancel-prepare":
				if next.key == req.Key {
					if cancelSwitch != nil {
						cancelSwitch()
					}
					if next.proxy != nil {
						next.proxy.Close()
					}
					next = candidate{}
				}
			case "sites", "cancel-sites":
				if cancelCheck != nil {
					cancelCheck()
				}
				if req.Op == "sites" {
					ctx, cancel := context.WithCancel(context.Background())
					cancelCheck = cancel
					go checkSites(ctx, cfg, req)
				}
			case "prepare":
				if req.Backup == "" {
					disarm()
				} else if !active.allows(cfg.observer, req.Backup, req.Mode) {
					fmt.Fprintln(output, "candidate", req.Key, incomplete)
					continue
				}
				if cancelSwitch != nil {
					cancelSwitch()
				}
				if next.proxy != nil {
					next.proxy.Close()
				}
				next = candidate{key: req.Key, ms: -2}
				ctx, cancel := context.WithCancel(context.Background())
				cancelSwitch = cancel
				reuse := verifiedRaw
				if req.Backup != "" {
					reuse = ""
				}
				if policy.mode.Load() == 2 && (directSince.IsZero() || time.Since(directSince) > 2*time.Minute) {
					reuse = ""
				}
				go func() {
					c := checks.next(ctx, req, reuse)
					select {
					case verified <- c:
					case <-done:
						if c.proxy != nil {
							c.proxy.Close()
						}
					}
				}()
			case "commit":
				if next.key == req.Key && next.ms >= 0 && req.Key != "" {
					o := cfg.observer
					if o != nil {
						o.guard.Lock()
					}
					if next.backup != "" && !active.allows(cfg.observer, next.backup, next.mode) {
						if o != nil {
							o.guard.Unlock()
						}
						if next.proxy != nil {
							next.proxy.Close()
						}
						next = candidate{}
						fmt.Fprintln(output, "aborted", req.Key, incomplete)
						continue
					}
					disarm()
					if cancelCheck != nil {
						cancelCheck()
					}
					if next.proxy != nil {
						r.replace(next.proxy)
						verifiedRaw = next.raw
						// The new box has independent DoH connections and caches.
					}
					if next.mode == 2 && policy.mode.Load() != 2 {
						directSince = time.Now()
					}
					policy.mode.Store(int32(next.mode))
					if o != nil {
						e := o.identity.Load()
						o.identifyLocked(req.Key, int32(next.mode), e.version, e.policy)
						o.guard.Unlock()
						cfg.reportCapability()
					}
					fmt.Fprintln(output, "applied", req.Key, next.ms)
					next = candidate{}
				} else {
					// A newer prepare or network revision may have won the race.
					fmt.Fprintln(output, "aborted", req.Key, incomplete)
				}
			}
		case v := <-completions:
			if v.key == "" || v.key != active.key {
				continue
			}
			if !v.same(cfg.observer) {
				v.verdict = incomplete
			}
			active = v
			a, b := v.results[0], v.results[1]
			fmt.Fprintln(output, "review", v.key, v.verdict, a.primary, a.alternate, a.total, b.primary, b.alternate, b.total)
		case c := <-verified:
			if c.backup != "" && !active.allows(cfg.observer, c.backup, c.mode) {
				c.ms = incomplete
			}
			if next.key != c.key || c.ms < 0 {
				if c.proxy != nil {
					c.proxy.Close()
				}
				if next.key != c.key {
					continue
				}
			} else {
				next = c
			}
			fmt.Fprintln(output, "candidate", c.key, c.details.report(c.ms))
		}
	}
}
