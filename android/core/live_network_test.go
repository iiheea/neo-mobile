package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	D "github.com/miekg/dns"
	M "github.com/sagernet/sing/common/metadata"
)

// Simulate only the Android callback transport. The worker, DNS queries and
// caches, both local resolvers and both TCP peers are real. No public target.
type changeResolver struct {
	conn    *net.UDPConn
	queries atomic.Int32
	answers atomic.Int32
	silent  atomic.Bool
	done    chan struct{}
}

func serveChangeDNS(t *testing.T, id int) *changeResolver {
	t.Helper()
	c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	srv := &changeResolver{conn: c, done: make(chan struct{})}
	go func() {
		defer close(srv.done)
		var pkt [4096]byte
		for {
			n, from, err := c.ReadFromUDP(pkt[:])
			if err != nil {
				return
			}
			q := new(D.Msg)
			if q.Unpack(pkt[:n]) != nil || len(q.Question) != 1 {
				continue
			}
			srv.queries.Add(1)
			if srv.silent.Load() {
				continue
			}
			ans := new(D.Msg).SetReply(q)
			ans.RecursionAvailable = true
			if q.Question[0].Qtype == D.TypeA {
				ans.Answer = []D.RR{&D.A{Hdr: D.RR_Header{Name: q.Question[0].Name, Rrtype: D.TypeA, Class: D.ClassINET, Ttl: 3600}, A: net.IPv4(127, 0, 0, byte(id))}}
			}
			reply, err := ans.Pack()
			if err == nil {
				if _, err = c.WriteToUDP(reply, from); err == nil {
					srv.answers.Add(1)
				}
			}
		}
	}()
	t.Cleanup(func() { c.Close(); <-srv.done })
	return srv
}

func serveChangeEcho(t *testing.T, id, port int) int {
	t.Helper()
	listener, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, byte(id)), Port: port})
	if err != nil {
		t.Fatal(err)
	}
	var peers sync.WaitGroup
	done := make(chan struct{})
	go func() {
		defer close(done)
		for {
			conn, err := listener.AcceptTCP()
			if err != nil {
				return
			}
			peers.Go(func() {
				defer conn.Close()
				data := make([]byte, 4096)
				for {
					if _, err := io.ReadFull(conn, data); err != nil {
						return
					}
					data[0] = byte(id)
					if _, err := conn.Write(data); err != nil {
						return
					}
				}
			})
		}
	}()
	t.Cleanup(func() { listener.Close(); <-done; peers.Wait() })
	return listener.Addr().(*net.TCPAddr).Port
}

func changeEcho(conn net.Conn, id int) error {
	if err := conn.SetDeadline(time.Now().Add(4 * time.Second)); err != nil {
		return err
	}
	var payload [4096]byte
	for i := 1; i < len(payload); i++ {
		payload[i] = byte(i)
	}
	if _, err := conn.Write(payload[:]); err != nil {
		return err
	}
	var buf [4096]byte
	if _, err := io.ReadFull(conn, buf[:]); err != nil {
		return err
	}
	payload[0] = byte(id)
	if buf != payload {
		return fmt.Errorf("echo peer=%d, expected=%d", buf[0], id)
	}
	return nil
}

type changePipe struct {
	tr       *lookupTransport
	servers  [2]*changeResolver
	selected atomic.Int32
	hold     chan request
	bad      atomic.Int32
	wait     sync.WaitGroup
}

func (p *changePipe) Write(line []byte) (int, error) {
	parts := strings.Fields(string(line))
	if len(parts) != 6 || parts[0] != "lookup" {
		p.bad.Add(1)
		return 0, invalid
	}
	i, err := strconv.ParseUint(parts[1], 10, 64)
	gen, err2 := strconv.ParseInt(parts[2], 10, 64)
	raw, err3 := base64.StdEncoding.DecodeString(parts[5])
	host, err4 := base64.StdEncoding.DecodeString(parts[4])
	if err != nil || err2 != nil || err3 != nil || err4 != nil {
		p.bad.Add(1)
		return 0, invalid
	}
	peer := p.servers[p.selected.Load()]
	p.wait.Go(func() {
		req := request{LookupID: i, Generation: gen, Op: "dns-reply"}
		c, e := net.DialUDP("udp4", nil, peer.conn.LocalAddr().(*net.UDPAddr))
		if e != nil {
			p.bad.Add(1)
			p.tr.reply(req)
			return
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(time.Second))
		if _, e = c.Write(raw); e != nil {
			p.bad.Add(1)
			p.tr.reply(req)
			return
		}
		if strings.HasPrefix(string(host), "held-") {
			req.Addresses = []string{"127.0.0.99"}
			p.hold <- req
			return
		}
		var rx [4096]byte
		n, e := c.Read(rx[:])
		if e != nil {
			p.bad.Add(1)
		} else {
			req.Answer = rx[:n]
		}
		p.tr.reply(req)
	})
	return len(line), nil
}

