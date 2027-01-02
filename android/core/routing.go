package main

import (
	"context"
	_ "embed"
	"net/netip"
	"regexp"
	"slices"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	D "github.com/miekg/dns"
)

// Built offline by tools/build-routes.py. Sorted tables avoid a linear rule scan per
// packet and share the embedded strings with the index. Probe workers skip it.
//
//go:embed routes/cn.txt
var cnText string

//go:embed routes/cn-full.txt
var cnFull string

//go:embed routes/cn-regex.txt
var cnRegex string

//go:embed routes/proxy.txt
var remoteText string

//go:embed routes/proxy-full.txt
var remoteFull string

//go:embed routes/tls.txt
var tlsText string

//go:embed routes/tls-full.txt
var tlsFull string

//go:embed routes/cidr.txt
var prefixText string

type destination uint8

const (
	unknown destination = iota
	local
	mainland
	remote
)

// Domain files are generated in byte order. Keep one offset per entry
// into the embedded text instead of a second map of Go string headers.
// buckets[b:b+2] bound the names whose first byte is b.
type domainList struct {
	text    string
	offsets []uint32
	buckets [257]uint32
}

func sortedDomains(raw string) domainList {
	list := domainList{text: raw, offsets: make([]uint32, 0, strings.Count(raw, "\n")+2)}
	for start := 0; start < len(raw); {
		end := strings.IndexByte(raw[start:], '\n')
		if end < 0 {
			end = len(raw) - start
		}
		list.offsets = append(list.offsets, uint32(start))
		list.buckets[int(raw[start])+1]++
		start += end + 1
	}
	list.offsets = append(list.offsets, uint32(len(raw)))
	for i := 1; i < len(list.buckets); i++ {
		list.buckets[i] += list.buckets[i-1]
	}
	return list
}

func (list *domainList) contains(name string) bool {
	if name == "" {
		return false
	}
	b := int(name[0])
	lo, hi := list.buckets[b], list.buckets[b+1]
	if lo == hi {
		return false
	}
	offsets := list.offsets[lo : hi+1]
	_, found := sort.Find(int(hi-lo), func(i int) int {
		line := list.text[offsets[i]:offsets[i+1]]
		return strings.Compare(name, strings.TrimSuffix(strings.TrimSuffix(line, "\n"), "\r"))
	})
	return found
}

type routeIndex struct {
	cn, proxy, tls, tlsExact domainList
	exact                    map[string]destination
	patterns                 []*regexp.Regexp
	prefixes                 []netip.Prefix
}

var index = sync.OnceValue(func() *routeIndex {
	t := &routeIndex{
		cn: sortedDomains(cnText), proxy: sortedDomains(remoteText), tls: sortedDomains(tlsText), tlsExact: sortedDomains(tlsFull),
		exact:    make(map[string]destination, strings.Count(cnFull, "\n")+strings.Count(remoteFull, "\n")),
		prefixes: make([]netip.Prefix, 0, strings.Count(prefixText, "\n")),
	}
	for name := range strings.FieldsSeq(cnFull) {
		t.exact[name] = mainland
	}
	for name := range strings.FieldsSeq(remoteFull) {
		t.exact[name] = remote
	}
	for pattern := range strings.FieldsSeq(cnRegex) {
		t.patterns = append(t.patterns, regexp.MustCompile(pattern))
	}
	for p := range strings.FieldsSeq(prefixText) {
		t.prefixes = append(t.prefixes, netip.MustParsePrefix(p))
	}
	return t
})

func (t *routeIndex) domain(host string) destination {
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	if host == "" || len(host) > 253 || host[0] == '.' || strings.Contains(host, "..") {
		return unknown
	}
	if d := t.exact[host]; d != unknown {
		return d
	}
	// Specific CDN rules take precedence over a broader international suffix.
	if strings.HasSuffix(host, ".akamaized.net") || strings.Contains(host, ".awsdns-cn-") {
		for _, re := range t.patterns {
			if re.MatchString(host) {
				return mainland
			}
		}
	}
	for suffix := host; ; {
		switch suffix {
		case "lan", "local", "localhost", "home.arpa", "localdomain", "internal":
			return local
		}
		if t.proxy.contains(suffix) {
			return remote
		}
		if t.cn.contains(suffix) {
			return mainland
		}
		_, next, ok := strings.Cut(suffix, ".")
		if !ok {
			break
		}
		suffix = next
	}
	return unknown
}

