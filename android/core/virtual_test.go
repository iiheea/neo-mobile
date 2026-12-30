package main

import (
	"bytes"
	"fmt"
	M "github.com/sagernet/sing/common/metadata"
	"net/netip"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestReconnectionDoesNotReassignAddresses(t *testing.T) {
	raw, err := outbound("trojan://test@127.0.0.1:8443")
	if err != nil {
		t.Fatal(err)
	}
	s, err := profile(0, raw, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	src := M.ParseSocksaddr("172.19.0.1:20001")
	path := filepath.Join(t.TempDir(), "p")
	open := func() *virtualPool {
		p, err := openPool(path, time.Now)
		if err != nil {
			t.Fatal(err)
		}
		return p
	}
	s.fake = open()
	for round := 0; round < 100; round++ {
		prev := s.fake
		for _, v6 := range []bool{false, true} {
			ip, e := prev.Create("www.github.com", v6)
			if e != nil {
				t.Fatal(e)
			}
			for _, network := range []string{"tcp", "udp"} {
				dst := M.SocksaddrFrom(ip, 443)
				s.fake = prev
				k, meta, done := s.selectFlow(src, dst, network, nil)
				if k == nil || meta.Destination.Fqdn != "www.github.com" {
					t.Fatal(meta)
				}
				done(nil)
				s.fake = open()
				for stage := 0; stage < 2; stage++ {
					if stage == 1 {
						b, e := s.fake.Create("youtube.com", v6)
						if e != nil || b == ip {
							t.Fatal(b, e)
						}
					}
					if k, _, _ := s.selectFlow(src, dst, network, nil); k != nil {
						t.Fatal("stale delivered", stage, ip)
					}
				}
				fresh, e := s.fake.Create("Www.Github.COM.", v6)
				if fresh == ip || e != nil {
					t.Fatal(fresh, e)
				}
				k, meta, done = s.selectFlow(src, M.SocksaddrFrom(fresh, 443), network, nil)
				if k == nil || meta.Destination.Fqdn != "www.github.com" {
					t.Fatal("refresh failed")
				}
				done(nil)
			}
		}
	}
	b, _ := os.ReadFile(path)
	if bytes.Contains(b, []byte("github")) || bytes.Contains(b, []byte("youtube")) {
		t.Fatal("domain stored")
	}
	t.Log("100 cycles x TCP/UDP x IPv4/IPv6, 800 stale attempts blocked, 400 fresh mappings verified")
}
func TestVirtualPoolNoEvictionOrSilentReuse(t *testing.T) {
	stamp := time.Unix(1700000000, 0)
	now := func() time.Time { return stamp }
	p, _ := openPool("", now)
	ip, _ := p.Create("first.example", false)
	for i := 1; i < blockCount*blockSize; i++ {
		if _, err := p.Create(fmt.Sprintf("%d.example", i), false); err != nil {
			t.Fatal(i)
		}
	}
	if _, err := p.Create("overflow.example", true); err == nil {
		t.Fatal("overwrote address")
	}
	if name, _ := p.Lookup(ip); name != "first.example" {
		t.Fatal("lost active")
	}
	for _, a := range []string{"198.18.0.1", "fdfe:dcba:9877::1"} {
		if name, ok := p.Lookup(netip.MustParseAddr(a)); ok || name != "" {
			t.Fatal(a)
		}
	}
	p.path = filepath.Join(t.TempDir(), "p")
	if e := saveLeases(p.path, p.ledger); e != nil {
		t.Fatal(e)
	}
	q, _ := openPool(p.path, now)
	if e := q.reserve(); e == nil {
		t.Fatal("quarantine ignored")
	}
	stamp = stamp.Add(quarantine + time.Second)
	if e := q.reserve(); e != nil {
		t.Fatal(e)
	}
	if e := os.WriteFile(p.path, []byte("{}"), 0600); e != nil {
		t.Fatal(e)
	}
	if _, e := openPool(p.path, now); e == nil {
		t.Fatal("corruption masked")
	}
}
