package main

import (
	"context"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"fmt"
	"net"
	"net/netip"
	"sync"
	"time"

	D "github.com/miekg/dns"
	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter"

	"github.com/sagernet/sing-box/option"
	SJ "github.com/sagernet/sing/common/json"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

// Each worker receives one immutable trust store and physical network DNS list.
var roots = x509.NewCertPool()
var anchors []string
var bootstrap []string

func platformRoots(der [][]byte) ([]string, error) {
	if len(der) == 0 || len(der) > 1024 {
		return nil, invalid
	}
	pool := x509.NewCertPool()
	var list []string
	for _, b := range der {
		c, err := x509.ParseCertificate(b)
		if err != nil || !c.IsCA {
			return nil, invalid
		}
		pool.AddCert(c)
		list = append(list, string(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: b})))
	}
	roots = pool
	return list, nil
}

type dialer interface {
	DialContext(context.Context, M.Socksaddr) (net.Conn, error)
	Close() error
	Type() string
}

type kernel struct {
	*box.Box
	out      adapter.Outbound
	resolver adapter.DNSRouter
	servers  adapter.DNSTransportManager
	cancel   context.CancelFunc
	close    sync.Once
}

func (k *kernel) Close() error { k.close.Do(func() { k.cancel(); k.Box.Close() }); return nil }
func (k *kernel) Type() string { return k.out.Type() }
func (k *kernel) DialContext(ctx context.Context, dst M.Socksaddr) (net.Conn, error) {
	conn, err := k.out.DialContext(ctx, "tcp", dst)
	if err != nil && k.out.Type() == "http" {
		// Direct probes call the outbound without the router's error prefix.
		if code := proxyHandshakeCode("proxy: " + err.Error()); code != 0 {
			err = fmt.Errorf("proxy: %w", err)
		}
	}
	return conn, err
}
func (k *kernel) exchange(ctx context.Context, msg *D.Msg, tag string) (*D.Msg, error) {
	tr, ok := k.servers.Transport(tag)
	if !ok {
		return nil, invalid
	}
	return k.resolver.Exchange(ctx, msg, adapter.DNSQueryOptions{Transport: tr})
}

// Android may report an IPv6 resolver first even while IPv6 is unavailable.
// Keep an independent secondary resolver and never feed VPN DNS back to itself.
func physicalDNS(servers []string) (string, string) {
	var v4, v6 []string
	seen := make(map[netip.Addr]bool)
	for _, v := range servers {
		a, e := netip.ParseAddr(v)
		a = a.Unmap()
		if e != nil || !a.IsGlobalUnicast() || a.Zone() != "" || seen[a] || tunnelDNS(a, netip.Prefix{}) {
			continue
		}
		seen[a] = true
		if a.Is4() {
			v4 = append(v4, a.String())
		} else {
			v6 = append(v6, a.String())
		}
	}
	list := append(v4, v6...)
	switch len(list) {
	case 0:
		return "223.5.5.5", "1.1.1.1"
	case 1:
		return list[0], ""
	}
	return list[0], list[1]
}

func buildBox(node fields, servers []string, inspectOnly bool) (*kernel, error) {
	server, secondary := physicalDNS(servers)
	return buildBoxAt(node, server, secondary, 53, inspectOnly)
}

func buildBoxAt(node fields, server, secondary string, port uint16, inspectOnly bool) (*kernel, error) {
	dns := []fields{{"type": physicalType, "tag": "bootstrap", "server": server, "secondary": secondary, "server_port": port}}
	final := "bootstrap"
	if node == nil {
		node = fields{"type": "direct", "tag": "DIRECT"}
		dns = append(dns, fields{"type": "https", "tag": "classify", "server": "223.5.5.5"})
	} else if !inspectOnly {
		dns = append(dns, fields{"type": "https", "tag": "remote", "server": "1.1.1.1", "detour": "RainNode"})
		final = "remote"
	}
	cfg := fields{"log": fields{"disabled": true}, "dns": fields{"servers": dns, "final": final, "reverse_mapping": false, "cache_capacity": 2048}, "outbounds": []fields{node}, "route": fields{"final": node["tag"], "default_domain_resolver": fields{"server": "bootstrap", "strategy": "prefer_ipv4"}}}
	if len(anchors) > 0 {
		cfg["certificate"] = fields{"store": "none", "certificate": anchors}
	}
	raw, err := json.Marshal(cfg)
	if err != nil {
		return nil, err
	}
	parent, cancel := context.WithCancel(context.Background())
	ok := false
	defer func() {
		if !ok {
			cancel()
		}
	}()
	ctx := withPhysicalDNS(service.ContextWithDefaultRegistry(parent))
	var options option.Options
	if err = SJ.UnmarshalContext(ctx, raw, &options); err != nil {
		return nil, err
	}
	instance, err := box.New(box.Options{Context: ctx, Options: options})
	if err != nil {
		return nil, err
	}
	if !inspectOnly {
		if err = instance.Start(); err != nil {
			return nil, err
		}
	}
	k := &kernel{Box: instance, out: instance.Outbound().Default(), resolver: service.FromContext[adapter.DNSRouter](ctx), servers: service.FromContext[adapter.DNSTransportManager](ctx), cancel: cancel}
	if !inspectOnly && (k.out == nil || k.out.Tag() != node["tag"] || k.resolver == nil || k.servers == nil) {
		k.Close()
		return nil, invalid
	}
	ok = true
	return k, nil
}

