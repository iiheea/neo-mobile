package main

import (
	"context"
	"errors"
	"io"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
)

func TestObservationBoundedAndScoped(t *testing.T) {
	o := newObserver("a", 0, 1, 0)
	s := &session{observer: o}
	meta := adapter.InboundContext{Network: "tcp", Destination: M.ParseSocksaddr("192.0.2.1:443")}
	start := time.Now()
	f, done := s.observe(start, meta, "node", "default", "invalid?secret=1", nil)
	f.sent(60)
	f.received(20)
	done(io.ErrClosedPipe)
	done(errors.New("repeat"))
	if o.active.Load() != 0 || len(o.queue) != 0 || o.flags() != 1 {
		t.Fatal("default persisted or count wrong")
	}
	o.details.Store(1)
	f, done = s.observe(start, meta, "node", "default", "example.org", nil)
	f.sent(100)
	f.received(101)
	f.received(203)
	done(nil)
	if len(o.queue) != 3 {
		t.Fatal(len(o.queue))
	}
	for _, state := range []string{"open", "first", "received"} {
		q := <-o.queue
		if q.state != state || q.code != 0 {
			t.Fatal(state, q)
		}
		if state == "received" && (q.down != 304 || q.up != 100 || q.first < 1) {
			t.Fatal(q)
		}
	}
	f, done = s.observe(start, meta, "node", "default", "a.example.org", nil)
	<-o.queue
	o.identify("b", 1, 1, 0)
	f.received(5)
	if o.flags() != 0 {
		t.Fatal("stale success")
	}
	o.details.Store(2)
	done(nil)
	if len(o.queue) != 1 {
		t.Fatal("late close leaked")
	}
	<-o.queue
	for range 10000 {
		_, finish := s.observe(start, meta, "node", "default", "a.example.org", nil)
		finish(errors.New("connection refused"))
	}
	if len(o.queue) != cap(o.queue) || len(o.urgent) != cap(o.urgent) || o.overflow.Load() != 20000-512-256 {
		t.Fatal("unbounded or missing", len(o.queue), len(o.urgent), o.overflow.Load())
	}
	if validHost("bad?token=SECRET") != "-" || validHost("https://u:p@host") != "-" || validHost("ex.ample.org.") != "ex.ample.org" {
		t.Fatal("host filter")
	}
}
func TestObservedRealRouter(t *testing.T) {
	cfg, e := profile(2, nil, nil)
	if e != nil {
		t.Fatal(e)
	}
	defer cfg.Close()
	o := newObserver("a", 2, 1, 2)
	cfg.observer = o
	server, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	defer server.Close()
	go func() {
		c, err := server.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		io.CopyN(c, c, 4096)
	}()
	c, peer := net.Pipe()
	defer c.Close()
	c.SetDeadline(time.Now().Add(5 * time.Second))
	term := make(chan error, 1)
	go cfg.NewConnectionEx(context.Background(), peer, M.ParseSocksaddr("172.19.0.1:32000"), M.ParseSocksaddr(server.Addr().String()), func(e error) { term <- e })
	go c.Write(make([]byte, 4096))
	if _, e = io.CopyN(io.Discard, c, 4096); e != nil {
		t.Fatal(e)
	}
	c.Close()
	select {
	case <-term:
	case <-time.After(5 * time.Second):
		t.Fatal("timeout")
	}
	if o.active.Load() != 0 || len(o.queue) != 3 {
		t.Fatal("incomplete", o.active.Load(), len(o.queue))
	}
	<-o.queue
	first := <-o.queue
	last := <-o.queue
	if first.down == 0 || last.up != 4096 || last.down != 4096 || last.event.host != "127.0.0.1" || last.first < 1 {
		t.Fatal(first, last)
	}
	if strings.Contains(last.state, "success") {
		t.Fatal("not a business confirmation")
	}
	t.Logf("up=%d down=%d first=%d ms, final=%s", last.up, last.down, last.first, last.state)
}
func TestIndependentServicesAndProtocolSeparation(t *testing.T) {
	var h healthWindow
	now := time.Now()
	for range 20 {
		h.reset()
		for _, host := range []string{"a.example.com", "cdn.example.com", "b.example.com"} {
			h.fail(now, host)
		}
		if h.failing(now) {
			t.Fatal("same service")
		}
		h.fail(now, "example.net")
		if !h.failing(now) || h.failing(now.Add(21*time.Second)) {
			t.Fatal("window")
		}
		h.reset()
		if h.failing(now) {
			t.Fatal("recovered")
		}
		o := newObserver("a", 0, 1, 0)
		s := &session{observer: o}
		f, done := s.observe(now, adapter.InboundContext{Network: "udp"}, "node", "default", "", nil)
		f.sent(30)
		if o.flags() != 2 {
			t.Fatal("one way")
		}
		f.received(30)
		if o.flags() != 6 {
			t.Fatal("two way")
		}
		done(nil)
		if o.flags()&1 != 0 {
			t.Fatal("faked web")
		}
	}
}
