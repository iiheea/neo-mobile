package main

import (
	"context"
	_ "embed"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

//go:embed domestic.txt
var domesticDomains string

func TestDomesticAndGlobalPaths(t *testing.T) {

	for mode := 0; mode <= 2; mode++ {
		node, err := outbound("trojan://test@node.invalid:443#One")
		if err != nil {
			t.Fatal(err)
		}
		cfg, err := profile(mode, node, nil)
		if err != nil {
			t.Fatal(err)
		}
		defer cfg.Close()
		check := func(addr string, domestic bool) {
			t.Helper()
			want := "RainNode"
			if mode == 2 || (mode == 0 && domestic) {
				want = "DIRECT"
			}
			if got := sitePath(cfg, addr); got != want || cfg.path(got) == nil {
				t.Errorf("mode=%d %s got %q expected %s", mode, addr, got, want)
			}
		}
		for i, addr := range websites {
			check(addr, i == 3 || i == 9 || i == 10 || i == 11)
		}
		for _, addr := range []string{"https://notjd.com/", "https://jd.com.example.org/", "https://example.net/", "https://bilibili.com.example.net/", "https://example.cn.net/"} {
			check(addr, false)
		}
		domains := strings.Fields(domesticDomains)
		if len(domains) != 286 {
			t.Fatal("incomplete built-in rules")
		}
		for _, domain := range domains {
			check("https://test."+domain+"/", true)
		}
	}
}

func TestSiteHasOneContinuousDeadline(t *testing.T) {
	calls := 0
	tr := localRoundTrip(func(r *http.Request) (*http.Response, error) {
		calls++
		end, ok := r.Context().Deadline()
		if !ok || time.Until(end) < 11*time.Second || time.Until(end) > siteBudget {
			t.Fatal("first request lost part of its 12s budget")
		}
		return &http.Response{StatusCode: 204, Body: http.NoBody}, nil
	})
	if r := checkSite(context.Background(), tr, pingURL); r.code != 204 || calls != 1 {
		t.Fatal(r, calls)
	}
}

func TestTimeoutConfirmationUsesRemainingBatchAndPreservesFirst(t *testing.T) {
	batch, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	slots := make(chan struct{}, 2)
	calls := 0
	tr := localRoundTrip(func(r *http.Request) (*http.Response, error) {
		calls++
		if calls == 1 {
			<-r.Context().Done()
			return nil, r.Context().Err()
		}
		if r.Context().Err() != nil {
			t.Fatal("expired request deadline reused")
		}
		end, _ := r.Context().Deadline()
		limit, _ := batch.Deadline()
		if end.After(limit) {
			t.Fatal("outlived batch")
		}
		return &http.Response{StatusCode: 204, Body: http.NoBody}, nil
	})
	first := checkWithBudget(batch, tr, pingURL, 20*time.Millisecond)
	if first.code != -3 || !first.confirmTimeout {
		t.Fatal(first)
	}
	result := confirmSite(batch, tr, pingURL, first, slots)
	if result.code != 204 || result.first != -3 || result.confirmTimeout || !result.retried || calls != 2 {
		t.Fatal(result, calls)
	}
	cancel()
	confirmSite(batch, tr, pingURL, first, slots)
	if calls != 2 || len(slots) != 0 {
		t.Fatal("cancel failed or confirmation slot leaked")
	}
}

func TestTwelveSitesCanAllStartBySecondWave(t *testing.T) {
	for _, count := range []int{1, 3, 4, 5, 8, 12} {
		group := make([]int, count)
		for i := range group {
			group[i] = i
		}
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		arrived := make(chan int, count)
		release := make(chan struct{}, count)
		done := make(chan struct{})
		go func() {
			runGroup(ctx, group, func(i int) {
				arrived <- i
				select {
				case <-ctx.Done():
				case <-release:
				}
			})
			close(done)
		}()
		slots := min(count, max(2, (count+1)/2))
		for i := range count {
			if i == slots {
				for range slots {
					release <- struct{}{}
				}
			}
			select {
			case <-ctx.Done():
				cancel()
				t.Fatal("last sites were stranded", count, i)
			case <-arrived:
			}
		}
		close(release)
		<-done
		cancel()
	}
}

func TestCancelledSitesDoNotDialOrRetry(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	var calls atomic.Int32
	runGroup(ctx, []int{1, 2, 3, 4, 5}, func(i int) { calls.Add(1) })
	if calls.Load() != 0 {
		t.Fatal("launched after stop")
	}
	ctx, cancel = context.WithCancel(context.Background())
	defer cancel()
	tr := localRoundTrip(func(*http.Request) (*http.Response, error) { calls.Add(1); cancel(); return nil, context.Canceled })
	if r := checkSite(ctx, tr, pingURL); r.code >= 0 || calls.Load() != 1 {
		t.Fatal("retried after cancellation")
	}
}