type session struct {
	direct     *kernel
	proxy      *route
	policy     *routingPolicy
	fake       *virtualPool
	observer   *observer
	helloSlots chan struct{}
}

func profile(mode int, node fields, servers []string) (*session, error) {
	if mode < 0 || mode > 2 || node == nil && mode != 2 {
		return nil, invalid
	}
	direct, err := buildBox(nil, servers, false)
	if err != nil {
		return nil, err
	}
	var active dialer = blocked{}
	if node != nil {
		k, e := buildBox(node, servers, false)
		if e != nil {
			direct.Close()
			return nil, e
		}
		active = k
	}
	p := &routingPolicy{table: index()}
	p.mode.Store(int32(mode))
	p.classify = newAddressCache(classificationLookup(func(ctx context.Context, q *D.Msg) (*D.Msg, error) { return direct.exchange(ctx, q, "classify") }))
	pool, _ := openPool("", time.Now)
	s := &session{direct: direct, proxy: newRoute(active), policy: p, fake: pool, helloSlots: make(chan struct{}, 32)}
	return s, nil
}
func (s *session) Close() { s.proxy.Close(); s.direct.Close() }
func (s *session) path(name string) dialer {
	switch name {
	case "DIRECT":
		return s.direct
	case "RainNode":
		return s.proxy
	}
	return nil
}

type blocked struct{}

func (blocked) Type() string                                               { return "reject" }
func (blocked) Close() error                                               { return nil }
func (blocked) DialContext(context.Context, M.Socksaddr) (net.Conn, error) { return nil, invalid }

// Virtual address ownership spans mode and endpoint changes. Real and remote
// answers live in separate sing-box instances, so their caches never mix.
func (s *session) answer(ctx context.Context, m *D.Msg) (*D.Msg, error) {
	if m.Response || m.Opcode != D.OpcodeQuery || len(m.Question) != 1 {
		return nil, invalid
	}
	q := m.Question[0]
	if s.policy.MatchDomain(q.Name) {
		return s.direct.exchange(ctx, m, "bootstrap")
	}
	if q.Qtype == D.TypeA || q.Qtype == D.TypeAAAA {
		return s.fake.Exchange(ctx, m)
	}
	// HTTPS/SVCB address hints can bypass virtual ownership. Do not supply
	// an unrelated resolver with queries under a private DNS policy.
	if q.Qtype == D.TypeHTTPS || q.Qtype == D.TypeSVCB {
		return new(D.Msg).SetReply(m), nil
	}
	if s.policy.mode.Load() == 2 {
		return s.direct.exchange(ctx, m, "bootstrap")
	}
	if systemDNS != nil && systemDNS.private.Load() {
		return new(D.Msg).SetRcode(m, D.RcodeRefused), nil
	}
	e := s.proxy.acquire()
	defer e.release()
	k, ok := e.p.(*kernel)
	if !ok {
		return nil, invalid
	}
	return k.exchange(ctx, m, "remote")
}

func (s *session) query(payload []byte, tcp bool) []byte {
	m := new(D.Msg)
	if m.Unpack(payload) != nil || m.Response || len(m.Question) != 1 {
		return nil
	}
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()
	var capture int64
	var owner *evidence
	if s.observer != nil {
		capture = s.observer.details.Load()
		owner = s.observer.identity.Load()
	}
	start := time.Now()
	before := s.policy.network.Load()
	reply, e := s.answer(ctx, m)
	if e != nil || reply == nil || before != s.policy.network.Load() {
		reply = new(D.Msg).SetRcode(m, D.RcodeServerFailure)
	}
	if capture != 0 && s.observer.details.Load() == capture && s.observer.identity.Load() == owner {
		q := m.Question[0]
		reason := "remote"
		if s.policy.MatchDomain(q.Name) {
			reason = "system"
		} else if q.Qtype == D.TypeA || q.Qtype == D.TypeAAAA {
			reason = "virtual"
		} else if q.Qtype == D.TypeHTTPS || q.Qtype == D.TypeSVCB {
			reason = "nohint"
		} else if s.policy.mode.Load() == 2 {
			reason = "system"
		}
		s.observeDNS(q.Name, q.Qtype, reason, reply.Rcode, start, capture, owner)
	}
	if !tcp {
		size := 512
		if opt := m.IsEdns0(); opt != nil {
			size = min(int(opt.UDPSize()), 1232)
		}
		reply.Truncate(size)
	}
	data, _ := reply.Pack()
	return data
}
