package main

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/sha256"
	"fmt"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

func TestWebsiteDirectory(t *testing.T) {
	const block = 256
	data := webData()
	blocks := webBlocks()
	if data == nil || blocks < 300000/block || len(webIndex) < (blocks+1)*webEntry {
		t.Fatal("missing asset or unexpected web index size", blocks, len(webIndex))
	}
	first, begin, _ := webOffsets(0)
	last, end, _ := webOffsets(blocks)
	if first != (blocks+1)*webEntry || last != len(webIndex) || begin != 0 || end < 1000000 {
		t.Fatal("directory bounds", first, last, begin, end)
	}
	table := index()
	prev := ""
	total := 0
	var reader webReader
	digest := sha256.New()
	for i := 0; i < blocks; i++ {
		lo, a, _ := webOffsets(i)
		hi, z, _ := webOffsets(i + 1)
		if lo < first || lo >= hi || hi > last || a < 0 || a >= z || z > end {
			t.Fatal("bad block", i)
		}
		raw := reader.read(data, i)
		if len(raw) == 0 {
			t.Fatal("unreadable block", i)
		}
		digest.Write(raw)
		rows := 0
		for h := range strings.SplitSeq(string(raw[:len(raw)-1]), "\n") {
			if h <= prev || !canonicalHost(h) || !listedWebsite(h) || table.domain(h) != unknown || table.service(h) {
				t.Fatal("invalid, unsorted, duplicate, missing or shadowed", h)
			}
			if rows == 0 && (!listedWebsite(strings.ToUpper(h)+".") || listedWebsite(h+"\x00") || listedWebsite("rain-check."+h+".invalid")) {
				t.Fatal("case or boundary", h)
			}
			rows++
			prev = h
		}
		if rows < 1 || rows > block || prev != webIndex[lo:hi] {
			t.Fatal("block key or count", i, rows, prev)
		}
		total += rows
	}
	if total != 2897465 || fmt.Sprintf("%x", digest.Sum(nil)) != "c648ac4ddb49584c789a184f6cd4bfb9df87bc4510f5cd2814cf4fa0dd98fc3b" {
		t.Fatalf("review the exact web set: %d %x", total, digest.Sum(nil))
	}
	for _, name := range []string{"", ".", "..", "printer.local", "127.0.0.1", "www.google.com", "www.baidu.com", "mcp.com.invalid", "auth.example-wifi.com", "account-oauth.tplinkcloud.com", "auth.nas-partner.com", "router.asus.com", "192-168-1-1.uno", "19216811.info", "api.stage.gently.is", "qa.jobs-search.org", "custwifi-portal.hktbizwifi.com", "sub.mcp.8b.com", "staging.office.example", "www.carnival.com..", ".www.carnival.com", "www.carnival.com:443", "sibling.www.carnival.com", "www.carnival.com.invalid", "www.carnival.com\n", "zzzzy.invalid", strings.Repeat("a", 255)} {
		if listedWebsite(name) {
			t.Fatal("false positive", name)
		}
	}
	for _, h := range []string{"www.cinemark.com", "www.carnival.com", "rain-nomatch.example"} {
		if n := testing.AllocsPerRun(500, func() { _ = listedWebsite(h) }); n != 0 {
			t.Fatal("allocations per warm lookup", n)
		}
	}
	t.Logf("exact=%d blocks=%d bytes=%d directory=%d sha256=%x overlap=0 warm allocations/lookup=0", total, blocks, end, last, digest.Sum(nil))
}

func TestWebsiteCorruption(t *testing.T) {
	data := webData()
	_, n, _ := webOffsets(1)
	block := make([]byte, n)
	if data == nil {
		t.Fatal("missing data")
	}
	if _, e := data.ReadAt(block, 0); e != nil {
		t.Fatal(e)
	}
	var r webReader
	if r.read(bytes.NewReader(block[:n-1]), 0) != nil {
		t.Fatal("accepted a short read")
	}
	block[n/2] ^= 8
	if r.read(bytes.NewReader(block), 0) != nil {
		t.Fatal("accepted a damaged block")
	}
	if r.read(data, 0) == nil {
		t.Fatal("a bad read poisoned the cache")
	}
	file, e := os.CreateTemp(t.TempDir(), "mismatched.apk")
	if e != nil {
		t.Fatal(e)
	}
	defer file.Close()
	if apkWebData(file) != nil {
		t.Fatal("accepted a non-archive")
	}
	w := zip.NewWriter(file)
	f, e := w.CreateHeader(&zip.FileHeader{Name: "assets/sites.rainweb", Method: zip.Store})
	if e != nil {
		t.Fatal(e)
	}
	if _, e = f.Write(block); e != nil {
		t.Fatal(e)
	}
	if e = w.Close(); e != nil {
		t.Fatal(e)
	}
	if apkWebData(file) != nil {
		t.Fatal("accepted a different payload")
	}
}