var carrierNAT = netip.MustParsePrefix("100.64.0.0/10")
var nat64 = netip.MustParsePrefix("64:ff9b::/96")

func (t *routeIndex) address(ip netip.Addr) destination {
	if !ip.IsValid() {
		return unknown
	}
	ip = ip.Unmap()
	if nat64.Contains(ip) {
		b := ip.As16()
		ip = netip.AddrFrom4([4]byte(b[12:]))
	}
	if ip.IsPrivate() || ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip.IsMulticast() || carrierNAT.Contains(ip) {
		return local
	}
	// build-routes.py sorts and collapses disjoint networks. The only possible
	// match is the last network whose starting address is <= the target.
	i, found := slices.BinarySearchFunc(t.prefixes, ip, func(p netip.Prefix, a netip.Addr) int { return p.Addr().Compare(a) })
	if found || (i > 0 && t.prefixes[i-1].Contains(ip)) {
		return mainland
	}
	return remote
}

// The policy is installed once. DNS, TUN and checks all observe the same mode;
// changing it leaves sing-box's fake mappings, NAT, streams and counters intact.
type routingPolicy struct {
	mode     atomic.Int32
	table    *routeIndex
	classify *addressCache
	network  atomic.Pointer[networkRoute]
	extra    atomic.Pointer[exactRules]
}

type networkRoute struct {
	cache      *addressCache
	custom     netip.Prefix
	generation int64
	offline    bool
}

func (p *routingPolicy) resetNetwork(req request) {
	n := &networkRoute{generation: req.Generation, offline: req.Offline}
	if p.classify != nil && !req.Private && !req.Offline {
		n.cache = newAddressCache(p.classify.lookup)
		n.cache.v4, n.cache.v6 = req.IPv4, req.IPv6
	}
	if prefix, err := netip.ParsePrefix(req.NAT64); err == nil && prefix.Addr().Is6() {
		switch prefix.Bits() {
		case 32, 40, 48, 56, 64, 96:
			n.custom = prefix.Masked()
		}
	}
	p.network.Store(n)
}
func translatedAddress(ip netip.Addr, prefix netip.Prefix) netip.Addr {
	if !prefix.IsValid() || !prefix.Contains(ip) {
		return ip
	}
	b := ip.As16()
	var v4 [4]byte
	pos := prefix.Bits() / 8
	for i := range v4 {
		if pos == 8 {
			pos++
		}
		v4[i] = b[pos]
		pos++
	}
	return netip.AddrFrom4(v4)
}
func (p *routingPolicy) Adapter() string {
	if p.mode.Load() == 2 {
		return "DIRECT"
	}
	return "RainNode"
}

// Use real addresses for domestic apps, including SDKs which validate DNS
// replies. Other domains keep their mappings across a subsequent mode change.
func (p *routingPolicy) MatchDomain(host string) bool {
	d := p.table.domain(host)
	return d == local || (d == mainland && p.mode.Load() != 1)
}

// A fast A answer on its own cannot rule out a slower, overseas AAAA.
// Accept a successful empty family, never an unavailable one. Cache a
// positive decision for at most the shortest DNS lifetime, capped at 60s.
type addressAnswer struct {
	ips []netip.Addr
	ttl time.Duration
}
type addressLookup func(context.Context, string) (addressAnswer, error)

