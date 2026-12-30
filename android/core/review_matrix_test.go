package main

import (
	"context"
	"encoding/csv"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Replay named evidence from the review without copying the source rule lists
// into the APK. A generated subdomain is a negative control, never a rule.
func TestExpansionAgainstReview(t *testing.T) {
	input := os.Getenv("RAIN_MATRIX")
	if input == "" {
		t.Skip("review data unavailable")
	}
	base := filepath.Dir(input)
	sign, err := os.ReadFile("../app/src/main/assets/local.rainrules")
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Fields(string(sign))
	if len(lines) != 64 || lines[1] != "RAIN-RULES-1" || lines[2] != "3" || lines[3] != "Rain-20-exact" {
		t.Fatal("wrong package")
	}
	db := index()
	localIP := netip.MustParseAddr("223.5.5.5")
	mk := func() *routingPolicy {
		return &routingPolicy{table: db, classify: newAddressCache(func(context.Context, string) (addressAnswer, error) {
			return addressAnswer{[]netip.Addr{localIP}, time.Minute}, nil
		})}
	}
	before, after := mk(), mk()
	if !after.loadRules(request{RuleVersion: 3, Pack: lines[4:]}, false) {
		t.Fatal("candidate not compatible")
	}
	for _, h := range lines[4:] {
		for _, proto := range []string{"tcp", "udp"} {
			for _, name := range []string{h, strings.ToUpper(h) + ".", "scope-check." + h, h + ".outside.example", "extra-" + h} {
				m := flowTarget{Host: name, Fake: true, NetWork: proto}
				n := m
				prev := before.Match(&m)
				next := after.Match(&n)
				if name == h || strings.ToUpper(h)+"." == name {
					if next != "RainNode" || prev != "DIRECT" {
						t.Fatal(name, prev, next)
					}
				} else if next != prev {
					t.Fatal("scope leak", name)
				}
			}
		}
	}
	outPath := os.Getenv("RAIN_EXTRA_OUT")
	var w *csv.Writer
	if outPath != "" {
		file, err := os.Create(outPath)
		if err != nil {
			t.Fatal(err)
		}
		defer file.Close()
		w = csv.NewWriter(file)
		defer w.Flush()
		w.Write([]string{"表", "行", "地址或主机", "可编辑性代码", "基线", "可选扩展3", "子域影响", "结论"})
	}
	for _, group := range []struct {
		name   string
		col, n int
	}{{"31", 0, 1245}, {"24", 0, 465}, {"26", 0, 47}, {"27", 1, 243}, {"32", 1, 43}, {"33", 2, 34}} {
		files, err := filepath.Glob(filepath.Join(base, group.name+"-*.csv"))
		if err != nil || len(files) != 1 {
			t.Fatal(files, err)
		}
		f, err := os.Open(files[0])
		if err != nil {
			t.Fatal(err)
		}
		rows, err := csv.NewReader(f).ReadAll()
		f.Close()
		if err != nil || len(rows)-1 != group.n {
			t.Fatal(group.name, len(rows), err)
		}
		changes := 0
		for i, row := range rows[1:] {
			h := row[group.col]
			value := db.eligibility(h)
			if group.name == "26" && value == 0 {
				t.Fatal("conflict editable", h)
			}
			m := flowTarget{Host: h, Fake: true}
			if ip, err := netip.ParseAddr(h); err == nil {
				m = flowTarget{DstIP: ip}
			}
			if group.name == "33" {
				m.Fake = false
			}
			a, b := "", ""
			for _, proto := range []string{"tcp", "udp"} {
				x, y := m, m
				x.NetWork = proto
				y.NetWork = proto
				a, b = before.Match(&x), after.Match(&y)
				if group.name == "33" {
					col := 7
					if proto == "udp" {
						col = 8
					}
					expected := map[string]string{"直连": "DIRECT", "节点": "RainNode"}[row[col]]
					if a != expected || b != expected {
						t.Fatal("legacy fixture", h, a, b, expected)
					}
				}
			}
			note := "保留现行判断"
			if value == 4 {
				note = "共享或冲突项冻结，不接受例外"
			}
			if group.name == "27" {
				note = "保留原方向，反向提名不采用"
			}
			if group.name == "26" {
				note = "冻结，原有判断不变"
			}
			if a != b {
				if !after.extra.Load().pack[h] || value != 0 || b != "RainNode" {
					t.Fatal("unapproved", h, a, b)
				}
				changes++
				note = "仅确认扩展后，精确主机走节点"
			}
			x := flowTarget{Host: "negative." + h, Fake: true}
			y := x
			if before.Match(&x) != after.Match(&y) {
				t.Fatal("child", h)
			}
			if w != nil {
				w.Write([]string{group.name, fmt.Sprint(i + 1), h, fmt.Sprint(value), a, b, "无", note})
			}
		}
		t.Logf("table=%s n=%d explicit optional changes=%d unexpected=0", group.name, group.n, changes)
	}
	t.Logf("exact=%d positives+negatives=%d", len(lines)-4, (len(lines)-4)*10)
}
