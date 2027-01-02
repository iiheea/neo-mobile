package main

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	D "github.com/miekg/dns"
)

func pathFor(p *routingPolicy, m flowTarget) string {
	path := p.Match(&m)
	return path
}

func TestAppAndCDNRoutes(t *testing.T) {
	// Host fixtures include secondary domains used for content, maps, push,
	// authentication, cloud storage, OTA and media rather than just home pages.
	groups := map[string]string{
		"devices":   "www.oppo.com www.oplus.com push.heytapmobi.com cdn.heytapimage.com www.oneplus.com www.honor.com api.xiaomi.com push.mi.com miwifi.com dbankcdn.com www.vivo.com",
		"video":     "api.bilibili.com i0.hdslb.com upos-sz-mirrorcos.bilivideo.com www.douyin.com v3-dy-o.zjcdn.com www.kuaishou.com static.yximgs.com www.iqiyi.com www.mgtv.com",
		"shopping":  "www.vip.com www.suning.com www.dangdang.com img.alicdn.com img10.360buyimg.com mobile.yangkeduo.com img.pddpic.com www.xiaomiyoupin.com",
		"travel":    "www.ctrip.com www.12306.cn www.hellobike.com www.mafengwo.cn www.qyer.com restapi.amap.com api.didiglobal.com www.xiaopeng.com www.yiche.com",
		"finance":   "www.xueqiu.com www.95588.com www.cmbchina.com www.bankcomm.com www.eastmoney.com www.psbc.com www.unionpay.com",
		"logistics": "www.sf-express.com www.kuaidi100.com www.yto.net.cn www.cainiao.com www.huolala.cn",
		"education": "www.icourse163.org www.zuoyebang.com www.youdao.com www.nowcoder.com",
		"work":      "www.kingdee.com www.zhipin.com www.51job.com www.lagou.com www.qcc.com open.feishu.cn www.dingtalk.com www.wps.cn",
		"games":     "www.mihoyo.com www.taptap.cn www.biligame.com www.douyu.com www.huya.com",
		"community": "www.zhihu.com sns-webpic-qc.xhscdn.com www.xiaohongshu.com www.douban.com www.coolapk.com www.sohu.com www.58.com",
		"cloud":     "www.qiniu.com www.alipan.com www.lanzou.com www.geetest.com www.pgyer.com www.dji.com www.volcengine.com oss-cn-hangzhou.aliyuncs.com www.gitee.com",
		"media":     "music.163.com www.kugou.com www.ximalaya.com www.qimao.com www.damai.cn www.ithome.com",
		"ai":        "www.doubao.com www.deepseek.com www.liblib.art doubaocdn.com",
		"public":    "www.95598.cn www.10086.cn www.10010.com www.189.cn www.chunyuyisheng.com www.gov.cn www.edu.cn",
	}
	p := &routingPolicy{table: index()}
	count := 0
	for group, raw := range groups {
		for _, h := range strings.Fields(raw) {
			count++
			if !p.MatchDomain(h) || pathFor(p, flowTarget{Host: strings.ToUpper(h) + ".", NetWork: "tcp"}) != "DIRECT" || pathFor(p, flowTarget{Host: h, NetWork: "udp"}) != "DIRECT" {
				t.Errorf("%s: %s", group, h)
			}
		}
	}
	t.Logf("%d categories / %d host names", len(groups), count)
	for _, h := range strings.Fields("www.google.com api.github.com githubusercontent.com x.com youtube.com www.cloudflare.com www.netflix.com discord.com tiktok.com openai.com example.top example.wang evilcn.net example.cn.net eviljd.com bilibili.com.foreign.invalid notoppo.com test.cn.invalid a..b.cn foo.api.alibabacloud.com") {
		if p.MatchDomain(h) || pathFor(p, flowTarget{Host: h}) != "RainNode" {
			t.Errorf("unexpected direct path: %s", h)
		}
	}
}

func TestRouteTableCoverage(t *testing.T) {
	table := index()
	// Only these exact international entry points override a mainland
	// suffix. www is itself an explicit exception for just two of them.
	reviewedWWW := map[string]destination{"z.ai": mainland, "codebuddy.ai": remote, "modelscope.ai": remote}
	overrides := make(map[string]bool)
	for _, tc := range []struct {
		raw  string
		kind destination
		min  int
	}{{cnText, mainland, 100000}, {cnFull, mainland, 10}, {remoteText, remote, 20000}, {remoteFull, remote, 100}} {
		count := 0
		for name := range strings.FieldsSeq(tc.raw) {
			count++
			want := tc.kind
			if www, ok := reviewedWWW[name]; ok && tc.raw == cnText {
				host := "www." + name
				if overrides[name] || table.exact[name] != remote || !table.service(name) ||
					table.domain(host) != www || table.service(host) != (www == remote) ||
					(www == remote && table.exact[host] != remote) {
					t.Fatal("unexpected international entry point", name)
				}
				for _, sibling := range []string{"new." + name, "new." + host} {
					if table.domain(sibling) != mainland || table.service(sibling) || listedWebsite(sibling) {
						t.Fatal("international override escaped its exact name", sibling)
					}
				}
				overrides[name] = true
				want = remote
			}
			if table.domain(name) != want {
				t.Fatalf("table conflict: %s", name)
			}
		}
		if count < tc.min {
			t.Fatal("truncated list", count)
		}
	}
	if len(overrides) != len(reviewedWWW) {
		t.Fatal("review changed apex and suffix rules", overrides)
	}
	v4, v6 := 0, 0
	for i, n := range table.prefixes {
		if n.Addr().Is4() {
			v4++
		} else {
			v6++
		}
		if i > 0 && (!table.prefixes[i-1].Addr().Less(n.Addr()) || table.prefixes[i-1].Overlaps(n)) {
			t.Fatal("CIDR order", n)
		}
		last := n.Addr().As16()
		for bit := 0; bit < n.Addr().BitLen()-n.Bits(); bit++ {
			last[15-bit/8] |= 1 << (bit % 8)
		}
		if table.address(n.Addr()) != mainland || table.address(netip.AddrFrom16(last).Unmap()) != mainland {
			t.Fatal("CIDR edge", n)
		}
	}
	if v4 < 6000 || v6 < 3000 {
		t.Fatal(v4, v6)
	}
}

