package main

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	M "github.com/sagernet/sing/common/metadata"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// Real control and data paths, using local HTTP proxy fixtures. Only the
// two production 204 checks may leave loopback, only in an opt-in test.
// All test application requests terminate at our own TLS server.
type recoveryGateway struct {
	raw                        string
	status                     atomic.Int32
	checks, accepted, rejected atomic.Int32
}

func newRecoveryGateway(t *testing.T, app, echo string, allowed bool) *recoveryGateway {
	t.Helper()
	g := &recoveryGateway{}
	src := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "CONNECT" {
			w.WriteHeader(400)
			return
		}
		peer := ""
		public := false
		switch r.Host {
		case "www.gstatic.com:443", "cp.cloudflare.com:443":
			g.checks.Add(1)
			public = true
			peer = r.Host
		case "live.rain.test:443":
			peer = echo
		case "a.files.test:443", "b.files.test:443", "meeting.voice.test:443":
			peer = app
		default:
			t.Errorf("unexpected target %q", r.Host)
			w.WriteHeader(400)
			return
		}
		if code := int(g.status.Load()); code != 0 {
			if !public {
				g.rejected.Add(1)
			}
			w.WriteHeader(code)
			return
		}
		if public && !allowed {
			t.Error("unexpected public check")
			w.WriteHeader(403)
			return
		}
		dst, err := net.DialTimeout("tcp", peer, 4*time.Second)
		if err != nil {
			w.WriteHeader(502)
			return
		}
		defer dst.Close()
		if !public {
			g.accepted.Add(1)
		}
		c, _, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		defer c.Close()
		deadline := time.Now().Add(50 * time.Second)
		c.SetDeadline(deadline)
		dst.SetDeadline(deadline)
		if _, err = io.WriteString(c, "HTTP/1.1 200 Connection Established\r\n\r\n"); err != nil {
			return
		}
		go func() { io.Copy(dst, c); dst.(*net.TCPConn).CloseWrite() }()
		io.Copy(c, dst)
	}))
	t.Cleanup(src.Close)
	_, port, err := net.SplitHostPort(src.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	g.raw = fmt.Sprintf(`{"type":"http","server":"127.0.0.1","port":%s}`, port)
	return g
}

func recoveryRequest(t *testing.T, s *session, origin *httptest.Server, host string) (int, int) {
	t.Helper()
	address, err := s.fake.Create(host, false)
	if err != nil {
		t.Fatal(err)
	}
	client, peer := net.Pipe()
	client.SetDeadline(time.Now().Add(5 * time.Second))
	done := make(chan error, 1)
	go s.NewConnectionEx(context.Background(), peer, M.ParseSocksaddr("172.19.0.1:41003"), M.SocksaddrFrom(address, 443), func(err error) { done <- err })
	config := origin.Client().Transport.(*http.Transport).TLSClientConfig.Clone()
	config.ServerName = "127.0.0.1"
	c := tls.Client(client, config)
	code := 0
	if c.Handshake() == nil {
		if _, err := fmt.Fprintf(c, "GET / HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", host); err != nil {
			t.Fatal(err)
		}
		response, err := http.ReadResponse(bufio.NewReader(c), nil)
		if err != nil {
			t.Fatal(err)
		}
		body, err := io.ReadAll(response.Body)
		response.Body.Close()
		if err != nil || string(body) != "task-finished" {
			t.Fatal("incomplete local app", err)
		}
		code = response.StatusCode
	}
	client.Close()
	select {
	case <-done:
	case <-time.After(6 * time.Second):
		t.Fatal("relay was left running")
	}
	var last sample
	for len(s.observer.queue) > 0 {
		last = <-s.observer.queue
	}
	if last.event == nil || last.event.host != host || last.event.path != "node" || last.state == "first" || last.state == "open" {
		t.Fatal("missing or inaccurate event", last)
	}
	return code, last.code
}

