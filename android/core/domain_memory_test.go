package main

import (
	"strings"
	"testing"
)

// Recreate the old suffix table in tests only. Exercise every embedded name,
// the label boundary, extra subdomains, near misses, case and the trailing dot.
func legacySuffixTable() map[string]destination {
	m := make(map[string]destination, strings.Count(cnText, "\n")+strings.Count(remoteText, "\n"))
	for name := range strings.FieldsSeq(cnText) {
		m[name] = mainland
	}
	for name := range strings.FieldsSeq(remoteText) {
		m[name] = remote
	}
	for name := range strings.FieldsSeq("lan local localhost home.arpa localdomain internal") {
		m[name] = local
	}
	return m
}

func TestCompactDomainLists(t *testing.T) {
	table := index()
	for _, list := range []*domainList{&table.cn, &table.proxy, &table.tls, &table.tlsExact} {
		previous := ""
		count := 0
		for name := range strings.FieldsSeq(list.text) {
			if name <= previous || !list.contains(name) || list.contains(name+"\x00") {
				t.Fatal("domain sort or lookup", name)
			}
			previous = name
			count++
		}
		if len(list.offsets) != count+1 || int(list.buckets[256]) != count {
			t.Fatal("bounds", count)
		}
		t.Logf("entries=%d offset bytes=%d", count, cap(list.offsets)*4)
	}
	for _, sep := range []string{"\n", "\r\n"} {
		for _, end := range []string{"", sep} {
			l := sortedDomains(strings.Join([]string{"a", "a.b", "ab", "z", "\xff"}, sep) + end)
			for _, name := range []string{"a", "a.b", "ab", "z", "\xff"} {
				if !l.contains(name) {
					t.Fatal(name)
				}
			}
			for _, name := range []string{"", "a.", "b", "a.b.c", "ab\n", "a\r", "x", "\x00", "\xffx"} {
				if l.contains(name) {
					t.Fatal(name)
				}
			}
		}
	}
	empty := sortedDomains("")
	var zero domainList
	if empty.contains("a") || zero.contains("a") {
		t.Fatal("empty index")
	}
	if alloc := testing.AllocsPerRun(500, func() { _ = table.domain("static.download.example.invalid") }); alloc != 0 {
		t.Fatal("lookup allocates", alloc)
	}
}

func TestDomainMemoryLegacyParity(t *testing.T) {
	prev := legacySuffixTable()
	table := index()
	exact := make(map[string]destination)
	for name := range strings.FieldsSeq(cnFull) {
		exact[name] = mainland
	}
	for name := range strings.FieldsSeq(remoteFull) {
		exact[name] = remote
	}
	original := func(host string) destination {
		host = strings.ToLower(strings.TrimSuffix(host, "."))
		if host == "" || len(host) > 253 || host[0] == '.' || strings.Contains(host, "..") {
			return unknown
		}
		if d := exact[host]; d != unknown {
			return d
		}
		if strings.HasSuffix(host, ".akamaized.net") || strings.Contains(host, ".awsdns-cn-") {
			for _, re := range table.patterns {
				if re.MatchString(host) {
					return mainland
				}
			}
		}
		for suffix := host; ; {
			if d := prev[suffix]; d != unknown {
				return d
			}
			_, next, ok := strings.Cut(suffix, ".")
			if !ok {
				return unknown
			}
			suffix = next
		}
	}
	total := 0
	for _, source := range []string{cnText, remoteText, cnFull, remoteFull, "lan local localhost home.arpa localdomain internal"} {
		for name := range strings.FieldsSeq(source) {
			for _, host := range []string{name, "sub." + name, "near-" + name, name + ".invalid", strings.ToUpper(name) + "."} {
				got, want := table.domain(host), original(host)
				if got != want {
					t.Fatalf("host=%s old=%d new=%d", host, want, got)
				}
				total++
			}
		}
	}
	t.Logf("old vs new decisions=%d mismatches=0", total)
}

func BenchmarkSuffixIndex(b *testing.B) {
	b.Run("build39", func(b *testing.B) {
		b.ReportAllocs()
		for b.Loop() {
			legacySuffixTable()
		}
	})
	b.Run("compact", func(b *testing.B) {
		b.ReportAllocs()
		for b.Loop() {
			sortedDomains(cnText)
			sortedDomains(remoteText)
			sortedDomains(tlsText)
			sortedDomains(tlsFull)
		}
	})
}

func BenchmarkRouteDomain(b *testing.B) {
	table := index()
	names := []string{"mail.google.com", "www.qq.com", "proxy.example.invalid", "api.github.com", "cloud.tencent.com", "cdn.example.com", "a.b.c.example.net"}
	i := 0
	b.ReportAllocs()
	for b.Loop() {
		table.domain(names[i])
		i = (i + 1) % len(names)
	}
}
