package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing-box/adapter"
	N "github.com/sagernet/sing/common/network"
	"golang.org/x/net/publicsuffix"
)

// A flow is not an HTTP request. Only report bytes observed at the TUN and
// locally verifiable failures. Never forward an upstream error string.
type evidence struct {
	operation string
	version   int64
	mode      int32
	policy    int64
}
type observation struct {
	udp *udpChoice
	// The two relay directions may finish on different goroutines. Serialize
	// their observation callbacks with close, never the socket reads or writes.
	events sync.Mutex
	closed bool
	owner  *evidence
	evidence
	id              uint64
	epoch           int64
	start           time.Time
	proto           string
	host            string
	family          int
	port            uint16
	path, why       string
	up, down, first atomic.Int64
	obs             *observer
}
type sample struct {
	event           *observation
	at              time.Time
	state           string
	up, down, first int64
	code            int
}
type observer struct {
	udp       map[udpPair]*udpHistory
	guard     sync.Mutex // serialize route identity changes with first-byte evidence
	peak      atomic.Int64
	peakQueue atomic.Int64
	progress  atomic.Uint64
	sequence  atomic.Uint64
	details   atomic.Int64
	active    atomic.Int64
	lossMu    sync.Mutex // serialize overflow accounting with capture boundaries
	overflow  atomic.Int64
	identity  atomic.Pointer[evidence]
	queue     chan sample
	urgent    chan sample
	health    healthWindow
	summary   atomic.Uint64
	last      atomic.Uint64
}

func newObserver(key string, mode int, version int64, epoch int64) *observer {
	o := &observer{queue: make(chan sample, 512), urgent: make(chan sample, 256)}
	o.identify(key, int32(mode), version, 0)
	o.details.Store(epoch)
	return o
}
func (s *session) reportCapability() {
	if s.observer == nil || s.policy.mode.Load() == 2 {
		return
	}
	e := s.proxy.acquire()
	defer e.release()
	if k, ok := e.p.(*kernel); ok {
		for _, n := range k.out.Network() {
			if n == "udp" {
				return
			}
		}
		s.observer.summary.Or(16)
	}
}
func (o *observer) identify(key string, mode int32, version, policy int64) {
	o.guard.Lock()
	defer o.guard.Unlock()
	o.identifyLocked(key, mode, version, policy)
}
func (o *observer) identifyLocked(key string, mode int32, version, policy int64) {
	o.udp = nil
	o.identity.Store(&evidence{key, version, mode, policy})
	o.health.reset()
	o.summary.Store(0)
	o.last.Store(0)
}
func (o *observer) publish(v sample) {
	if v.event.epoch == 0 || v.event.epoch != o.details.Load() {
		return
	}
	trackMax(&o.peakQueue, int64(len(o.queue)+len(o.urgent)+1))
	select {
	case o.queue <- v:
		return
	default:
	}
	if v.code != 0 || v.state == "ended" && v.up > 0 && v.down == 0 {
		select {
		case o.urgent <- v:
			return
		default:
		}
	}
	o.lossMu.Lock()
	if v.event.epoch == o.details.Load() {
		o.overflow.Add(1)
	}
	o.lossMu.Unlock()
}
func (o *observer) setDetails(epoch int64) {
	o.lossMu.Lock()
	if o.details.Swap(epoch) != epoch {
		o.overflow.Store(0)
	}
	o.lossMu.Unlock()
}
func validHost(host string) string {
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	if ip, e := netip.ParseAddr(host); e == nil && ip.Zone() == "" {
		return ip.String()
	}
	if len(host) < 1 || len(host) > 253 || host[0] == '.' || strings.Contains(host, "..") {
		return "-"
	}
	for _, c := range host {
		if !(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '-' || c == '_') {
			return "-"
		}
	}
	return host
}

func (o *observer) run(ctx context.Context, out io.Writer) {
	send := func(s sample) {
		f := s.event
		if f.epoch == 0 || f.epoch != o.details.Load() {
			return
		}
		fmt.Fprintln(out, "flow", f.epoch, f.id, f.operation, f.version, f.mode, f.policy, f.proto, f.family, f.port,
			validHost(f.host), f.path, f.why, s.state, s.code, s.up, s.down, s.first, s.at.Sub(f.start).Milliseconds(), f.start.UnixMilli())
	}
	for {
		select {
		case <-ctx.Done():
			return
		case s := <-o.urgent:
			// Overflow is FIFO for a given flow. Flush queued starts before
			// the terminal priority event, even when the writer was blocked.
			for range len(o.queue) {
				select {
				case <-ctx.Done():
					return
				case prior := <-o.queue:
					send(prior)
				}
			}
			send(s)
		case s := <-o.queue:
			send(s)
		}
	}
}