func TestPublicAndLocalIPModes(t *testing.T) {
	p := &routingPolicy{table: index()}
	for i := range 3 {
		p.mode.Store(int32(i))
		for _, set := range []struct {
			ips    string
			direct bool
		}{
			{"127.0.0.1 100.64.0.1 100.127.255.255 10.1.1.1 172.16.2.1 192.168.1.1 169.254.1.4 ::1 fe80::1 fd00::1 224.0.0.251 ff02::fb", true},
			{"223.5.5.5 ::ffff:223.5.5.5 119.29.29.29 180.76.76.76 114.114.114.114 202.120.2.119 2400:3200::1 2402:4e00:: 240e:4c:4008::1 2408:8000::1", i != 1},
			{"8.8.8.8 1.1.1.1 9.9.9.9 101.101.101.101 168.95.1.1 203.198.80.0 202.175.3.8 100.128.0.1 172.32.0.1 2001:4860:4860::8888 2606:4700:4700::1111", i == 2},
		} {
			for _, ip := range strings.Fields(set.ips) {
				for _, network := range []string{"tcp", "udp"} {
					got := pathFor(p, flowTarget{DstIP: netip.MustParseAddr(ip), NetWork: network})
					if (got == "DIRECT") != set.direct {
						t.Error(i, ip, network, got)
					}
				}
			}
		}
	}
}

func TestUnknownNamesRequirePositiveEvidence(t *testing.T) {
	p := &routingPolicy{table: index()}
	for _, tc := range []struct {
		reply string
		want  bool
	}{{"223.5.5.5 2400:3200::1", true}, {"8.8.8.8 223.5.5.5", false}, {"", false}, {"10.0.0.1", false}, {"2606:4700:4700::1111", false}} {
		cache := newAddressCache(func(context.Context, string) (addressAnswer, error) {
			var ips []netip.Addr
			for _, s := range strings.Fields(tc.reply) {
				ips = append(ips, netip.MustParseAddr(s))
			}
			return addressAnswer{ips, time.Minute}, nil
		})
		got := cache.resolve("fixture.example").IsValid()
		if got != tc.want {
			t.Fatal(tc.reply, got)
		}
	}
	if pathFor(p, flowTarget{Host: "github.com", DstIP: netip.MustParseAddr("223.5.5.5")}) != "RainNode" {
		t.Fatal("known remote name overridden")
	}
	block := make(chan struct{})
	defer close(block)
	start := time.Now()
	if newAddressCache(func(context.Context, string) (addressAnswer, error) { <-block; return addressAnswer{}, nil }).resolve("fixture.example").IsValid() || time.Since(start) > 1500*time.Millisecond {
		t.Fatal("classification timeout")
	}
}

func TestBothDNSFamiliesAndTTL(t *testing.T) {
	for _, other := range []string{"empty", "unavailable", "overseas", "domestic"} {
		lookup := classificationLookup(func(ctx context.Context, q *D.Msg) (*D.Msg, error) {
			m := new(D.Msg).SetReply(q)
			text := "studio.example. 45 IN A 223.5.5.5"
			if q.Question[0].Qtype == D.TypeAAAA {
				switch other {
				case "empty":
					return m, nil
				case "unavailable":
					return nil, invalid
				case "overseas":
					text = "studio.example. 30 IN AAAA 2606:4700:4700::1111"
				case "domestic":
					text = "studio.example. 12 IN AAAA 2400:3200::1"
				}
			}
			rr, err := D.NewRR(text)
			m.Answer = []D.RR{rr}
			return m, err
		})
		if other == "domestic" {
			r, err := lookup(context.Background(), "studio.example")
			if err != nil || r.ttl != 12*time.Second {
				t.Fatal("TTL", r, err)
			}
		}
		got := newAddressCache(lookup).resolve("studio.example").IsValid()
		if got != (other == "empty" || other == "domestic") {
			t.Error(other, got)
		}
	}
}

