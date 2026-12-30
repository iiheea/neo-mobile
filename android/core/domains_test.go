package main

import (
	"os"
	"strings"
	"testing"
	"time"
)

// Offline routing fixtures. No orders, accounts, personal links, ad clicks or
// application API calls are involved. Test the actual rule-mode classifier.
func TestDomesticDependencies(t *testing.T) {
	groups := map[string]string{
		"weixin":   "weixin.qq.com mp.weixin.qq.com open.weixin.qq.com pay.weixin.qq.com api.mch.weixin.qq.com wx.tenpay.com wechatpay.com qpay.qq.com res.wx.qq.com wx.qlogo.cn weixinbridge.com wechat.com",
		"mini":     "servicewechat.com servicewechat.com.cn wxapp.tc.qq.com wxapp.qq.com game.weixin.qq.com qpic.cn tcb.qcloud.la myqcloud.com gtimg.com qcloud.com wx.qlogo.cn cloud.tencent.com",
		"alipay":   "alipay.com mobile.alipay.com render.alipay.com openapi.alipay.com qr.alipay.com alipayobjects.com mdn.alipayobjects.com alipaydev.com alipaydns.com antgroup.com antfin.com alipay-eco.com aliyuncs.com",
		"hongguo":  "hongguoduanju.com fanqienovel.com fqnovel.com api3-normal-lf.fqnovel.com fqnovelpic.com fqnovelvod.com qznovelvod.com p3-novel-sign.byteimg.com v6-novelapp.ixigua.com bytegecko.com byteorge.com bytegoofy.com",
		"douyin":   "douyin.com douyincdn.com douyinliving.com douyinpic.com douyinvod.com douyinstatic.com snssdk.com zijieapi.com pstatp.com amemv.com byteimg.com bytegecko.com ecombdapi.com bytegslb.com volces.com",
		"kuaishou": "kuaishou.com ksapisrv.com static.yximgs.com gifshow.com w1.kskwai.com kspkg.com kuaishouzt.com kwaicdn.com adkwai.com yksdks.com inkuai.com",
		"heybox":   "api.xiaoheihe.cn xiaoheihe.cn imgheybox.max-c.com max-c.com heybox.cn",
		"meituan":  "meituan.com meituan.net sankuai.com dianping.com dpfile.com maoyan.com neixin.cn p0.meituan.net p1.meituan.net apimobile.meituan.com",
		"sdk":      "open.e.kuaishou.com log-sdk.ksapisrv.com pangolin-sdk-toutiao.com gdtimg.com ugdtimg.com oceanengine.com umeng.com umengcloud.com tanx.com mmstat.com getui.com jpush.cn",
	}
	p := &routingPolicy{table: index()}
	unique := map[string]bool{}
	for group, names := range groups {
		for h := range strings.FieldsSeq(names) {
			unique[h] = true
			if !p.MatchDomain(h) || pathFor(p, flowTarget{Host: h, NetWork: "tcp"}) != "DIRECT" || pathFor(p, flowTarget{Host: h, NetWork: "udp"}) != "DIRECT" {
				t.Error(group, h)
			}
		}
	}
	t.Logf("%d dependency groups / %d unique hosts", len(groups), len(unique))
}

// Explicit DNS-only diagnostic for the development machine. Use public hosts
// with the suffix list bypassed to exercise the same unclassified-name path.
func TestLiveAddressDecision(t *testing.T) {
	if os.Getenv("RAIN_CHECK_DNS") != "1" {
		t.Skip("opt-in DNS test")
	}
	cfg, err := profile(2, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer cfg.Close()
	cache := cfg.policy.classify
	for h := range strings.FieldsSeq("www.ruanyifeng.com www.yinwang.org www.williamlong.info www.zhangxinxu.com www.liaoxuefeng.com www.appinn.com www.iplaysoft.com www.xiaolincoding.com www.hello-algo.com www.qiniu.com www.douyin.com www.meituan.com www.sf-express.com heybox.cn www.kuaishou.com www.12306.cn www.10086.cn example.org www.iana.org www.w3.org") {
		start := time.Now()
		ip := cache.resolve(h)
		t.Logf("%s listed=%t direct=%t ms=%d", h, index().domain(h) != unknown, ip.IsValid(), time.Since(start).Milliseconds())
	}
}