func classificationLookup(exchange func(context.Context, *D.Msg) (*D.Msg, error)) addressLookup {
	return func(ctx context.Context, host string) (addressAnswer, error) {
		replies := make(chan *D.Msg, 2)
		ctx, cancel := context.WithCancel(ctx)
		defer cancel()
		for _, kind := range []uint16{D.TypeA, D.TypeAAAA} {
			go func() {
				m, err := exchange(ctx, new(D.Msg).SetQuestion(D.Fqdn(host), kind))
				if err != nil {
					m = nil
				}
				replies <- m
			}()
		}
		answer := addressAnswer{ttl: time.Minute}
		for range 2 {
			select {
			case <-ctx.Done():
				return addressAnswer{}, ctx.Err()
			case m := <-replies:
				if m == nil || m.Rcode != D.RcodeSuccess || m.Truncated {
					return addressAnswer{}, invalid
				}
				for _, rr := range m.Answer {
					answer.ttl = min(answer.ttl, time.Duration(rr.Header().Ttl)*time.Second)
					var raw []byte
					switch r := rr.(type) {
					case *D.A:
						raw = r.A
					case *D.AAAA:
						raw = r.AAAA
					default:
						continue
					}
					ip, ok := netip.AddrFromSlice(raw)
					if !ok {
						return addressAnswer{}, invalid
					}
					answer.ips = append(answer.ips, ip.Unmap())
				}
			}
		}
		return answer, nil
	}
}

// Coalesce all sockets for an unlisted host. Only real connection attempts
// can start lookups. Never contact a site just to determine its country.
// A decision persists for 30 s, independent of address TTL. A late positive
// after the 850 ms budget may never flip a login already using the node.
// If a direct name stops qualifying, fail that dial until it can be safely
// rechecked. Never reuse an expired IP to keep a path apparently healthy.
type decision struct {
	mu      sync.Mutex
	until   time.Time
	refresh time.Time
	expires time.Time
	chosen  bool
	direct  bool
	ips     []netip.Addr
}
type addressCache struct {
	lookup    addressLookup
	mu        sync.Mutex
	entries   map[string]*decision
	slots     chan struct{}
	v4, v6    bool
	now       func() time.Time
	budget    time.Duration
	fullUntil time.Time
}

func newAddressCache(lookup addressLookup) *addressCache {
	return &addressCache{lookup: lookup, entries: make(map[string]*decision), slots: make(chan struct{}, 12),
		now: time.Now, budget: 850 * time.Millisecond}
}
func (a *addressCache) entry(host string) *decision {
	a.mu.Lock()
	defer a.mu.Unlock()
	now := a.now()
	if d := a.entries[host]; d != nil && d.until.After(now) {
		return d
	}
	if a.fullUntil.After(now) {
		return nil
	}
	if len(a.entries) >= 2048 {
		for k, v := range a.entries {
			if !v.until.After(now) {
				delete(a.entries, k)
			}
		}
		if len(a.entries) >= 2048 {
			a.fullUntil = now.Add(30 * time.Second)
			return nil
		}
	}
	d := &decision{until: now.Add(30 * time.Second)}
	a.entries[host] = d
	return d
}
func (a *addressCache) resolve(raw string) netip.Addr {
	ips, _ := a.decide(raw)
	if len(ips) == 0 {
		return netip.Addr{}
	}
	return ips[0]
}
func (a *addressCache) decide(raw string) ([]netip.Addr, bool) {
	host := strings.ToLower(strings.TrimSuffix(raw, "."))
	if len(host) > 253 || !strings.Contains(host, ".") || strings.Contains(host, "..") || strings.HasSuffix(host, ".invalid") {
		return nil, false
	}
	d := a.entry(host)
	if d == nil {
		return nil, false
	}
	d.mu.Lock()
	defer d.mu.Unlock()
	now := a.now()
	if d.chosen {
		if !d.direct {
			return nil, false
		}
		if d.expires.After(now) && len(d.ips) > 0 {
			return d.ips, false
		}
		if d.refresh.After(now) {
			return nil, true
		}
	}
	d.chosen = true
	d.ips = nil
	d.refresh = now.Add(time.Second)
	select {
	case a.slots <- struct{}{}:
	default:
		return nil, d.direct
	}
	ctx, cancel := context.WithTimeout(context.Background(), a.budget)
	defer cancel()
	result := make(chan addressAnswer, 1)
	go func() {
		ans, err := a.lookup(ctx, host)
		<-a.slots
		if err != nil {
			ans = addressAnswer{}
		}
		result <- ans
	}()
	var answer addressAnswer
	select {
	case <-ctx.Done():
		return nil, d.direct
	case answer = <-result:
	}
	// A suspended process may receive a ready reply before its timer
	// goroutine runs. Use elapsed time as well as the cancellation signal.
	received := a.now()
	if ctx.Err() != nil || !received.Before(now.Add(a.budget)) || len(answer.ips) == 0 || answer.ttl <= 0 {
		return nil, d.direct
	}
	var v4, v6 []netip.Addr
	for _, ip := range answer.ips {
		if index().address(ip) != mainland {
			return nil, d.direct
		}
		if ip.Is4() && (a.v4 || !a.v6) {
			v4 = append(v4, ip)
		}
		if ip.Is6() && (a.v6 || !a.v4) {
			v6 = append(v6, ip)
		}
	}
	if len(v4)+len(v6) == 0 {
		return nil, d.direct
	}
	d.direct = true
	d.ips = append(v4, v6...)
	d.expires = received.Add(answer.ttl)
	d.refresh = d.expires
	return d.ips, false
}

