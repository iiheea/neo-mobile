package main

import (
	"context"
	"fmt"
	"net/netip"
	"os"
	"sync/atomic"
	"testing"
	"time"
)

// Long, opt-in test of the release budget itself, with no external DNS.
// Check both protocols while each delayed lookup is actually in flight.
func TestUnscaledClassification(t *testing.T) {
	if os.Getenv("RAIN_TIMED_STUDY") != "1" {
		t.Skip("set RAIN_TIMED_STUDY=1 for the 4 minute timing study")
	}
	for _, delay := range []int{100, 700, 900, 1800, 2100} {
		t.Run(fmt.Sprint(delay), func(t *testing.T) {
			t.Parallel()
			const name = "classify.example"
			for trial := range 100 {
				var launched atomic.Int32
				complete := make(chan struct{})
				c := newAddressCache(func(_ context.Context, h string) (addressAnswer, error) {
					launched.Add(1)
					time.Sleep(time.Duration(delay) * time.Millisecond)
					close(complete)
					return addressAnswer{ips: []netip.Addr{netip.MustParseAddr("223.5.5.5")}, ttl: time.Minute}, nil
				})
				policy := &routingPolicy{table: index(), classify: c}
				now := time.Now()
				read := func(proto string) string { return policy.Match(&flowTarget{Host: name, Fake: true, NetWork: proto}) }
				first := read("tcp")
				cost := time.Since(now).Milliseconds()
				<-complete
				if (delay < 850) != (first == "DIRECT") {
					t.Errorf("before budget=%v got=%s cost=%d", delay < 850, first, cost)
				}
				for _, proto := range []string{"tcp", "udp"} {
					if next := read(proto); next != first {
						t.Fatal("late answer reversed path", delay, trial, first, next)
					}
				}
				if launched.Load() != 1 {
					t.Fatal("repeated lookup", delay, trial)
				}
				t.Logf("delay=%d trial=%d observedMs=%d path=%s kept=2", delay, trial+1, cost, first)
			}
		})
	}
}

// The deadline notification can itself be delayed while both the app and
// resolver are descheduled. Simulate the monotonic clock passing the budget
// before context cancellation is dispatched.
func TestReplyAtOrAfterClassificationDeadline(t *testing.T) {
	for _, ms := range []int{700, 849, 850, 851, 902, 2000} {
		t.Run(fmt.Sprint(ms), func(t *testing.T) {
			for round := range 100 {
				now := time.Now()
				var lookups atomic.Int32
				cache := newAddressCache(func(ctx context.Context, host string) (addressAnswer, error) {
					lookups.Add(1)
					now = now.Add(time.Duration(ms) * time.Millisecond)
					return addressAnswer{[]netip.Addr{netip.MustParseAddr("223.5.5.5")}, time.Minute}, nil
				})
				cache.now = func() time.Time { return now }
				for range 3 {
					if got := cache.resolve("test.example").IsValid(); got != (ms < 850) {
						t.Fatalf("ms=%d round=%d accepted=%v", ms, round, got)
					}
				}
				if lookups.Load() != 1 {
					t.Fatal("late response changed the next decision")
				}
			}
		})
	}
}
