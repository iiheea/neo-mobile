package main

import (
	"context"
	"testing"
	"time"
)

func TestOriginalRouteVeto(t *testing.T) {
	const key = "verify"
	failed := timing{exchange: -3, primary: -3, alternate: -7}
	success := timing{exchange: 100, primary: -3, alternate: 100}
	rounds := 0
	for range 30 {
		for _, kind := range []string{"verified", "sole-site", "no-business", "one-time", "restored", "first-good", "other-failure", "auth", "cancel", "late-success", "mode", "revision", "pause", "no-permission", "expiry", "after-probe", "captive", "old-success"} {
			rounds++
			ctx, cancel := context.WithCancel(context.Background())
			o := newObserver("a", 0, 1, 0)
			if kind != "no-business" {
				for i, h := range []string{"a.example.com", "cdn.example.com", "example.net"} {
					if kind == "sole-site" {
						h = "a.example.com"
					}
					if kind == "one-time" && i > 0 {
						break
					}
					o.health.fail(time.Now(), h)
				}
			}
			if kind == "old-success" {
				o.health.reset()
			}
			v := o.beginReview(key)
			if kind == "pause" {
				cancel()
			}
			i := 0
			v = v.run(ctx, o, 0, func(ctx context.Context) timing {
				i++
				switch kind {
				case "cancel":
					cancel()
				case "late-success":
					o.progress.Add(1)
				case "revision":
					o.identify("a", 0, 2, 0)
				case "restored":
					if i == 2 {
						return success
					}
				case "first-good":
					return success
				case "other-failure":
					return timing{exchange: -9, primary: -9, alternate: -3}
				case "auth":
					return timing{exchange: -10, primary: -10}
				case "captive":
					return timing{exchange: -9, primary: -9, alternate: -9}
				}
				return failed
			})
			cancel()
			k, m := key, 0
			switch kind {
			case "mode":
				m = 2
			case "no-permission":
				k = ""
			case "after-probe":
				o.progress.Add(1)
			case "expiry":
				v.expires = time.Now().Add(-time.Second)
			}
			if v.allows(o, k, m) != (kind == "verified") {
				t.Fatal(kind, v)
			}
			if kind == "first-good" && i != 1 || kind == "restored" && (i != 2 || v.verdict != 0) || kind == "pause" && i != 0 {
				t.Fatal(kind, i, v)
			}
		}
	}
	t.Log("30 x 18 gate cases", rounds, "including 30 valid manual approvals and 510 vetoes")
}
