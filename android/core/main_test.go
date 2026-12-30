package main

import (
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strconv"
	"syscall"
	"testing"
)

func TestConfigBoundary(t *testing.T) {
	for _, raw := range []string{`{"type":"direct","server":"a","port":1}`, `{"type":"http","server":"a","port":0}`, "trojan://test@node.invalid:443\ntrojan://test@node.invalid:44"} {
		if _, err := outbound(raw); err == nil {
			t.Fatal("invalid outbound accepted")
		}
	}
	node, err := outbound(`{"type":"trojan","name":"DIRECT","password":"test","server":"node.invalid","port":443,"dialer-proxy":"DIRECT","skip-cert-verify":true,"client-key":"/invalid","external-controller":"0.0.0.0:9999"}`)
	if err != nil || node["tag"] != "RainNode" {
		t.Fatal(err)
	}
	for _, key := range []string{"dialer-proxy", "skip-cert-verify", "client-key", "external-controller"} {
		if _, ok := node[key]; ok {
			t.Fatal(key)
		}
	}
	if inspect("trojan://test@node.invalid:443#One") != 0 {
		t.Fatal("share link")
	}
}

func TestModes(t *testing.T) {

	for mode := 0; mode < 3; mode++ {
		node, e := outbound("trojan://test@node.invalid:443#One")
		if e != nil {
			t.Fatal(e)
		}
		cfg, e := profile(mode, node, []string{"192.168.0.1", "bad"})
		if e != nil {
			t.Fatal(e)
		}
		want := "RainNode"
		if mode == 2 {
			want = "DIRECT"
		}
		if cfg.path(want) == nil || cfg.policy.Adapter() != want {
			t.Fatal(mode)
		}
		defer cfg.Close()
		if len(cfg.direct.Inbound().Inbounds()) != 0 {
			t.Fatal("unsafe inbound")
		}
		if !cfg.fake.Store().Contains(netip.MustParseAddr("198.18.0.3")) || !cfg.fake.Store().Contains(netip.MustParseAddr("fdfe:dcba:9877::3")) {
			t.Fatal("missing A or AAAA pool")
		}
	}
}

// The HTTP proxy terminates requests on loopback. No outside DNS or routing.
func TestLoopbackProxy(t *testing.T) {
	for _, status := range []int{204, 302, 403, 500} {
		t.Run(strconv.Itoa(status), func(t *testing.T) { testHTTPStatus(t, status) })
	}
}

func testHTTPStatus(t *testing.T, status int) {

	received := make(chan bool, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "CONNECT" || r.Host != "only-for-test.invalid:80" {
			w.WriteHeader(403)
			return
		}
		conn, rw, e := w.(http.Hijacker).Hijack()
		if e != nil {
			return
		}
		defer conn.Close()
		fmt.Fprint(conn, "HTTP/1.1 200 Connection Established\r\n\r\n")
		req, e := http.ReadRequest(rw.Reader)
		received <- e == nil && req.Host == "only-for-test.invalid" && req.Method == "HEAD"
		fmt.Fprintf(conn, "HTTP/1.1 %d %s\r\nConnection: close\r\n\r\n", status, http.StatusText(status))
	}))
	defer srv.Close()
	_, port, _ := net.SplitHostPort(srv.Listener.Addr().String())
	p, _ := strconv.Atoi(port)
	node, e := outbound(fmt.Sprintf(`{"type":"http","server":"127.0.0.1","port":%d}`, p))
	if e != nil {
		t.Fatal(e)
	}
	cfg, e := profile(1, node, nil)
	if e != nil {
		t.Fatal(e)
	}
	defer cfg.Close()
	code := check204(cfg.path("RainNode"), "http://only-for-test.invalid/")
	if (status == 204 && code <= 0) || (status != 204 && code != -9) {
		t.Fatal("unexpected probe result", code)
	}
	select {
	case ok := <-received:
		if !ok {
			t.Fatal("wrong target")
		}
	default:
		t.Fatal("no request received")
	}
}

func TestFailureCodes(t *testing.T) {
	for code, msg := range map[int]string{-10: "REALITY authentication failed", -3: "i/o timeout", -5: "x509: certificate has expired", -6: "connection refused", -7: "EOF", -11: "remote error: tls: handshake failure"} {
		if failureCode(fmt.Errorf("node.invalid:443 connect error: %s", msg)) != code {
			t.Fatal(code)
		}
	}
	for code, err := range map[int]error{-1: invalid, -3: syscall.ETIMEDOUT, -4: &net.DNSError{}, -5: x509.UnknownAuthorityError{}, -6: syscall.ECONNREFUSED, -7: io.EOF, -8: syscall.ENETUNREACH} {
		if failureCode(fmt.Errorf("wrapped: %w", err)) != code {
			t.Fatal(code)
		}
	}
}
