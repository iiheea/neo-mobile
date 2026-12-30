package main

import (
	"crypto/x509"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
)

func TestTargetTLSAndReuse(t *testing.T) {

	var hits atomic.Int32
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodHead || r.Header.Get("Cache-Control") == "" {
			t.Error("expected uncached HEAD")
		}
		if hits.Add(1) == 3 {
			w.WriteHeader(403)
			return
		}
		w.WriteHeader(204)
	}))
	defer srv.Close()
	cfg, err := profile(2, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer cfg.Close()
	direct := cfg.path("DIRECT")
	untrusted := newProbe(direct, x509.NewCertPool())
	if r := untrusted.measure(srv.URL); r.exchange != -5 {
		t.Fatalf("untrusted root: %+v", r)
	}
	trusted := x509.NewCertPool()
	trusted.AddCert(srv.Certificate())
	wrongName := newProbe(direct, trusted)
	wrongName.transport.TLSClientConfig.ServerName = "wrong-name.invalid"
	if r := wrongName.measure(srv.URL); r.exchange != -5 {
		t.Fatalf("wrong name: %+v", r)
	}
	if hits.Load() != 0 {
		t.Fatal("request sent before verification")
	}
	p := newProbe(direct, trusted)
	defer p.close()
	for _, reuse := range []int{0, 1} {
		r := p.measure(srv.URL)
		if r.exchange <= 0 || r.reused != reuse {
			t.Fatalf("bad result: %+v", r)
		}
	}
	if r := p.measure(srv.URL); r.exchange != -9 || hits.Load() != 3 {
		t.Fatal("stale success on reused connection")
	}
}

func TestTrustSource(t *testing.T) {
	for _, der := range [][][]byte{nil, {{0x01, 0x02}}} {
		if _, err := platformRoots(der); err == nil {
			t.Fatal("accepted missing or malformed roots")
		}
	}
	srv := httptest.NewTLSServer(http.NotFoundHandler())
	defer srv.Close()
	old := roots
	defer func() { roots = old }()
	certs, err := platformRoots([][]byte{srv.Certificate().Raw})
	if err != nil {
		t.Fatal(err)
	}
	if len(certs) != 1 || len(roots.Subjects()) != 1 {
		t.Fatal("unexpected trust anchors")
	}
}

func TestServerNameTranslation(t *testing.T) {
	for _, fields := range []string{`"sni":"one.example"`, `"sni":"other.example","servername":"one.example"`} {
		n, err := outbound(`{"type":"vless","server":"127.0.0.1","port":443,"tls":true,"uuid":"test",` + fields + `}`)
		if err != nil || n["tls"].(map[string]any)["server_name"] != "one.example" {
			t.Fatal("incorrect TLS name")
		}
	}
}
