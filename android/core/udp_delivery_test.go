package main

import (
	"context"
	"fmt"
	"github.com/sagernet/sing/common/buf"
	M "github.com/sagernet/sing/common/metadata"
	"net"
	"net/netip"
	"testing"
	"time"
)

type pendingReply struct {
	*loopApp
	release      chan struct{}
	delivered    chan struct{}
	routerClosed chan struct{}
}

func (a *pendingReply) WritePacket(b *buf.Buffer, dst M.Socksaddr) error {
	err := a.loopApp.WritePacket(b, dst)
	close(a.delivered)
	<-a.release
	return err
}
func (a *pendingReply) Close() error {
	select {
	case a.routerClosed <- struct{}{}:
	default:
	}
	return a.loopApp.Close()
}
func TestUDPDeliveredWhileClosing(t *testing.T) {
	s, err := profile(2, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	s.policy.mode.Store(0)
	s.observer = newObserver("if", 0, 1, 90)
	for round := range 20 {
		func() {
			l, e := net.ListenPacket("udp4", "127.0.0.1:0")
			if e != nil {
				t.Fatal(e)
			}
			defer l.Close()
			dst := prepareLoopFamily(t, s, false, false, false, fmt.Sprintf("confirm-%d.loop-rain.example", round), uint16(l.LocalAddr().(*net.UDPAddr).Port), "udp", round)
			base := &loopApp{dst: dst, request: "abc", stop: make(chan struct{}), reply: make(chan loopDatagram, 1)}
			defer base.Close()
			c := &pendingReply{loopApp: base, release: make(chan struct{}), delivered: make(chan struct{}), routerClosed: make(chan struct{}, 2)}
			released := false
			defer func() {
				if !released {
					close(c.release)
				}
			}()
			notifications := make(chan error, 2)
			go s.NewPacketConnectionEx(context.Background(), c, M.SocksaddrFrom(netip.MustParseAddr("172.19.0.1"), 30110), dst, func(e error) { notifications <- e })
			l.SetReadDeadline(time.Now().Add(2 * time.Second))
			b := make([]byte, 8)
			n, client, e := l.ReadFrom(b)
			if e != nil || string(b[:n]) != "abc" {
				t.Fatal(n, e)
			}
			if _, e = l.WriteTo([]byte("response"), client); e != nil {
				t.Fatal(e)
			}
			select {
			case <-c.delivered:
			case <-time.After(2 * time.Second):
				t.Fatal("did not reach client")
			}
			if (<-c.reply).data != "response" {
				t.Fatal("client mismatch")
			}
			// End the upstream reader while the TUN response is still returning.
			base.Close()
			select {
			case <-c.routerClosed:
			case <-time.After(2 * time.Second):
				t.Fatal("holding close while the writer waits")
			}
			premature := len(notifications) > 0
			close(c.release)
			released = true
			select {
			case <-notifications:
			case <-time.After(2 * time.Second):
				t.Fatal("missing close callback")
			}
			var last sample
			for len(s.observer.queue) > 0 {
				last = <-s.observer.queue
			}
			if premature || last.down != 8 || last.state != "received" || s.observer.active.Load() != 0 || len(notifications) != 0 {
				t.Fatalf("terminal before receipt=%v down=%d state=%s", premature, last.down, last.state)
			}
		}()
	}
	t.Log("20 close-during-delivery handoffs settled, final byte counts confirmed")
}
