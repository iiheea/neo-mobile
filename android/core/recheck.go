package main

import (
	"context"
	"time"
)

const (
	multipleFailures = -17
	inconclusive     = -18
)

// A user-initiated original-route check. Diagnostics do not vote in the passive
// health window. They can veto, but can never grant failover on their own.
type review struct {
	key      string
	token    *evidence
	progress uint64
	business bool
	verdict  int
	results  [2]timing
	expires  time.Time
}

func (o *observer) beginReview(key string) review {
	return review{key: key, token: o.identity.Load(), progress: o.progress.Load(), business: o.health.failing(time.Now()), verdict: incomplete}
}
func (v review) same(o *observer) bool {
	return o != nil && v.token != nil && o.identity.Load() == v.token && v.progress == o.progress.Load()
}
func (v review) allows(o *observer, key string, mode int) bool {
	return key != "" && v.key == key && v.business && v.verdict == multipleFailures && v.same(o) &&
		mode == int(v.token.mode) && mode != 2 && time.Now().Before(v.expires)
}
func eligibleFailure(t timing) bool {
	for _, n := range []int{t.primary, t.alternate} {
		switch n {
		case -3, -4, -6, -7, -8, -11, -15, -16:
		default:
			return false
		}
	}
	return true
}
func (v review) run(ctx context.Context, o *observer, wait time.Duration, attempt func(context.Context) timing) review {
	if v.token == nil || v.token.mode == 2 {
		return v
	}
	for i := 0; i < 2; i++ {
		if i != 0 {
			select {
			case <-ctx.Done():
				return v
			case <-time.After(wait):
			}
		}
		if ctx.Err() != nil || !v.same(o) {
			return v
		}
		v.results[i] = attempt(ctx)
		if ctx.Err() != nil || !v.same(o) {
			return v
		}
		if v.results[i].exchange > 0 {
			v.verdict = 0
			return v
		}
		if !eligibleFailure(v.results[i]) {
			v.verdict = inconclusive
			return v
		}
	}
	if v.business {
		v.verdict = multipleFailures
		v.expires = time.Now().Add(40 * time.Second)
	} else {
		v.verdict = inconclusive
	}
	return v
}
func (v review) probe(ctx context.Context, o *observer, r *route) review {
	return v.run(ctx, o, 2*time.Second, func(ctx context.Context) timing {
		const budget = 6 * time.Second
		p := newProbeWithBudget(r, roots, budget)
		defer p.transport.CloseIdleConnections()
		return race204(ctx, budget, p.sample)
	})
}
