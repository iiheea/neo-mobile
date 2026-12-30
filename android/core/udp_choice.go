package main

import (
	"net/netip"
	"time"

	"github.com/sagernet/sing-box/adapter"
)

const (
	udpQuiet       = 3 * time.Second
	udpWindow      = 30 * time.Second
	udpChoiceLimit = 128
)

// Only for direct, dual-family destinations inferred from Rain's virtual
// address. A real IP chosen by the app, a node, and a fixed rule never enter
// this table. A hint contains no payload and cannot create a packet or dial.
// All reads and writes run under observer.guard.
type udpPair struct {
	virtual, primary, other netip.Addr
	port                    uint16
}

type udpHistory struct {
	expires, sent             time.Time
	source                    uint16
	primaryOK, tried, otherOK bool
}

type udpChoice struct {
	record *udpHistory
	port   uint16
	other  bool
}

func (o *observer) chooseUDP(m *adapter.InboundContext, now time.Time) *udpChoice {
	if m.Network != "udp" || !m.FakeIP || !m.OriginDestination.Addr.IsValid() ||
		m.Source.Port == 0 || m.Destination.Port == 0 || m.Destination.Port != m.OriginDestination.Port ||
		len(m.DestinationAddresses) < 2 || m.Destination.Addr != m.DestinationAddresses[0] {
		return nil
	}
	first := m.Destination.Addr
	if !first.IsValid() || first.Is4In6() {
		return nil
	}
	alt := -1
	for i, ip := range m.DestinationAddresses {
		if !ip.IsValid() || ip.Is4In6() {
			return nil
		}
		if ip.Is6() != first.Is6() {
			alt = i
			break
		}
	}
	if alt < 0 {
		return nil
	}
	other := m.DestinationAddresses[alt]
	key := udpPair{m.OriginDestination.Addr, first, other, m.Destination.Port}
	if o.udp == nil {
		o.udp = make(map[udpPair]*udpHistory)
	}
	memo := o.udp[key]
	if memo == nil || !now.Before(memo.expires) {
		if len(o.udp) >= udpChoiceLimit {
			for k, old := range o.udp {
				if !now.Before(old.expires) {
					delete(o.udp, k)
				}
			}
			if len(o.udp) >= udpChoiceLimit {
				return nil
			}
		}
		memo = &udpHistory{expires: now.Add(udpWindow)}
		o.udp[key] = memo
	}
	attempt := &udpChoice{record: memo, port: m.Source.Port}
	// At most one unconfirmed alternate per pair. A late primary response
	// cancels the preference. Existing flows never change destination.
	if !memo.primaryOK && !memo.sent.IsZero() && now.Sub(memo.sent) >= udpQuiet &&
		memo.source != m.Source.Port && (!memo.tried || memo.otherOK) {
		memo.tried = true
		attempt.other = true
		m.Destination.Addr = other
		// Every selectFlow call clones its own address list.
		copy(m.DestinationAddresses[1:alt+1], m.DestinationAddresses[:alt])
		m.DestinationAddresses[0] = other
	}
	return attempt
}
func (c *udpChoice) sent(now time.Time) {
	if !c.other && c.record.sent.IsZero() {
		c.record.sent = now
		c.record.source = c.port
	}
}
func (c *udpChoice) received() {
	if c.other {
		c.record.otherOK = true
	} else {
		c.record.primaryOK = true
	}
}
