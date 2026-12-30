package main

import (
	"context"
	"encoding/base64"
	"fmt"
	D "github.com/miekg/dns"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// All Android upstream lookups (including the node itself) use the OS resolver
// on Rain's current default network. The parent and this worker exchange DNS
// messages over their inherited pipes only. A late reply can never satisfy a
// newer request. Host-side transports remain available for loopback tests.
type lookupTransport struct {
	output     io.Writer
	sequence   atomic.Uint64
	generation atomic.Int64
	private    atomic.Bool
	offline    atomic.Bool
	pending    sync.Map
	slots      chan struct{}
}

var systemDNS *lookupTransport

func startSystemDNS(output io.Writer, req request) *lookupTransport {
	tr := &lookupTransport{output: output, slots: make(chan struct{}, 48)}
	tr.generation.Store(req.Generation)
	tr.private.Store(req.Private)
	tr.offline.Store(req.Offline)
	return tr
}
func (tr *lookupTransport) invalidate(generation int64, private, offline bool) {
	tr.offline.Store(true)
	tr.private.Store(private)
	tr.generation.Store(generation)
	tr.pending.Range(func(_, v any) bool {
		w := v.(*lookupWait)
		if w.version != generation {
			select {
			case w.ch <- request{}:
			default:
			}
		}
		return true
	})
	tr.offline.Store(offline)
}

type lookupWait struct {
	version int64
	ch      chan request
}

func answerDNS(req request) bool {
	if req.Op != "dns-reply" {
		return false
	}
	if systemDNS != nil {
		systemDNS.reply(req)
	}
	return true
}
func (tr *lookupTransport) reply(req request) {
	if v, ok := tr.pending.Load(req.LookupID); ok {
		w := v.(*lookupWait)
		if w.version == req.Generation {
			select {
			case w.ch <- req:
			default:
			}
		}
	}
}
func dnsFailure() error { return &net.DNSError{Err: "Android resolver unavailable", IsTemporary: true} }
func (tr *lookupTransport) exchange(ctx context.Context, m *D.Msg) (*D.Msg, error) {
	if tr.offline.Load() || m.Response || len(m.Question) != 1 || m.Question[0].Qclass != D.ClassINET {
		return nil, dnsFailure()
	}
	payload, err := m.Pack()
	if err != nil || len(payload) > 4096 {
		return nil, dnsFailure()
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	version := tr.generation.Load()
	select {
	case tr.slots <- struct{}{}:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	defer func() { <-tr.slots }()
	id := tr.sequence.Add(1)
	w := &lookupWait{version, make(chan request, 1)}
	tr.pending.Store(id, w)
	defer tr.pending.Delete(id)
	if tr.generation.Load() != version || tr.offline.Load() || ctx.Err() != nil {
		return nil, dnsFailure()
	}
	q := m.Question[0]
	host := base64.StdEncoding.EncodeToString([]byte(strings.TrimSuffix(q.Name, ".")))
	if host == "" {
		return nil, dnsFailure()
	}
	if _, err = fmt.Fprintln(tr.output, "lookup", id, version, q.Qtype, host, base64.StdEncoding.EncodeToString(payload)); err != nil {
		return nil, dnsFailure()
	}
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case res := <-w.ch:
		if res.Generation != version || tr.generation.Load() != version || tr.offline.Load() || res.LookupID != id {
			return nil, dnsFailure()
		}
		if len(res.Answer) > 0 {
			msg := new(D.Msg)
			if msg.Unpack(res.Answer) != nil || !msg.Response || len(msg.Question) != 1 || !strings.EqualFold(q.Name, msg.Question[0].Name) || q.Qclass != msg.Question[0].Qclass || q.Qtype != msg.Question[0].Qtype {
				return nil, dnsFailure()
			}
			msg.Id = m.Id
			return msg, nil
		}
		if res.Addresses == nil {
			return nil, dnsFailure()
		}
		// Android 8-9 exposes getAllByName but not rawQuery.
		msg := new(D.Msg).SetReply(m)
		msg.RecursionAvailable = true
		for _, raw := range res.Addresses {
			a, e := netip.ParseAddr(raw)
			if e != nil || a.Zone() != "" {
				continue
			}
			hdr := D.RR_Header{Name: q.Name, Rrtype: q.Qtype, Class: q.Qclass, Ttl: 10}
			if a.Is4() && q.Qtype == D.TypeA {
				msg.Answer = append(msg.Answer, &D.A{Hdr: hdr, A: a.AsSlice()})
			}
			if a.Is6() && q.Qtype == D.TypeAAAA {
				msg.Answer = append(msg.Answer, &D.AAAA{Hdr: hdr, AAAA: a.AsSlice()})
			}
		}
		return msg, nil
	}
}
func (s *session) refreshNetwork(req request) int {
	if systemDNS == nil || req.Generation < systemDNS.generation.Load() {
		return -12
	}
	if req.Generation == systemDNS.generation.Load() {
		return 0
	}
	systemDNS.invalidate(req.Generation, req.Private, req.Offline)
	s.direct.resolver.ResetNetwork()
	s.direct.resolver.ClearCache()
	e := s.proxy.acquire()
	defer e.release()
	if k, ok := e.p.(*kernel); ok {
		k.resolver.ResetNetwork()
		k.resolver.ClearCache()
	}
	s.policy.resetNetwork(req)
	return 0
}

func initDNS(req request) {
	if req.AndroidDNS {
		systemDNS = startSystemDNS(os.Stdout, req)
	}
}
