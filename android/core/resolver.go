package main

import (
	"context"
	"time"

	D "github.com/miekg/dns"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/dns"
	dnstransport "github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
)

// Put failover underneath sing-box's resolver, so bootstrap lookups, direct
// connections and intercepted DNS all see the same answers and TTLs. This
// transport is never used for the node's remote DoH or for classification.
const physicalType = "rain-physical"

type physicalOptions struct {
	Primary   string `json:"server"`
	Secondary string `json:"secondary,omitempty"`
	Port      uint16 `json:"server_port"`
}

type physicalTransport struct {
	dns.TransportAdapter
	primary, secondary adapter.DNSTransport
}

func newPhysicalTransport(ctx context.Context, logger log.ContextLogger, tag string, opts physicalOptions) (adapter.DNSTransport, error) {
	newServer := func(host string) (adapter.DNSTransport, error) {
		return dnstransport.NewUDP(ctx, logger, tag, option.RemoteDNSServerOptions{DNSServerAddressOptions: option.DNSServerAddressOptions{Server: host, ServerPort: opts.Port}})
	}
	primary, err := newServer(opts.Primary)
	if err != nil {
		return nil, err
	}
	secondary := opts.Secondary
	if secondary == "" {
		secondary = opts.Primary
	}
	alternate, err := newServer(secondary)
	if err != nil {
		return nil, err
	}
	return &physicalTransport{dns.NewTransportAdapter(physicalType, tag, nil), primary, alternate}, nil
}

func (p *physicalTransport) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	if err := p.primary.Start(stage, scope); err != nil {
		return err
	}
	return p.secondary.Start(stage, scope)
}
func (p *physicalTransport) Reset() { p.primary.Reset(); p.secondary.Reset() }
func (p *physicalTransport) ExchangeAsync(ctx context.Context, q *D.Msg, callback func(*D.Msg, error)) {
	query := q.Copy()
	go func() { callback(p.Exchange(ctx, query)) }()
}

func (p *physicalTransport) Exchange(parent context.Context, q *D.Msg) (*D.Msg, error) {
	if err := parent.Err(); err != nil {
		return nil, err
	}
	if systemDNS != nil {
		return systemDNS.exchange(parent, q)
	}
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	type answer struct {
		msg *D.Msg
		err error
	}
	replies := make(chan answer, 2)
	start := func(t adapter.DNSTransport) {
		t.ExchangeAsync(ctx, q.Copy(), func(r *D.Msg, err error) { replies <- answer{r, err} })
	}
	start(p.primary)
	// A normal reply sends one request. When the phone has only one server,
	// retry once over an independent socket rather than the stale UDP flow.
	timer := time.NewTimer(250 * time.Millisecond)
	defer timer.Stop()
	delay := timer.C
	pending := 1
	for {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-delay:
		case a := <-replies:
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			if a.err == nil && a.msg != nil && (a.msg.Rcode == D.RcodeSuccess || a.msg.Rcode == D.RcodeNameError) {
				return a.msg, nil
			}
			pending--
			if delay == nil {
				if pending == 0 {
					if a.msg == nil && a.err == nil {
						return nil, invalid
					}
					return a.msg, a.err
				}
				continue
			}
		}
		delay = nil
		pending++
		start(p.secondary)
	}
}