// Flags represent positive, current-route facts only. 1 TCP received,
// 2 outbound UDP sent, 4 UDP replied, 8 TCP fault threshold reached,
// 16 unsupported UDP. These never initiate another connection by themselves.
func (o *observer) flags() uint64 {
	flags := o.summary.Load()
	if o.health.failing(time.Now()) {
		flags |= 8
	}
	return flags
}
func (o *observer) status(out io.Writer) {
	o.lossMu.Lock()
	epoch, lost := o.details.Load(), o.overflow.Swap(0)
	o.lossMu.Unlock()
	if lost > 0 && epoch != 0 {
		fmt.Fprintln(out, "gap", epoch, lost)
	}
	o.guard.Lock()
	flags := o.flags()
	e := o.identity.Load()
	changed := o.last.Swap(flags) != flags
	o.guard.Unlock()
	if changed {
		fmt.Fprintln(out, "health", e.operation, flags, e.version)
	}
}

type outage struct {
	t     time.Time
	group string
}
type healthWindow struct {
	mu      sync.Mutex
	trouble []outage
}

func (h *healthWindow) reset() { h.mu.Lock(); h.trouble = nil; h.mu.Unlock() }
func (h *healthWindow) fail(t time.Time, host string) {
	// System validation can enter the VPN as ordinary app traffic. We
	// cannot distinguish an encrypted connectivity check from another
	// request on that host. Keep the log, but never count these exact
	// targets as a second independently failing service. Success may
	// still veto a switch. No payload or URL inspection is involved.
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	switch host {
	case "www.gstatic.com", "cp.cloudflare.com", "connectivitycheck.gstatic.com", "www.google.com", "play.googleapis.com":
		return
	}
	if !canonicalHost(host) {
		return
	}
	base, err := publicsuffix.EffectiveTLDPlusOne(host)
	if err != nil {
		return
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if len(h.trouble) >= 32 {
		h.trouble = h.trouble[1:]
	}
	h.trouble = append(h.trouble, outage{t, base})
}
func (h *healthWindow) failing(now time.Time) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	n := 0
	first := ""
	varied := false
	for _, x := range h.trouble {
		if now.Sub(x.t) > 20*time.Second || x.t.After(now) {
			continue
		}
		n++
		if first == "" {
			first = x.group
		}
		if x.group != first {
			varied = true
		}
	}
	return n >= 3 && varied
}

// Only a failure from the HTTP proxy's CONNECT handshake may carry these
// codes. A target hostname or an HTTP status from a site is not evidence.
func proxyHandshakeCode(message string) int {
	m := strings.ToLower(strings.TrimSpace(message))
	if m == "proxy authentication required" || m == "proxy requires authentication" {
		return -14
	}
	_, detail, routed := strings.Cut(m, "using outbound/http[rainnode]: ")
	if !routed {
		var proxy bool
		detail, proxy = strings.CutPrefix(m, "proxy: ")
		if !proxy {
			return 0
		}
	}
	if detail == "authentication required" {
		return -14
	}
	status := strings.TrimPrefix(detail, "unexpected status: ")
	token, _, _ := strings.Cut(status, " ")
	switch token {
	case "407":
		return -14
	case "403":
		return -15
	case "502":
		return -16
	}
	return 0
}
func observedFailure(err error) int {
	if err == nil || errors.Is(err, context.Canceled) || errors.Is(err, io.EOF) || errors.Is(err, io.ErrClosedPipe) || errors.Is(err, net.ErrClosed) {
		return 0
	}
	return failureCode(err)
}

