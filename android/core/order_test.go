package main

import (
	"errors"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
)

func TestNoProgressAfterTerminal(t *testing.T) {
	o := newObserver("current", 0, 1, 17)
	s := &session{observer: o}
	meta := adapter.InboundContext{Network: "tcp"}
	for i := range 1000 {
		f, finish := s.observe(time.Now(), meta, "node", "default", "www.example.org", nil)
		f.sent(10)
		finish(errors.New("connection refused"))
		// A late completion from the reverse copy must not reopen a final row.
		f.received(1)
		if a, b := <-o.queue, <-o.queue; a.state != "open" || b.state != "error" || len(o.queue) != 0 || o.progress.Load() != 0 || o.flags()&1 != 0 {
			t.Fatal("late callback changed a completed flow or health", i, len(o.queue), o.flags(), o.progress.Load())
		}
	}
}

func TestTerminalAndFirstByteOrder(t *testing.T) {
	o := newObserver("current", 0, 1, 17)
	s := &session{observer: o}
	meta := adapter.InboundContext{Network: "tcp"}
	for i := range 5000 {
		f, finish := s.observe(time.Now(), meta, "node", "default", "www.example.org", nil)
		f.sent(10)
		done := make(chan bool)
		go func() { f.received(11); done <- true }()
		finish(nil)
		<-done
		if a := <-o.queue; a.state != "open" {
			t.Fatal("expected start", a.state)
		}
		b := <-o.queue
		if b.state == "first" {
			if len(o.queue) == 0 {
				t.Fatal("lost terminal")
			}
			b = <-o.queue
		}
		if len(o.queue) != 0 || b.state != "ended" && b.state != "received" || b.down != 0 && b.first < 1 {
			t.Fatal("out of order or incomplete", i, b.state, b.first, b.down)
		}
	}
	t.Log("5000 concurrent finishes, no terminal replaced")
}