func TestOneLookupForConcurrentSockets(t *testing.T) {
	var count atomic.Int32
	gate := make(chan struct{})
	p := &routingPolicy{table: index(), classify: newAddressCache(func(ctx context.Context, h string) (addressAnswer, error) {
		count.Add(1)
		<-gate
		return addressAnswer{[]netip.Addr{netip.MustParseAddr("223.5.5.5")}, time.Minute}, nil
	})}
	var jobs sync.WaitGroup
	for i := range 64 {
		jobs.Go(func() {
			m := flowTarget{Host: "Studio.Example.", Fake: true, NetWork: "tcp"}
			if i%2 == 1 {
				m.NetWork = "udp"
				m.Host = "studio.example"
			}
			path := p.Match(&m)
			if path != "DIRECT" || m.Host != "" || m.DstIP.String() != "223.5.5.5" {
				t.Error(path, m.Host, m.DstIP)
			}
		})
	}
	close(gate)
	jobs.Wait()
	for _, h := range strings.Fields("cdninstagram.com graph.instagram.com i.instagram.com static.cdninstagram.com video-hkg4-1.xx.fbcdn.net www.facebook.com threads.net") {
		if pathFor(p, flowTarget{Host: h, Fake: true}) != "RainNode" {
			t.Error(h)
		}
	}
	if count.Load() != 1 {
		t.Fatalf("%d queries", count.Load())
	}
	if index().address(netip.MustParseAddr("64:ff9b::df05:505")) != mainland || index().address(netip.MustParseAddr("64:ff9b::808:808")) != remote {
		t.Fatal("NAT64")
	}
	m := &flowTarget{Host: "cdn.example", DstIP: netip.MustParseAddr("223.5.5.5")}
	if path := p.Match(m); path != "DIRECT" || m.Host != "" {
		t.Fatal("re-resolved real address")
	}
}

func TestColdDirectAndFakeIPContinuity(t *testing.T) {

	cfg, err := profile(2, nil, []string{"127.0.0.1"})
	if err != nil {
		t.Fatal(err)
	}
	p := cfg.policy
	r := cfg.proxy

	defer cfg.Close()

	if r.active.p.Type() != "reject" || sitePath(cfg, websites[0]) != "DIRECT" {
		t.Fatal("direct cold start")
	}
	m := new(D.Msg).SetQuestion("github.com.", D.TypeA)
	answer, err := cfg.answer(context.Background(), m)
	if err != nil || len(answer.Answer) != 1 {
		t.Fatal(err)
	}
	ip := netip.MustParseAddr(answer.Answer[0].(*D.A).A.String())
	for _, mode := range []int32{2, 0, 1, 0, 2} {
		p.mode.Store(mode)
		if h, ok := cfg.fake.Store().Lookup(ip); !ok || h != "github.com" {
			t.Fatal("lost mapping", h)
		}
		if p.MatchDomain("www.dji.com") != (mode != 1) || p.MatchDomain("github.com") {
			t.Fatal("DNS mode", mode)
		}
	}
}

func TestControlLoopKeepsAdapterAndRejectsStaleModes(t *testing.T) {

	raw := "trojan://test@node.invalid:443#One"
	node, _ := outbound(raw)
	cfg, err := profile(0, node, nil)
	if err != nil {
		t.Fatal(err)
	}
	r := cfg.proxy
	defer cfg.Close()
	old := r.active
	queue := make(chan request, 8)
	reader, writer := io.Pipe()
	lines := bufio.NewReader(reader)
	done := make(chan struct{})
	go func() { defer close(done); controlLoop(queue, r, cfg, raw, writer) }()
	defer func() { close(queue); reader.Close(); <-done; writer.Close() }()
	expect := func(want string) {
		t.Helper()
		line, e := lines.ReadString('\n')
		if e != nil || strings.TrimSpace(line) != want {
			t.Fatal(want, line, e)
		}
	}
	queue <- request{Op: "prepare", Mode: 2, Key: "stale"}
	expect("candidate stale 0")
	for i, mode := range []int{1, 0, 2, 1, 2, 0} {
		key := fmt.Sprint(i)
		queue <- request{Op: "prepare", Mode: mode, Key: key, Nodes: []string{raw}}
		expect("candidate " + key + " 0")
		queue <- request{Op: "commit", Key: "stale"}
		expect("aborted stale -12")
		queue <- request{Op: "commit", Key: key}
		expect("applied " + key + " 0")
		if (sitePath(cfg, websites[3]) == "DIRECT") != (mode != 1) || (sitePath(cfg, websites[0]) == "DIRECT") != (mode == 2) || r.active != old {
			t.Fatal("mode or adapter", mode)
		}
	}
	queue <- request{Op: "prepare", Key: "bad", Mode: 1, Nodes: []string{"invalid"}}
	expect("candidate bad -2")
	queue <- request{Op: "commit", Key: "bad"}
	expect("aborted bad -12")
	queue <- request{Op: "prepare", Key: "end", Mode: 2}
	expect("candidate end 0")
	if cfg.policy.mode.Load() != 0 || r.active != old {
		t.Fatal("failed prepare altered active route")
	}
}