func (s *session) capture() int64 {
	if s.observer == nil {
		return 0
	}
	return s.observer.details.Load()
}
func (s *session) observe(start time.Time, meta adapter.InboundContext, path, why, host string, done N.CloseHandlerFunc) (*observation, N.CloseHandlerFunc) {
	return s.observeAt(s.capture(), start, meta, path, why, host, done)
}
func (s *session) observeAt(epoch int64, start time.Time, meta adapter.InboundContext, path, why, host string, done N.CloseHandlerFunc) (*observation, N.CloseHandlerFunc) {
	o := s.observer
	if o == nil {
		return nil, done
	}
	owner := o.identity.Load()
	f := &observation{owner: owner, evidence: *owner, id: o.sequence.Add(1), epoch: epoch, obs: o,
		start: start, proto: meta.Network, host: host, family: 4, port: meta.Destination.Port, path: path, why: why}
	ip := meta.Destination.Addr
	if meta.FakeIP || meta.Domain != "" && meta.OriginDestination.Addr.IsValid() {
		ip = meta.OriginDestination.Addr
	}
	if ip.Is6() {
		f.family = 6
	}
	if f.host == "" && ip.IsValid() && !meta.FakeIP {
		f.host = ip.Unmap().String()
	}
	trackMax(&o.peak, o.active.Add(1))
	if f.epoch != 0 {
		o.publish(sample{event: f, at: time.Now(), state: "open"})
	}
	return f, N.OnceClose(func(err error) {
		f.events.Lock()
		f.closed = true
		up, down, first := f.up.Load(), f.down.Load(), f.first.Load()
		f.events.Unlock()
		o.active.Add(-1)
		code := observedFailure(err)
		state := "ended"
		if down > 0 {
			state = "received"
		}
		if code != 0 {
			state = "error"
		}
		if path == "reject" {
			state = "blocked"
			code = -13
		}
		if down == 0 && code != 0 && path == "node" && f.proto == "tcp" && f.host != "" {
			o.guard.Lock()
			if f.current() {
				switch code {
				case -3, -5, -6, -7, -8, -10, -11, -14, -15, -16:
					o.health.fail(time.Now(), f.host)
				}
			}
			o.guard.Unlock()
		}
		if f.epoch != 0 {
			o.publish(sample{f, time.Now(), state, up, down, first, code})
		}
		if done != nil {
			done(err)
		}
	})
}
func (f *observation) current() bool { return f.path == "node" && f.obs.identity.Load() == f.owner }
func (f *observation) sent(n int64) {
	if n <= 0 {
		return
	}
	uploaded.Add(n)
	f.events.Lock()
	defer f.events.Unlock()
	if f.closed {
		return
	}
	if f.up.Add(n) == n && f.proto == "udp" {
		f.obs.guard.Lock()
		if f.udp != nil {
			f.udp.sent(time.Now())
		}
		if f.current() {
			if f.down.Load() > 0 {
				f.obs.summary.Or(6)
			} else {
				f.obs.summary.Or(2)
			}
		}
		f.obs.guard.Unlock()
	}
}
func (f *observation) received(n int64) {
	if n <= 0 {
		return
	}
	downloaded.Add(n)
	f.events.Lock()
	defer f.events.Unlock()
	if f.closed || f.down.Add(n) != n {
		return
	}
	t := time.Now()
	f.first.Store(max(1, t.Sub(f.start).Milliseconds()))
	f.obs.guard.Lock()
	if f.udp != nil {
		f.udp.received()
	}
	if f.current() {
		if f.proto == "udp" {
			if f.up.Load() > 0 {
				f.obs.summary.Or(4)
			}
		} else {
			f.obs.progress.Add(1)
			f.obs.summary.Or(1)
			f.obs.health.reset()
		}
	}
	f.obs.guard.Unlock()
	if f.epoch != 0 {
		f.obs.publish(sample{event: f, at: t, state: "first", up: f.up.Load(), down: n, first: f.first.Load()})
	}
}
func (s *session) observeDNS(host string, kind uint16, reason string, code int, start time.Time, capture int64, owner *evidence) {
	o := s.observer
	if o == nil || capture == 0 || o.details.Load() != capture || owner == nil {
		return
	}
	f := &observation{evidence: *owner, id: o.sequence.Add(1), epoch: capture, obs: o,
		start: start, proto: "dns", host: host, port: 53, path: "dns", why: reason}
	if kind == 1 {
		f.family = 4
	} else if kind == 28 {
		f.family = 6
	}
	o.publish(sample{event: f, at: time.Now(), state: "dns", code: code})
}

func trackMax(peak *atomic.Int64, n int64) {
	for before := peak.Load(); n > before && !peak.CompareAndSwap(before, n); before = peak.Load() {
	}
}
func (s *session) resources(out io.Writer) {
	if o := s.observer; o != nil {
		fmt.Fprintln(out, "resources", o.active.Load(), o.peak.Load(), len(o.queue)+len(o.urgent), o.peakQueue.Load(), s.proxy.retired.Load())
	}
}
