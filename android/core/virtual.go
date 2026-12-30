package main

import (
	"context"
	"encoding/json"
	D "github.com/miekg/dns"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// A restarted worker has no right to interpret the previous worker's answers.
// Keep names in RAM only. Reserve small, anonymous blocks durably BEFORE use.
// The production directory is private noBackupFilesDir, never cacheDir.
// Ranges used by build 20 are permanently quarantined. New blocks remain
// unavailable for 48 hours after the next launch, even after an unclean exit.
// Exhaustion or damaged state fails closed instead of evicting a live mapping.
const blockSize = 64
const blockCount = 1023
const quarantine = 48 * time.Hour

var virtual4 = netip.MustParsePrefix("198.18.0.0/15")
var legacy6 = netip.MustParsePrefix("fdfe:dcba:9877::/112")
var virtual6 = netip.MustParsePrefix("fdfe:dcba:9878::/112")

type leases struct {
	Version int
	Cursor  int
	Until   []int64
}

type virtualPool struct {
	mu        sync.RWMutex
	path      string
	ledger    leases
	byName    map[string]uint16
	byID      map[uint16]string
	next, end int
	now       func() time.Time
}

func openPool(path string, now func() time.Time) (*virtualPool, error) {
	p := &virtualPool{path: path, now: now, byName: make(map[string]uint16), byID: make(map[uint16]string), ledger: leases{1, 0, make([]int64, blockCount)}}
	if path != "" {
		data, err := os.ReadFile(path)
		if err != nil && !os.IsNotExist(err) {
			return nil, err
		}
		if err == nil {
			var l leases
			if json.Unmarshal(data, &l) != nil || l.Version != 1 || len(l.Until) != blockCount || l.Cursor < 0 || l.Cursor >= blockCount {
				return nil, invalid
			}
			for i, stamp := range l.Until {
				if stamp < -1 {
					return nil, invalid
				}
				if stamp == -1 {
					l.Until[i] = now().Add(quarantine).Unix()
				}
			}
			p.ledger = l
		}
	}
	return p, nil
}
func (p *virtualPool) reserve() error {
	for i := range blockCount {
		idx := (p.ledger.Cursor + i) % blockCount
		until := p.ledger.Until[idx]
		if until < 0 || until > p.now().Unix() {
			continue
		}
		p.ledger.Until[idx] = -1
		p.ledger.Cursor = (idx + 1) % blockCount
		if p.path != "" {
			if err := saveLeases(p.path, p.ledger); err != nil {
				return err
			}
		}
		p.next = idx*blockSize + 1
		p.end = p.next + blockSize
		return nil
	}
	return invalid
}
func saveLeases(path string, l leases) error {
	file, err := os.CreateTemp(filepath.Dir(path), ".leases-*")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	if err = json.NewEncoder(file).Encode(l); err == nil {
		err = file.Sync()
	}
	closeErr := file.Close()
	if err != nil {
		return err
	}
	if closeErr != nil {
		return closeErr
	}
	if err = os.Rename(file.Name(), path); err != nil {
		return err
	}
	return syncPoolDir(filepath.Dir(path))
}

func (p *virtualPool) Store() *virtualPool { return p }
func (p *virtualPool) Contains(ip netip.Addr) bool {
	return virtual4.Contains(ip.Unmap()) || virtual6.Contains(ip) || legacy6.Contains(ip)
}
func (p *virtualPool) Lookup(ip netip.Addr) (string, bool) {
	ip = ip.Unmap()
	if !ip.IsValid() || !(ip.Is4() && ip.As4()[0] == 198 && ip.As4()[1] == 19 || virtual6.Contains(ip)) {
		return "", false
	}
	b := ip.As16()
	id := uint16(b[14])<<8 | uint16(b[15])
	p.mu.RLock()
	defer p.mu.RUnlock()
	h, ok := p.byID[id]
	return h, ok
}
func (p *virtualPool) Create(host string, v6 bool) (netip.Addr, error) {
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	if len(host) > 253 || host == "" || strings.ContainsAny(host, " \t\r\n\\") {
		return netip.Addr{}, invalid
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	id := p.byName[host]
	if id == 0 {
		if p.next == p.end {
			if err := p.reserve(); err != nil {
				return netip.Addr{}, err
			}
		}
		id = uint16(p.next)
		p.next++
		p.byName[host] = id
		p.byID[id] = host
	}
	if !v6 {
		return netip.AddrFrom4([4]byte{198, 19, byte(id >> 8), byte(id)}), nil
	}
	b := virtual6.Addr().As16()
	b[14], b[15] = byte(id>>8), byte(id)
	return netip.AddrFrom16(b), nil
}
func (p *virtualPool) Exchange(ctx context.Context, m *D.Msg) (*D.Msg, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	q := m.Question[0]
	if q.Qclass != D.ClassINET || (q.Qtype != D.TypeA && q.Qtype != D.TypeAAAA) {
		return nil, invalid
	}
	ip, err := p.Create(q.Name, q.Qtype == D.TypeAAAA)
	if err != nil {
		return nil, err
	}
	hdr := D.RR_Header{Name: q.Name, Rrtype: q.Qtype, Class: q.Qclass, Ttl: 10}
	r := new(D.Msg).SetReply(m)
	r.RecursionAvailable = true
	if ip.Is4() {
		r.Answer = []D.RR{&D.A{Hdr: hdr, A: ip.AsSlice()}}
	} else {
		r.Answer = []D.RR{&D.AAAA{Hdr: hdr, AAAA: ip.AsSlice()}}
	}
	return r, nil
}