func TestNetworkChangeWithRealResolvers(t *testing.T) {
	if os.Getenv("RAIN_TIMED_STUDY") != "1" {
		t.Skip("set RAIN_TIMED_STUDY=1 for the 84-second loss simulation")
	}
	first, second := serveChangeDNS(t, 1), serveChangeDNS(t, 2)
	port := serveChangeEcho(t, 1, 0)
	serveChangeEcho(t, 2, port)
	p := &changePipe{servers: [2]*changeResolver{first, second}, hold: make(chan request, 2)}
	initial := request{Generation: 1, IPv4: true, AndroidDNS: true}
	p.tr = startSystemDNS(p, initial)
	if systemDNS != nil {
		t.Fatal("requires an independent worker")
	}
	systemDNS = p.tr
	defer func() { p.wait.Wait(); systemDNS = nil }()
	s, err := profile(2, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	s.observer = newObserver("base", 2, 1, 0)
	s.policy.resetNetwork(initial)
	queue := make(chan request, 4)
	r, w := io.Pipe()
	buf := bufio.NewReader(r)
	done := make(chan struct{})
	go func() { defer close(done); controlLoop(queue, s.proxy, s, "", w) }()
	defer func() { close(queue); r.Close(); <-done; w.Close() }()
	update := func(n int64, offline bool, code int) {
		t.Helper()
		queue <- request{Key: "control", Op: "network", Generation: n, Offline: offline, IPv4: !offline}
		out, e := buf.ReadString('\n')
		if e != nil || out != fmt.Sprintf("network control %d %d\n", code, n) {
			t.Fatalf("unexpected network reply: %q err=%v", out, e)
		}
	}
	connect := func(id int) net.Conn {
		t.Helper()
		ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
		defer cancel()
		dst := M.ParseSocksaddrHostPort("fixed.test", uint16(port))
		c, err := s.direct.DialContext(ctx, dst)
		if err != nil {
			t.Fatalf("new TCP peer %d: %v", id, err)
		}
		if err = changeEcho(c, id); err != nil {
			c.Close()
			t.Fatal(err)
		}
		return c
	}
	old := connect(1)
	defer old.Close()
	var chunks atomic.Int32
	stop := make(chan struct{})
	closed := make(chan error, 1)
	go func() {
		timer := time.NewTicker(20 * time.Millisecond)
		defer timer.Stop()
		for {
			select {
			case <-stop:
				closed <- nil
				return
			case <-timer.C:
				if e := changeEcho(old, 1); e != nil {
					closed <- e
					return
				}
				chunks.Add(1)
			}
		}
	}()
	defer func() {
		close(stop)
		if e := <-closed; e != nil {
			t.Error(e)
		}
	}()
	gen := int64(1)
	for _, scenario := range []string{"dns", "switch", "200", "1000", "3000"} {
		pause, _ := strconv.Atoi(scenario)
		for round := 1; round <= 20; round++ {
			atStart := chunks.Load()
			current := p.selected.Load()
			prev := p.servers[current]
			prev.silent.Store(true)
			before := prev.queries.Load()
			next := int32(1) - current
			if pause > 0 {
				next = current
			}
			held := make(chan error, 1)
			go func() {
				q := new(D.Msg).SetQuestion(fmt.Sprintf("held-%d.test.", round), D.TypeA)
				_, err := p.tr.exchange(context.Background(), q)
				held <- err
			}()
			var delayed request
			select {
			case delayed = <-p.hold:
			case <-time.After(time.Second):
				t.Fatal("initial lookup never sent")
			}
			deadline := time.Now().Add(time.Second)
			for prev.queries.Load() == before && time.Now().Before(deadline) {
				time.Sleep(time.Millisecond)
			}
			if prev.queries.Load() != before+1 {
				t.Fatal("missing lookup on old resolver")
			}
			lostAt := time.Now()
			if pause > 0 {
				gen++
				update(gen, true, 0)
				q := new(D.Msg).SetQuestion("offline.test.", D.TypeA)
				if _, err := s.direct.exchange(context.Background(), q, "bootstrap"); err == nil {
					t.Fatal("offline DNS")
				}
				time.Sleep(time.Duration(pause) * time.Millisecond)
				if prev.queries.Load() != before+1 {
					t.Fatal("extra offline lookup")
				}
			}
			fresh := p.servers[next]
			count := fresh.queries.Load()
			fresh.silent.Store(false)
			p.selected.Store(next)
			gen++
			started := time.Now()
			update(gen, false, 0)
			p.tr.reply(delayed)
			if err := <-held; err == nil {
				t.Fatal("late answer applied")
			}
			update(gen-1, true, -12)
			update(gen, false, 0)
			if p.tr.offline.Load() || p.tr.generation.Load() != gen || s.observer.identity.Load().version != gen || s.observer.flags() != 0 {
				t.Fatal("backwards update")
			}
			connect(int(next) + 1).Close()
			elapsed := time.Since(started)
			if elapsed > 5*time.Second {
				t.Fatalf("resume=%v", elapsed)
			}
			if next != current && prev.queries.Load() != before+1 {
				t.Fatal("new query reached old resolver")
			}
			if fresh.queries.Load() <= count {
				t.Fatal("obsolete cached answer")
			}
			if e := p.bad.Load(); e > 0 {
				t.Fatal("bad exchange", e)
			}
			limit := time.Now().Add(time.Second)
			for chunks.Load() <= atStart && time.Now().Before(limit) {
				time.Sleep(time.Millisecond)
			}
			if chunks.Load() <= atStart {
				t.Fatal("old stream did not progress", scenario, round)
			}
			t.Logf("scenario=%s trial=%d epoch=%d prior=%d target=%d freshQueries=%d staleAccepted=0 healthyChunks=%d lostMs=%d newUs=%d", scenario, round, gen, current+1, next+1, fresh.queries.Load()-count, chunks.Load(), started.Sub(lostAt).Milliseconds(), elapsed.Microseconds())
		}
	}
	p.wait.Wait()
	if len(p.tr.slots) != 0 || chunks.Load() < 1000 {
		t.Fatal("DNS slots or old stream", len(p.tr.slots), chunks.Load())
	}
	t.Logf("steady bytes per direction=%d A=%d/%d B=%d/%d", 4096*chunks.Load(), first.answers.Load(), first.queries.Load(), second.answers.Load(), second.queries.Load())
}
