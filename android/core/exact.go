package main

import (
	"net/netip"
	"strings"
)

// Personal rules never change the meaning of an IP-only flow. Preserve a
// virtual mapping even for a direct exception so revocation works immediately.
type exactRules struct {
	version  int64
	pack     map[string]bool
	personal map[string]string
}

var frozen = func() map[string]bool {
	m := make(map[string]bool)
	for _, h := range strings.Fields(`
127.skk.moe 265.com adimages.sina.com.hk admin.recaptcha.net analytics.strava.com api-secure.recaptcha.net api-verify.recaptcha.net api.crisp.chat api.recaptcha.net apps5.oingo.com avail.googleflights.net avistaz.to bilibili.tv cdn.angruo.com clickserve.cc-dt.com config.ubnt.com dartsearch-cn.net dl.ubnt.com garmin.com globalsign.com gongyichuangyi.net googleapis-cn.com googleapps-cn.com googleflights-cn.net gstatic-cn.com gtm.oasisfeng.com gvt1-cn.com gvt2-cn.com hasi.wang hdsky.me help.ubnt.com helpshift.com hrtsea.com ip.istatmenus.app izatcloud.net mirrorlist.cdn.skk.moe oascentral.sina.com.hk qpx.googleflights.net recaptcha-cn.net recaptcha.net simplecd.me ubnt.com weather.com www.destinationurl.com www.pxcc.com www.recaptcha-cn.net www.recaptcha.net
workos.com workoscdn.com dropboxcaptcha.net dropboxchallenge.com dropboxpreviews.com
singpass.gov.sg yunshanfu.com paypay.ne.jp chase.com bmo.com dbs.com.sg
`) {
		m[h] = true
	}
	return m
}()

func canonicalHost(h string) bool {
	if len(h) > 253 || len(h) < 3 || !strings.Contains(h, ".") || strings.ToLower(h) != h {
		return false
	}
	if _, err := netip.ParseAddr(h); err == nil {
		return false
	}
	labels := strings.Split(h, ".")
	for _, s := range labels {
		if len(s) == 0 || len(s) > 63 || s[0] == '-' || s[len(s)-1] == '-' {
			return false
		}
		for _, c := range s {
			if c != '-' && !(c >= 'a' && c <= 'z') && !(c >= '0' && c <= '9') {
				return false
			}
		}
	}
	last := labels[len(labels)-1]
	return len(last) >= 2 && !strings.HasPrefix(last, "0x") && strings.ContainsAny(last, "abcdefghijklmnopqrstuvwxyz")
}

// 0 may be customized. 1..3 are built-in decisions. 4 freezes contested
// and shared verification names without changing their current behavior.
func (t *routeIndex) eligibility(h string) int {
	if !canonicalHost(h) {
		return -1
	}
	if d := t.domain(h); d != unknown {
		return int(d)
	}
	for s := h; s != ""; {
		if frozen[s] {
			return 4
		}
		_, s, _ = strings.Cut(s, ".")
	}
	return 0
}
func (p *routingPolicy) loadRules(req request, live bool) bool {
	if len(req.Pack) > 512 || len(req.Personal) > 128 || req.RuleVersion < 0 || (req.RuleVersion == 0) != (len(req.Pack) == 0) {
		return false
	}
	r := &exactRules{version: req.RuleVersion, pack: make(map[string]bool), personal: make(map[string]string)}
	if live {
		prev := p.extra.Load()
		if prev == nil || len(req.Pack) != 0 {
			return false
		}
		r.version = prev.version
		r.pack = prev.pack
	}
	for _, h := range req.Pack {
		if p.table.eligibility(h) != 0 || r.pack[h] {
			return false
		}
		r.pack[h] = true
	}
	for h, v := range req.Personal {
		if p.table.eligibility(h) != 0 || r.pack[h] || (v != "node" && v != "direct") {
			return false
		}
		r.personal[h] = v
	}
	p.extra.Store(r)
	return true
}
func (r *exactRules) choose(h string) (string, string) {
	if r == nil || h == "" {
		return "", ""
	}
	key := strings.ToLower(strings.TrimSuffix(h, "."))
	if r.pack[key] {
		return "RainNode", "pack"
	}
	switch r.personal[key] {
	case "node":
		return "RainNode", "exception"
	case "direct":
		return "DIRECT", "exception"
	}
	return "", ""
}