type flowTarget struct {
	Host, NetWork string
	DstIP         netip.Addr
	Fake          bool
	Addresses     []netip.Addr
	Prefer6       bool
}

func directDestination(m *flowTarget) string {
	// The application already chose an address from a real DNS reply. Keep
	// it, including for HTTPDNS, instead of looking up the mapped name again.
	if m.DstIP.IsValid() {
		m.Host = ""
	}
	return "DIRECT"
}

func (p *routingPolicy) Match(m *flowTarget) string {
	name, _ := p.match(m)
	return name
}

// Capture the reason with the actual route. Logging must not reread a
// website block, repeat classification or use a newer set of exceptions.
func (p *routingPolicy) match(m *flowTarget) (string, string) {
	mode := p.mode.Load()
	if mode == 2 {
		return directDestination(m), "mode"
	}
	network := p.network.Load()
	ip := m.DstIP
	cache := p.classify
	if network != nil {
		cache = network.cache
		ip = translatedAddress(ip, network.custom)
	}
	addr := p.table.address(ip)
	host := p.table.domain(m.Host)
	if addr == local || host == local {
		return directDestination(m), "lan"
	}
	if mode == 1 {
		return "RainNode", "mode"
	}
	if host == remote {
		return "RainNode", "protected"
	}
	custom := p.extra.Load()
	if host == unknown && !ip.IsValid() {
		if name, reason := custom.choose(m.Host); name != "" {
			return name, reason
		}
		// These are exact web origins, never suffixes, direct routes or
		// hints for IP-only traffic. Honor saved exceptions before them.
		if listedWebsite(m.Host) {
			return "RainNode", "protected"
		}
	}
	if host == mainland || addr == mainland {
		return directDestination(m), "mainland"
	}
	if !m.DstIP.IsValid() && m.Host != "" && m.Fake && cache != nil {
		ips, blocked := cache.decide(m.Host)
		if p.mode.Load() != mode || p.network.Load() != network {
			return p.Adapter(), "mode"
		}
		if current := p.extra.Load(); current != custom {
			if name, reason := current.choose(m.Host); name != "" {
				return name, reason
			}
		}
		if blocked {
			return "BLOCK", "unmapped"
		}
		if len(ips) > 0 {
			m.Host = ""
			m.Addresses = slices.Clone(ips)
			if m.Prefer6 {
				slices.SortStableFunc(m.Addresses, func(a, b netip.Addr) int { return b.BitLen() - a.BitLen() })
			}
			m.DstIP = m.Addresses[0]
			return "DIRECT", "classified"
		}
	}
	return "RainNode", "default"
}