func recoverOnce(t *testing.T, scenario string, round int) {
	t.Helper()
	var appCount atomic.Int32
	origin := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		appCount.Add(1)
		w.Header().Set("Connection", "close")
		w.WriteHeader(200)
		io.WriteString(w, "task-finished")
	}))
	defer origin.Close()
	echoPort := serveChangeEcho(t, 1, 0)
	echo := fmt.Sprintf("127.0.0.1:%d", echoPort)
	app := origin.Listener.Addr().String()
	old := newRecoveryGateway(t, app, echo, false)
	good := newRecoveryGateway(t, app, echo, true)
	bad := newRecoveryGateway(t, app, echo, false)
	bad.status.Store(502)
	bad2 := newRecoveryGateway(t, app, echo, false)
	bad2.status.Store(403)
	node, err := outbound(old.raw)
	if err != nil {
		t.Fatal(err)
	}
	s, err := profile(1, node, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	s.observer = newObserver("original", 1, 1, 123)
	queue := make(chan request, 16)
	out := make(lineWriter, 16)
	end := make(chan struct{})
	go func() { defer close(end); controlLoop(queue, s.proxy, s, old.raw, out) }()
	defer func() { close(queue); <-end }()
	send := func(req request, op string) (int, []string) {
		t.Helper()
		queue <- req
		select {
		case row := <-out:
			a := strings.Fields(row)
			if len(a) < 3 || a[0] != op || a[1] != req.Key {
				t.Fatalf("unexpected ack %q want %s %s", row, op, req.Key)
			}
			n, err := strconv.Atoi(a[2])
			if err != nil {
				t.Fatal(err)
			}
			return n, a[3:]
		case <-time.After(30 * time.Second):
			t.Fatal("missing reply", req.Op)
		}
		return 0, nil
	}
	oldStream, err := s.proxy.DialContext(context.Background(), M.ParseSocksaddr("live.rain.test:443"))
	if err != nil {
		t.Fatal(err)
	}
	defer oldStream.Close()
	directStream, err := s.direct.DialContext(context.Background(), M.ParseSocksaddr(echo))
	if err != nil {
		t.Fatal(err)
	}
	defer directStream.Close()
	testLive := func() {
		t.Helper()
		if err := changeEcho(oldStream, 1); err != nil {
			t.Fatal("old flow", err)
		}
		if err := changeEcho(directStream, 1); err != nil {
			t.Fatal("direct", err)
		}
	}
	testLive()
	hosts := []string{"a.files.test", "b.files.test", "meeting.voice.test"}
	if status, _ := recoveryRequest(t, s, origin, hosts[0]); status != 200 {
		t.Fatal("baseline", status)
	}
	old.status.Store(502)
	started := time.Now()
	for i, host := range hosts {
		code, reason := recoveryRequest(t, s, origin, host)
		if code != 0 || reason != -16 {
			t.Fatal("proxy rejection", code, reason)
		}
		if (s.observer.flags()&8 != 0) != (i == 2) {
			t.Fatal("fault threshold", i)
		}
	}
	if old.rejected.Load() != 3 || old.checks.Load() != 0 || appCount.Load() != 1 {
		t.Fatal("unrequested probe")
	}
	trigger := time.Now()
	checked, detail := send(request{Key: "review", Op: "review"}, "review")
	rechecked := time.Now()
	if checked != multipleFailures || len(detail) != 6 || old.checks.Load() != 4 {
		t.Fatal("original not rechecked", checked, detail, old.checks.Load())
	}
	for _, i := range []int{0, 1, 3, 4} {
		if detail[i] != "-16" {
			t.Fatal("wrong reason", detail)
		}
	}
	testLive()
	paths := []*recoveryGateway{good}
	switch scenario {
	case "second":
		paths = []*recoveryGateway{bad, good}
	case "failed":
		paths = []*recoveryGateway{bad, bad2}
	case "restored":
		old.status.Store(0)
		if status, _ := recoveryRequest(t, s, origin, hosts[2]); status != 200 {
			t.Fatal("restored", status)
		}
	case "revoked":
		queue <- request{Key: "review", Op: "cancel-review"}
	}
	results := ""
	selected := "original"
	waited := int64(0)
	applied := int64(0)
	for n, candidate := range paths {
		key := fmt.Sprintf("new%d", n+1)
		before := time.Now()
		result, phases := send(request{Op: "prepare", Key: key, Backup: "review", Mode: 1, Nodes: []string{candidate.raw}}, "candidate")
		waited += time.Since(before).Microseconds()
		if result > 0 {
			if len(phases) != 7 {
				t.Fatal("missing timings", phases)
			}
			t.Logf("verified=%s number=%d candidate=%d exchange=%d winner=%s primary=%s alternate=%s totalMs=%s staggerMs=%s dialMs=%s tlsMs=%s", scenario, round, n+1, result, phases[0], phases[1], phases[2], phases[3], phases[4], phases[5], phases[6])
		}
		results += fmt.Sprintf("%d,", result)
		if scenario == "restored" || scenario == "revoked" {
			if result != incomplete || good.checks.Load() != 0 {
				t.Fatal("checked stale candidate", result)
			}
		} else if candidate != good {
			if result >= 0 || candidate.checks.Load() != 2 {
				t.Fatal("candidate did not fail", result)
			}
		} else if result <= 0 || good.checks.Load() == 0 {
			t.Fatalf("public HTTPS check failed scenario=%s trial=%d code=%d sinceStartMs=%d", scenario, round, result, time.Since(started).Milliseconds())
		}
		if result < 0 {
			continue
		}
		before = time.Now()
		if confirm, _ := send(request{Op: "commit", Key: key}, "applied"); confirm != result {
			t.Fatalf("bad commit %d", confirm)
		}
		applied = time.Since(before).Microseconds()
		selected = key
		break
	}
	confirmed := time.Now()
	stillFailed := scenario == "failed" || scenario == "revoked"
	code, reason := recoveryRequest(t, s, origin, hosts[1])
	finished := time.Now()
	recovered := finished.Sub(trigger).Milliseconds()
	interruption := finished.Sub(started).Milliseconds()
	wantCount := int32(2)
	if scenario == "restored" {
		wantCount = 3
	}
	if stillFailed {
		if code != 0 || reason != -16 || old.rejected.Load() != 4 {
			t.Fatal("unexpected new path", code, reason)
		}
		wantCount = 1
		recovered = -1
		interruption = -1
	} else if code != 200 {
		t.Fatal("new application request", code)
	}
	if res, _ := send(request{Op: "binding", Key: selected}, "binding"); res != 0 {
		t.Fatal("binding changed")
	}
	testLive()
	wantSwitch := scenario == "first" || scenario == "second"
	if (selected != "original") != wantSwitch || (good.accepted.Load() == 1) != wantSwitch || (s.observer.flags()&8 != 0) != stillFailed {
		t.Fatal("wrong owner", scenario, selected)
	}
	if appCount.Load() != wantCount {
		t.Fatal("duplicated business", appCount.Load())
	}
	t.Logf("case=%s trial=%d failedFlows=3 reviewChecks=%d raw=%s probes=%s owner=%s oldFlow=1 direct=1 app=%d code=%d candidateChecks=%d failedCandidateChecks=%d businessCount=%d triggerMs=%d reviewMs=%d preflightUs=%d ackUs=%d newTaskUs=%d recoveryMs=%d overallMs=%d", scenario, round, old.checks.Load(), strings.Join(detail, ","), results, selected, code, reason, good.checks.Load(), bad.checks.Load()+bad2.checks.Load(), appCount.Load(), trigger.Sub(started).Milliseconds(), rechecked.Sub(trigger).Milliseconds(), waited, applied, finished.Sub(confirmed).Microseconds(), recovered, interruption)
}

func TestActualManualRecovery(t *testing.T) {
	mode := os.Getenv("RAIN_RECOVERY_STUDY")
	if mode != "smoke" && mode != "full" {
		t.Skip("opt in to live 204 checks with RAIN_RECOVERY_STUDY=smoke or full")
	}
	saved := roots
	var err error
	roots, err = x509.SystemCertPool()
	defer func() { roots = saved }()
	if err != nil {
		t.Fatal(err)
	}
	for _, item := range []struct {
		name   string
		rounds int
	}{{"first", 30}, {"second", 10}, {"failed", 10}, {"restored", 20}, {"revoked", 10}} {
		n := item.rounds
		if mode == "smoke" {
			n = 1
		}
		for i := 1; i <= n; i++ {
			if !t.Run(fmt.Sprintf("%s/%d", item.name, i), func(t *testing.T) { recoverOnce(t, item.name, i) }) {
				return
			}
		}
	}
}
