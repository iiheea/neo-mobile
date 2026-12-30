package main

import (
	"context"
	"crypto/x509"
	"encoding/csv"
	"fmt"
	"github.com/sagernet/sing-box/adapter"
	M "github.com/sagernet/sing/common/metadata"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// Run the real control loop and relay through two independent HTTP loopback
// proxies. Inject only health events, manual consent, and probe outcomes.
// No user configuration, system radio, physical region or DHCP is involved.
type faultReport struct {
	applied, rejected, checks int
	original, current         int
	retained, unchanged       bool
	elapsed                   int64
}

// The loopback server explicitly replies "Connection: close". net/http can
// return the response before its read loop finishes Close. Wait for that
// Close to return, without closing an application connection on its behalf.
type observedDiagnosticClose struct {
	net.Conn
	closed chan<- struct{}
}

func (c observedDiagnosticClose) Close() error {
	err := c.Conn.Close()
	select {
	case c.closed <- struct{}{}:
	default:
	}
	return err
}

type lineWriter chan string

func (l lineWriter) Write(b []byte) (int, error) {
	l <- strings.TrimSpace(string(b))
	return len(b), nil
}
func exerciseSignals(t *testing.T, signals string) faultReport {
	t.Helper()
	var result faultReport
	var verifyCount atomic.Int32
	var expectedCode atomic.Int32
	expectedCode.Store(-3)
	first := localProxy(t, 1)
	alternate := localProxy(t, 2)
	untouched := localProxy(t, 3)
	defer alternate.Close()
	defer untouched.Close()
	s := &session{proxy: newRoute(first), policy: &routingPolicy{table: index()}, observer: newObserver("user", 0, 1, 0)}
	defer s.proxy.Close()
	o := s.observer
	target := M.ParseSocksaddr("fixture.invalid:80")
	connect := func(d dialer) net.Conn {
		c, err := d.DialContext(context.Background(), target)
		if err != nil {
			t.Fatal(err)
		}
		c.SetDeadline(time.Now().Add(6 * time.Second))
		return c
	}
	check := func(c net.Conn, tag byte) bool {
		b := [1]byte{}
		if _, err := c.Write([]byte{7}); err != nil {
			return false
		}
		_, err := io.ReadFull(c, b[:])
		return err == nil && b[0] == tag
	}
	read := func(d dialer) int {
		client := newProbe(d, x509.NewCertPool())
		dial := client.transport.DialContext
		closed := make(chan struct{}, 1)
		client.transport.DialContext = func(ctx context.Context, network, address string) (net.Conn, error) {
			c, err := dial(ctx, network, address)
			if err != nil {
				return nil, err
			}
			return observedDiagnosticClose{c, closed}, nil
		}
		result := checkSite(context.Background(), client.transport, "http://fixture.invalid/")
		client.transport.CloseIdleConnections()
		if result.code >= 200 {
			select {
			case <-closed:
			case <-time.After(250 * time.Millisecond):
				t.Fatal("diagnostic socket was not released")
			}
		}
		return result.code
	}
	live, local := connect(s.proxy), connect(untouched)
	defer live.Close()
	defer local.Close()
	if !check(live, 1) || !check(local, 3) {
		t.Fatal("initial marker")
	}
	result.original = read(s.proxy)
	checks := routeChecks{
		current: func(v review, ctx context.Context, o *observer, r *route) review {
			return v.run(ctx, o, 0, func(context.Context) timing {
				verifyCount.Add(1)
				switch expectedCode.Load() {
				case 100:
					return timing{exchange: 100, primary: -3, alternate: 100}
				case -10:
					return timing{exchange: -10, primary: -10}
				case -9:
					return timing{exchange: -9, primary: -9, alternate: -9}
				}
				return timing{exchange: -3, primary: -3, alternate: -7}
			})
		},
		next: func(ctx context.Context, req request, reuse string) candidate {
			c := candidate{mode: req.Mode, key: req.Key, backup: req.Backup, ms: -3}
			if strings.HasPrefix(req.Key, "failed") {
				return c
			}
			if reuse != "" || read(alternate) != 202 {
				return c
			}
			c.ms = 1
			c.proxy = alternate
			return c
		},
	}
	queue := make(chan request, 16)
	out := make(lineWriter, 16)
	closed := make(chan struct{})
	go func() { defer close(closed); checks.control(queue, s.proxy, s, "original", out) }()
	defer func() { close(queue); <-closed }()
	command := func(req request, expect string) int {
		t.Helper()
		queue <- req
		select {
		case line := <-out:
			v := strings.Fields(line)
			if len(v) < 3 || v[0] != expect || v[1] != req.Key {
				t.Fatalf("%s got %s, want %s", signals, line, expect)
			}
			code, err := strconv.Atoi(v[2])
			if err != nil {
				t.Fatal(err)
			}
			return code
		case <-time.After(4 * time.Second):
			t.Fatal("no reply", signals, expect)
		}
		return 100000
	}
	business := func(host string, ok bool) {
		f, done := s.observe(time.Now(), adapter.InboundContext{Network: "tcp"}, "node", "protected", host, nil)
		f.sent(10)
		if ok {
			f.received(10)
			done(nil)
		} else {
			done(context.DeadlineExceeded)
		}
	}
	start := time.Now()
	authorized := true
	faults := 0
	lastSubmitted := ""
	for i, event := range strings.Fields(signals) {
		switch event {
		case "V", "A":
			business("files.example.net", true)
		case "X": // one failed service cannot count as independent services
			business("only.example.net", false)
		case "D":
			for _, host := range []string{"foo.example.net", "bar.example.net", "sample.example.org"} {
				business(host, false)
			}
		case "E", "I", "P": // stale measurements, preference and UI are Android responsibilities
		case "F", "C", "T":
			faults++
			if event == "F" && faults%2 == 1 {
				continue
			}
			switch event {
			case "C":
				expectedCode.Store(-10)
			case "T":
				expectedCode.Store(100)
			}
			code := command(request{Op: "review", Key: "review"}, "review")
			if event == "C" && code != inconclusive || event == "T" && code != 0 {
				t.Fatal("wrong diagnostic", code)
			}
			if event == "F" && o.flags()&8 == 0 && code == multipleFailures {
				t.Fatal("diagnostic counted as business")
			}
		case "G", "O", "J", "L", "K", "U", "N", "Y", "M", "R", "Q", "W":
			// Revoke the authorization the Android side would withhold. A late
			// preparation must be rejected even if it has a matching old key.
			authorized = false
			queue <- request{Op: "cancel-review", Key: "review"}
			if event == "W" || event == "O" || event == "G" {
				o.identify("new-link", 0, 2, 0)
			}
			if event == "M" {
				o.identify("manual", 0, 1, 0)
			}
		case "Z":
			for n := range 2 {
				key := fmt.Sprintf("failed%d", n)
				code := command(request{Op: "prepare", Mode: 0, Key: key, Backup: "review"}, "candidate")
				if code >= 0 {
					t.Fatal("bad candidate accepted")
				}
				result.rejected++
				command(request{Op: "commit", Key: key}, "aborted")
			}
		case "B", "H":
			if lastSubmitted != "" {
				// An earlier one-shot approval is not a standing permission.
				command(request{Op: "commit", Key: lastSubmitted}, "aborted")
				result.rejected++
				continue
			}
			key := fmt.Sprint("chosen", i)
			permission := "review"
			if !authorized {
				permission = "withdrawn"
			}
			code := command(request{Op: "prepare", Mode: 0, Key: key, Backup: permission}, "candidate")
			if code < 0 {
				result.rejected++
				if command(request{Op: "commit", Key: key}, "aborted") != incomplete {
					t.Fatal("unauthorized")
				}
				continue
			}
			if !authorized {
				t.Fatal("switched without permission")
			}
			if event == "H" {
				if command(request{Op: "binding", Key: key}, "binding") != incomplete {
					t.Fatal("unconfirmed")
				}
				queue <- request{Op: "cancel-prepare", Key: key}
				continue
			}
			if command(request{Op: "commit", Key: key}, "applied") <= 0 {
				t.Fatal("missing confirmation")
			}
			if command(request{Op: "binding", Key: key}, "binding") != 0 {
				t.Fatal("wrong owner")
			}
			result.applied++
			lastSubmitted = key
		default:
			t.Fatal("unknown event", event)
		}
	}
	result.checks = int(verifyCount.Load())
	result.current = read(s.proxy)
	result.elapsed = time.Since(start).Milliseconds()
	result.retained = check(live, 1)
	result.unchanged = check(local, 3)
	if !result.retained || !result.unchanged || result.original != 201 || result.current != 201+result.applied || result.applied > 1 {
		t.Fatal(signals, result)
	}
	if s.policy.Match(&flowTarget{Host: "www.google.com", Fake: true}) != "RainNode" {
		t.Fatal("protected path changed")
	}
	live.Close()
	if s.proxy.retired.Load() != 0 || o.active.Load() != 0 {
		t.Fatal("pending refs")
	}
	return result
}
func TestManualSwitchAndVetoOnLoopback(t *testing.T) {
	for i := range 30 {
		t.Run(strconv.Itoa(i), func(t *testing.T) {
			r := exerciseSignals(t, "D F F B")
			if r.applied != 1 || r.checks != 2 {
				t.Fatal(i, r)
			}
			for _, condition := range []string{"D F F A B", "D F F W B", "D F F Z", "F F B", "X X X", "U D F F B"} {
				if stopped := exerciseSignals(t, condition); stopped.applied != 0 {
					t.Fatal(i, condition)
				}
			}
		})
	}
	t.Log("30 authorized control handoffs, 180 veto sequences, 60 failed candidates, original and independent loopback streams intact")
}
func TestOriginalFaultScenarios(t *testing.T) {
	data := os.Getenv("RAIN_FAULT_CASES")
	if data == "" {
		t.Skip("set RAIN_FAULT_CASES for the product review")
	}
	f, err := os.Open(data)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	rows, err := csv.NewReader(f).ReadAll()
	if err != nil || len(rows) != 37 {
		t.Fatal(len(rows), err)
	}
	var output io.Writer = io.Discard
	if file := os.Getenv("RAIN_FAULT_OUT"); file != "" {
		w, err := os.Create(file)
		if err != nil {
			t.Fatal(err)
		}
		defer w.Close()
		output = w
	}
	csvout := csv.NewWriter(output)
	defer csvout.Flush()
	csvout.Write([]string{"编号", "场景", "输入", "预期切换次数", "内核确认", "拒绝候选或重复提交", "实际复核次数", "原代理HTTP", "最终代理HTTP", "旧流继续", "独立流继续", "范围"})
	for _, row := range rows[1:] {
		expected, err := strconv.Atoi(row[7])
		if err != nil {
			t.Fatal(err)
		}
		r := exerciseSignals(t, row[5])
		if r.applied != expected {
			t.Fatal(row[0], r.applied, expected)
		}
		csvout.Write([]string{row[0], row[2], row[5], row[7], strconv.Itoa(r.applied), strconv.Itoa(r.rejected), strconv.Itoa(r.checks), strconv.Itoa(r.original), strconv.Itoa(r.current), fmt.Sprint(r.retained), fmt.Sprint(r.unchanged), "电脑受控内核。注入业务及授权信号和复核结果，未验证手机交互、真实故障恢复时延及自动备用。"})
	}
}
