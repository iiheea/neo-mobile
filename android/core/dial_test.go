package main

import (
	"context"
	"errors"
	M "github.com/sagernet/sing/common/metadata"
	"net"
	"sync/atomic"
	"testing"
	"time"
)

type controlledProxy struct {
	dialer
	dial   func(context.Context) (net.Conn, error)
	closed atomic.Bool
}

func (p *controlledProxy) DialContext(ctx context.Context, _ M.Socksaddr) (net.Conn, error) {
	return p.dial(ctx)
}
func (p *controlledProxy) Close() error { p.closed.Store(true); return nil }
func (p *controlledProxy) Type() string { return "vless" }

type chosenConn struct {
	net.Conn
	closed chan struct{}
}

func (c *chosenConn) Close() error { close(c.closed); return nil }

func TestApplicationDialUsesOneAttemptEvenWhenSlow(t *testing.T) {
	var calls atomic.Int32
	p := &controlledProxy{dial: func(ctx context.Context) (net.Conn, error) {
		calls.Add(1)
		<-ctx.Done()
		return nil, ctx.Err()
	}}
	r := newRoute(p)
	ctx, cancel := context.WithTimeout(context.Background(), 1950*time.Millisecond)
	defer cancel()
	var extra atomic.Bool
	_, err := r.DialContext(context.WithValue(ctx, dialStatsKey{}, &extra), M.Socksaddr{})
	if !errors.Is(err, context.DeadlineExceeded) || calls.Load() != 1 || extra.Load() || r.active.refs.Load() != 1 {
		t.Fatal(err, calls.Load(), extra.Load())
	}
}

func TestStalledDialPinsOneEndpointAndClosesLoser(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()
	var calls atomic.Int32
	var extra atomic.Bool
	slow := &chosenConn{closed: make(chan struct{})}
	winner := &chosenConn{closed: make(chan struct{})}
	p := &controlledProxy{dial: func(ctx context.Context) (net.Conn, error) {
		if calls.Add(1) == 1 {
			<-ctx.Done()
			return slow, nil
		}
		return winner, nil
	}}
	r := newRoute(p)
	old := r.acquire()
	r.replace(&controlledProxy{dial: func(context.Context) (net.Conn, error) { t.Error("changed outbound during setup"); return nil, invalid }})
	c, err := r.connect(context.WithValue(ctx, dialStatsKey{}, &extra), old, M.Socksaddr{}, 10*time.Millisecond)
	if err != nil || calls.Load() != 2 || !extra.Load() {
		t.Fatal(err, calls.Load())
	}
	select {
	case <-slow.closed:
	case <-ctx.Done():
		t.Fatal("late connection leaked")
	}
	if p.closed.Load() {
		t.Fatal("live endpoint retired early")
	}
	c.Close()
	select {
	case <-winner.closed:
	default:
		t.Fatal("winner not released")
	}
	for !p.closed.Load() {
		select {
		case <-ctx.Done():
			t.Fatal("ref leak")
		case <-time.After(time.Millisecond):
		}
	}
}

func TestSlowSetupLimitsAndCancellation(t *testing.T) {
	for _, busy := range []bool{true, false} {
		var calls atomic.Int32
		p := &controlledProxy{dial: func(ctx context.Context) (net.Conn, error) { calls.Add(1); <-ctx.Done(); return nil, ctx.Err() }}
		r := newRoute(p)
		if busy {
			for range cap(r.standby) {
				r.standby <- struct{}{}
			}
		}
		ctx, cancel := context.WithTimeout(context.Background(), 100*time.Millisecond)
		_, err := r.connect(ctx, r.acquire(), M.Socksaddr{}, 10*time.Millisecond)
		cancel()
		want := int32(2)
		if busy {
			want = 1
		}
		if !errors.Is(err, context.DeadlineExceeded) || calls.Load() != want {
			t.Fatal(err, calls.Load())
		}
	}
}

func TestHealthySetupOrExplicitErrorDoesNotDuplicate(t *testing.T) {
	for _, expected := range []error{nil, errors.New("REALITY authentication failed"), invalid} {
		var calls atomic.Int32
		p := &controlledProxy{dial: func(ctx context.Context) (net.Conn, error) {
			calls.Add(1)
			if expected != nil {
				return nil, expected
			}
			return &chosenConn{closed: make(chan struct{})}, nil
		}}
		r := newRoute(p)
		c, err := r.DialContext(context.Background(), M.Socksaddr{})
		if c != nil {
			c.Close()
		}
		if err != expected || calls.Load() != 1 || r.active.refs.Load() != 1 {
			t.Fatal(err, calls.Load(), r.active.refs.Load())
		}
	}
}