func TestWebsiteParallel(t *testing.T) {
	var wg sync.WaitGroup
	for i := range 12 {
		wg.Go(func() {
			for step := range 200 {
				k := (step*79 + i*13) % webBlocks()
				lo, _, _ := webOffsets(k)
				hi, _, _ := webOffsets(k + 1)
				host := webIndex[lo:hi]
				if !listedWebsite(host) || listedWebsite(host+".invalid") {
					t.Error("concurrent lookup", host)
					return
				}
			}
		})
	}
	wg.Wait()
}

func TestWebsitePreview(t *testing.T) {
	table := index()
	for h, want := range map[string]int{
		"www.carnival.com": 5, "mcp.bynn.com": 5,
		"unlisted.example": 0, "custom.www.carnival.com": 0,
		"printer.local": 1, "www.baidu.com": 2, "accounts.google.com": 3,
		"https://www.carnival.com": -1, "192.168.1.1": -1,
	} {
		if got := table.preview(h); got != want {
			t.Errorf("preview %s: got %d, want %d", h, got, want)
		}
	}
}

func TestWebsiteRouting(t *testing.T) {
	s := serviceSession(t)
	p := s.policy
	var lookups atomic.Int32
	p.classify = newAddressCache(func(context.Context, string) (addressAnswer, error) {
		lookups.Add(1)
		return addressAnswer{[]netip.Addr{netip.MustParseAddr("223.5.5.5")}, time.Minute}, nil
	})
	src := M.ParseSocksaddr("172.19.0.1:34100")
	paths := 0
	for h := range strings.FieldsSeq(`
		www.carnival.com www.cinemark.com www.cabelas.com www.coppel.com www.avto.net
		www.decolar.com www.abhibus.com www.clasohlson.com www.99acres.com www.celsius.com
		www.bancsabadell.com www.bata.com mcp.8b.com mcp.bynn.com 360imagegenerator.org
		docshound.com idp.cruisesonly.com myaccount.priorityhealth.com portal.netcomlearning.com hobbylark.com
		www.woodmenlife.org www.givinggrid.com www.ikkeikai.org pyramid-computer.com
		benchllm.com ecrettmusic.com agentherbie.com exocoding.com
		detectgpt.com dataiku.com automationanywhere.com airslate.com
		www.swebench.com arcprize.org www.deeplearningbook.org www.naturalreaders.com
	`) {
		if !listedWebsite(h) || p.MatchDomain(h) || p.table.eligibility(h) != 0 {
			t.Fatal("not a fallback", h)
		}
		for _, six := range []bool{false, true} {
			ip, err := s.fake.Create(h, six)
			if err != nil {
				t.Fatal(err)
			}
			for _, proto := range []string{"tcp", "udp"} {
				for _, tc := range []struct {
					mode     int32
					direct   bool
					why      string
					personal bool
				}{
					{0, false, "protected", false}, {0, true, "exception", true}, {1, false, "mode", true}, {2, true, "mode", false},
				} {
					req := request{}
					if tc.personal {
						req.Personal = map[string]string{h: "direct"}
					}
					if !p.loadRules(req, false) {
						t.Fatal("load", h)
					}
					p.mode.Store(tc.mode)
					k, meta, f, done := s.selectObserved(src, M.SocksaddrFrom(ip, 443), proto, nil)
					if k == nil || (k == s.direct) != tc.direct || f == nil || f.host != h || f.why != tc.why || !meta.FakeIP || meta.Destination.Fqdn != h || done == nil {
						t.Fatalf("%s %s mode %d direct=%v log=%v", h, proto, tc.mode, k == s.direct, f)
					}
					done(nil)
					paths++
				}
			}
		}
		p.mode.Store(0)
		for _, ip := range []string{"192.168.1.8", "fd00::8", "127.0.0.1", "223.5.5.5", "2400:3200::1"} {
			m := flowTarget{Host: h, DstIP: netip.MustParseAddr(ip)}
			if p.Match(&m) != "DIRECT" || m.Host != "" {
				t.Fatal("real address was rewritten", h, ip)
			}
		}
	}
	if s.observer.active.Load() != 0 || s.proxy.active.refs.Load() != 1 || lookups.Load() != 0 {
		t.Fatal("leak or secondary DNS", lookups.Load())
	}
	// Similar-looking names still use the existing dynamic classifier.
	for i, host := range []string{"sibling.www.carnival.com", "sibling.www.woodmenlife.org", "sibling.benchllm.com", "sibling.dataiku.com", "sub.arcprize.org"} {
		m := flowTarget{Host: host, Fake: true}
		if p.Match(&m) != "DIRECT" || lookups.Load() != int32(i+1) || !m.DstIP.IsValid() {
			t.Fatal("sibling did not use the classifier", host)
		}
	}
	t.Logf("mapped paths=%d secondary DNS on hit=0 dynamic siblings=%d", paths, lookups.Load())
}

func BenchmarkWebsiteLookup(b *testing.B) {
	for _, h := range []string{"www.cinemark.com", "www.bata.com", "not-listed.example"} {
		b.Run(h, func(b *testing.B) {
			b.ReportAllocs()
			for b.Loop() {
				listedWebsite(h)
			}
		})
	}
}
