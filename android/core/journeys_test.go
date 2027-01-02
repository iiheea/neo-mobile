package main

import (
	"context"
	"net/netip"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	D "github.com/miekg/dns"
	M "github.com/sagernet/sing/common/metadata"
)

func journeys(t *testing.T) map[string][]string {
	t.Helper()
	data, err := os.ReadFile("testdata/journeys.txt")
	if err != nil {
		t.Fatal(err)
	}
	groups := map[string][]string{}
	for _, line := range strings.Split(string(data), "\n") {
		tokens := strings.Fields(line)
		if len(tokens) == 0 || strings.HasPrefix(tokens[0], "#") {
			continue
		}
		if len(tokens) < 2 || groups[tokens[0]] != nil {
			t.Fatal("bad fixture", line)
		}
		groups[tokens[0]] = tokens[1:]
	}
	if len(groups) < 20 {
		t.Fatal("missing scenarios")
	}
	return groups
}

// The same egress is required from the login window to the billing frame,
// even when a resolver offers only domestic addresses. No live requests.
func TestInternationalJourneys(t *testing.T) {
	node, err := outbound("trojan://test@127.0.0.1:8443")
	if err != nil {
		t.Fatal(err)
	}
	s, err := profile(0, node, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	var hits atomic.Int32
	s.policy.classify = newAddressCache(func(context.Context, string) (addressAnswer, error) {
		hits.Add(1)
		return addressAnswer{[]netip.Addr{netip.MustParseAddr("223.5.5.5"), netip.MustParseAddr("2400:3200::1")}, time.Minute}, nil
	})
	groups := journeys(t)
	cases, misses, paths := 0, 0, 0
	unique := map[string]bool{}
	src := M.ParseSocksaddr("172.19.0.1:32222")
	for key, hosts := range groups {
		for _, h := range hosts {
			cases++
			unique[h] = true
			if !canonicalHost(h) {
				t.Fatal(h)
			}
			host := strings.ToUpper(h) + "."
			kind := index().domain(host)
			target := flowTarget{Host: h, Fake: true, NetWork: "tcp"}
			choice := s.policy.Match(&target)
			if kind != remote || s.policy.MatchDomain(host) || choice != "RainNode" {
				misses++
				t.Errorf("gap %s %s domain=%d route=%s", key, h, kind, choice)
				continue
			}
			for _, qtype := range []uint16{D.TypeA, D.TypeAAAA} {
				q := new(D.Msg).SetQuestion(host, qtype)
				msg, e := s.answer(context.Background(), q)
				if e != nil || len(msg.Answer) != 1 {
					t.Fatal(h, e)
				}
				var ip netip.Addr
				switch answer := msg.Answer[0].(type) {
				case *D.A:
					ip = netip.MustParseAddr(answer.A.String())
				case *D.AAAA:
					ip = netip.MustParseAddr(answer.AAAA.String())
				default:
					t.Fatal(h, "non-address answer")
				}
				for _, proto := range []string{"tcp", "udp"} {
					k, meta, done := s.selectFlow(src, M.SocksaddrFrom(ip, 443), proto, nil)
					if k == nil || k == s.direct || !meta.FakeIP || meta.Destination.Fqdn != h || meta.Destination.Port != 443 || done == nil {
						t.Fatal(key, h, ip, meta.Destination, proto)
					}
					done(nil)
					paths++
				}
			}
			for _, qtype := range []uint16{D.TypeHTTPS, D.TypeSVCB} {
				msg, e := s.answer(context.Background(), new(D.Msg).SetQuestion(host, qtype))
				if e != nil || len(msg.Answer) != 0 || msg.Rcode != D.RcodeSuccess {
					t.Fatal(h, "address hints exposed")
				}
			}
		}
	}
	t.Logf("groups=%d cases=%d unique=%d missing=%d lookups=%d A/AAAA x TCP/UDP paths=%d", len(groups), cases, len(unique), misses, hits.Load(), paths)
	if hits.Load() != 0 || s.proxy.active.refs.Load() != 1 {
		t.Fatal("secondary DNS or leaked endpoint")
	}
}

func TestInternationalBoundaries(t *testing.T) {
	p := &routingPolicy{table: index()}
	for h := range strings.FieldsSeq("www.alipay.com openapi.alipay.com alipayobjects.com wx.tenpay.com api.mch.weixin.qq.com wechatpay.com pay.weixin.qq.com user.95516.com gateway.95516.com unionpay.com www.unionpay.com www.95588.com mi.com www.doubao.com deepseek.com www.ctrip.com www.bilibili.com www.geetest.com www.gov.cn login.partner.microsoftonline.cn login.chinacloudapi.cn paypal.com.cn example.cn") {
		if index().domain(h) != mainland || !p.MatchDomain(h) || pathFor(p, flowTarget{Host: h, Fake: true}) != "DIRECT" {
			t.Error("lost domestic path", h)
		}
	}
	for h := range strings.FieldsSeq("www.google.com.invalid www.google.com.example.cn google.com.local cloudflare.com.home.arpa evilworkos.com fake-googleapis.cn stripe.com.example.invalid workos.com.cn google.com.internal mycdnworkos.com gstatic.cn.example.cn") {
		if index().domain(h) == remote {
			t.Error("wrong label boundary", h)
		}
	}
	for mode := range 3 {
		p.mode.Store(int32(mode))
		for _, hosts := range journeys(t) {
			for _, h := range hosts {
				for _, proto := range []string{"tcp", "udp"} {
					path := pathFor(p, flowTarget{Host: h, DstIP: netip.MustParseAddr("223.5.5.5"), NetWork: proto})
					if (path == "DIRECT") != (mode == 2) {
						t.Errorf("mode=%d %s %s via %s", mode, h, proto, path)
					}
					if pathFor(p, flowTarget{Host: h, DstIP: netip.MustParseAddr("10.0.0.1"), NetWork: proto}) != "DIRECT" {
						t.Fatal("local traffic sent outside")
					}
				}
			}
		}
	}
}

// Mapped flows must keep non-HTTPS ports for notifications, RTC and time
// sync. This checks destination selection, not protocol support at a node.
func TestInternationalPorts(t *testing.T) {
	s := serviceSession(t)
	src := M.ParseSocksaddr("172.19.0.1:36000")
	count := 0
	for _, task := range []struct {
		host, proto string
		ports       []uint16
	}{
		{"mtalk.google.com", "tcp", []uint16{5228, 5229, 5230}},
		{"android.googleapis.com", "tcp", []uint16{5228, 5229, 5230}},
		{"play.google.com", "udp", []uint16{5228, 5229, 5230}},
		{"fcm-xmpp.googleapis.com", "tcp", []uint16{5235, 5236}},
		{"time.google.com", "udp", []uint16{123}},
		{"stun.l.google.com", "udp", []uint16{19302}},
		{"turn.livekit.cloud", "udp", []uint16{3478}},
		{"chatgpt.livekit.cloud", "tcp", []uint16{443}},
		{"stun.nextcloud.com", "udp", []uint16{3478}},
	} {
		for _, six := range []bool{false, true} {
			ip, err := s.fake.Create(task.host, six)
			if err != nil {
				t.Fatal(err)
			}
			for _, p := range task.ports {
				dst := M.SocksaddrFrom(ip, p)
				k, m, done := s.selectFlow(src, dst, task.proto, nil)
				if k == nil || k == s.direct || !m.FakeIP || m.Destination.Fqdn != task.host ||
					m.Destination.Port != p || m.Network != task.proto || m.OriginDestination != dst || done == nil {
					t.Fatal(task.host, p, m.Destination, m.Network)
				}
				done(nil)
				count++
			}
		}
	}
	for _, h := range strings.Fields("stun.cloopen.com stun.miwifi.com stun.qq.com") {
		if !s.policy.MatchDomain(h) || index().domain(h) != mainland {
			t.Fatal("lost domestic STUN", h)
		}
	}
	if index().domain("nextcloud.com") == remote || index().domain("sub.stun.nextcloud.com") == remote {
		t.Fatal("exact STUN entry widened to the rest of the service")
	}
	t.Logf("non-web and realtime destination/port pairs=%d", count)
}

// A regional gateway does not confer the same route on every cloud tenant.
// Exercise mainland siblings even if a malicious or stale answer is cached.
func TestRegionalServiceBoundaries(t *testing.T) {
	p := &routingPolicy{table: index()}
	domestic := strings.Fields("dashscope.aliyuncs.com coding.dashscope.aliyuncs.com cn-beijing.dashscope.aliyuncs.com demo.cn-beijing.maas.aliyuncs.com demo.cn-shanghai.maas.aliyuncs.com oss-cn-hangzhou.aliyuncs.com sub.dashscope-us.aliyuncs.com sub.dashscope-intl.aliyuncs.com tokenhub.tencentmaas.com tokenhub.ap-guangzhou.tencentcloudapi.com tokenhub.tencentcloudmaas.com token-plan.maas.qianwenaiapi.com api.xiaomimimo.com token-plan-cn.xiaomimimo.com ark.cn-beijing.volces.com open.bigmodel.cn www.z.ai sub.z.ai chatglm.cn api-beijing.klingai.com sub.api-singapore.klingai.com qoder.cn qoder.sh qoder.ai sub.api1.qoder.sh www.trae.cn tongyi.aliyun.com jimeng.jianying.com www.coze.cn api.siliconflow.cn api.moonshot.cn api.minimax.chat www.hailuoai.com klingai.com www.kunlun.com wanzhi.com api.qnaigc.com api.ant-ling.com chat.d.run sh-02.d.run")
	domestic = append(domestic, strings.Fields(`
		cn-beijing.maas.qwencloudapi.com www.codebuddy.cn copilot.tencent.com
		www.modelscope.cn api-inference.modelscope.cn klingai.kuaishou.com
		tenant.codebuddy.ai tenant.modelscope.ai other.app.klingai.com
	`)...)
	for _, h := range domestic {
		if p.table.domain(h) != mainland || p.table.service(h) || listedWebsite(h) || !p.MatchDomain(h) || pathFor(p, flowTarget{Host: h, Fake: true}) != "DIRECT" {
			t.Error("regional override affected domestic traffic", h)
		}
	}
	international := strings.Fields("dashscope-intl.aliyuncs.com dashscope-us.aliyuncs.com coding-intl.dashscope.aliyuncs.com cn-hongkong.dashscope.aliyuncs.com llm-test.ap-southeast-1.maas.aliyuncs.com llm-test.ap-northeast-1.maas.aliyuncs.com llm-test.eu-central-1.maas.aliyuncs.com llm-test.us-east-1.maas.aliyuncs.com llm-test.cn-hongkong.maas.aliyuncs.com token-plan.maas.qwencloudapi.com tokenhub-intl.tencentmaas.com tokenhub-intl.tencentcloudmaas.com tokenhub-us.tencentcloudmaas.com tokenhub.ap-hongkong.tencentcloudapi.com tokenhub.intl.tencentcloudapi.com tokenhub.ap-singapore.tencentcloudapi.com token-plan-ams.xiaomimimo.com token-plan-sgp.xiaomimimo.com ark.ap-southeast.bytepluses.com chat.z.ai docs.z.ai api.z.ai z.ai api.moonshot.ai api.siliconflow.com api-singapore.klingai.com ark.eu-west.bytepluses.com ai.byteplus.com api1.qoder.sh api2.qoder.sh api3.qoder.sh wan.video create.wan.video")
	international = append(international, strings.Fields(`
		qwencloud.com www.qwencloud.com docs.qwencloud.com home.qwencloud.com
		maas.qwencloudapi.com ap-southeast-1.maas.qwencloudapi.com
		ap-northeast-1.maas.qwencloudapi.com eu-central-1.maas.qwencloudapi.com
		us-east-1.maas.qwencloudapi.com cn-hongkong.maas.qwencloudapi.com
		codebuddy.ai www.codebuddy.ai modelscope.ai www.modelscope.ai
		app.klingai.com lab.klingai.com auth.ampcode.com api.greptile.com
		descript-recordings.s3.amazonaws.com d32u7zi7n7c34o.cloudfront.net
	`)...)
	for _, h := range international {
		if !p.table.service(h) || p.table.domain(h) != remote || p.MatchDomain(h) || pathFor(p, flowTarget{Host: h, Fake: true}) != "RainNode" {
			t.Error("missing overseas endpoint", h)
		}
	}
	for _, h := range strings.Fields("company.webpubsub.azure.com other.blob.core.windows.net other.s3.amazonaws.com other.s3.us-east-1.amazonaws.com other.cloudflare.com unrelated.azure.com other.amazonaws.com other.githubusercontent.com sub.descript-assets.s3.amazonaws.com other.cloudfront.net www.gov.mo") {
		if p.table.service(h) || listedWebsite(h) {
			t.Error("unexpected change in shared service", h)
		}
	}
	for _, h := range strings.Fields(`
		other.maas.qwencloudapi.com sub.maas.qwencloudapi.com
		sub.ap-southeast-1.maas.qwencloudapi.com other.qwencloud.com
		unrelated.ampcode.com other.edgeimpulse.com
	`) {
		if p.table.service(h) || p.table.domain(h) == remote || listedWebsite(h) {
			t.Error("exact regional rule broadened", h)
		}
	}
	t.Logf("domestic=%d international=%d", len(domestic), len(international))
}
