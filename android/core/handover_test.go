package main

import (
	"bufio"
	"context"
	"fmt"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	"io"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestResourceCountsAndRetirement(t *testing.T) {
	for _, details := range []int64{0, 1} {
		for _, hold := range []bool{true, false} {
			r := newRoute(&controlledProxy{})
			s := &session{proxy: r, observer: newObserver("owner", 0, 1, details)}
			var prev []*endpoint
			for i := range 100 {
				e := r.acquire()
				if hold {
					prev = append(prev, e)
				} else {
					e.release()
				}
				r.replace(&controlledProxy{})
				if r.retired.Load() != int64(len(prev)) {
					t.Fatal("retired count", i)
				}
			}
			for _, p := range prev {
				p.release()
			}
			if r.retired.Load() != 0 {
				t.Fatal("stuck retired")
			}
			var b strings.Builder
			s.resources(&b)
			if b.String() != "resources 0 0 0 0 0\n" {
				t.Fatal(b.String())
			}
			r.Close()
		}
	}
}
func TestOldConnectionsCannotVoteAfterNewPersonalRules(t *testing.T) {
	s := &session{observer: newObserver("a", 0, 1, 0)}
	o := s.observer
	for i := range 100 {
		f, done := s.observe(time.Now(), adapter.InboundContext{Network: "tcp"}, "node", "default", "cloud.example", nil)
		o.identify("a", 0, 1, 0)
		f.sent(4)
		f.received(1)
		done(nil)
		if o.flags() != 0 || o.active.Load() != 0 || o.progress.Load() != 0 {
			t.Fatal("old flow voted", i)
		}
	}
}
func TestPinnedRouteDuringChangedClassification(t *testing.T) {
	node, e := outbound("trojan://test@127.0.0.1:8443")
	if e != nil {
		t.Fatal(e)
	}
	s, e := profile(0, node, nil)
	if e != nil {
		t.Fatal(e)
	}
	defer s.Close()
	o := newObserver("before", 0, 1, 0)
	s.observer = o
	var done atomic.Int32
	for i := range 100 {
		started := make(chan struct{})
		ready := make(chan struct{})
		host := fmt.Sprintf("trial%d.foo.example", i)
		ip, err := s.fake.Create(host, false)
		if err != nil {
			t.Fatal(err)
		}
		s.policy.mode.Store(0)
		o.identify("before", 0, 1, 0)
		s.policy.classify = newAddressCache(func(context.Context, string) (addressAnswer, error) {
			close(started)
			<-ready
			return addressAnswer{[]netip.Addr{netip.MustParseAddr("223.5.5.5")}, time.Minute}, nil
		})
		var wg sync.WaitGroup
		wg.Go(func() {
			k, _, f, finish := s.selectObserved(M.Socksaddr{}, M.SocksaddrFrom(ip, 443), "tcp", func(error) { done.Add(1) })
			if k == nil || k == s.direct || f.owner.operation != "after" || f.path != "node" {
				t.Errorf("wrong owner %v", f)
			}
			finish(nil)
		})
		select {
		case <-started:
		case <-time.After(time.Second):
			t.Fatal("did not classify")
		}
		o.guard.Lock()
		s.policy.mode.Store(1)
		o.identifyLocked("after", 1, 1, 0)
		o.guard.Unlock()
		close(ready)
		wg.Wait()
		if o.active.Load() != 0 || done.Load() != int32(i+1) || s.proxy.active.refs.Load() != 1 {
			t.Fatal("leak", i)
		}
	}
}
func TestQueryBindingWithoutSecondCommit(t *testing.T) {
	cfg, e := profile(2, nil, nil)
	if e != nil {
		t.Fatal(e)
	}
	defer cfg.Close()
	cfg.observer = newObserver("first", 2, 1, 0)
	queue := make(chan request, 4)
	reader, writer := io.Pipe()
	buf := bufio.NewReader(reader)
	done := make(chan struct{})
	go func() { defer close(done); controlLoop(queue, cfg.proxy, cfg, "", writer) }()
	defer func() { close(queue); reader.Close(); <-done; writer.Close() }()
	check := func(op, key, want string) {
		t.Helper()
		queue <- request{Op: op, Key: key, Mode: 2}
		got, err := buf.ReadString('\n')
		if err != nil || strings.TrimSpace(got) != want {
			t.Fatal(op, key, want, got)
		}
	}
	prev := "first"
	for i := range 20 {
		key := fmt.Sprint(i)
		check("prepare", key, "candidate "+key+" 0")
		check("binding", key, "binding "+key+" -12")
		check("binding", prev, "binding "+prev+" 0")
		check("commit", key, "applied "+key+" 0")
		check("binding", key, "binding "+key+" 0")
		check("binding", prev, "binding "+prev+" -12")
		check("commit", key, "aborted "+key+" -12")
		check("binding", key, "binding "+key+" 0")
		prev = key
	}
}
