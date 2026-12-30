package main

import (
	"context"
	"crypto/x509"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

type partialConn struct{ net.Conn }

func (partialConn) Read(p []byte) (int, error) { return copy(p, "read"), io.EOF }
func (partialConn) Write([]byte) (int, error)  { return 2, io.ErrShortWrite }

func TestDiagnosticCountsOnlyTransferredBytesOnce(t *testing.T) {
	c := diagnosticConn{partialConn{}}
	start := readTotals()
	if n, err := c.Read(make([]byte, 2048)); n != 4 || err != io.EOF {
		t.Fatal(n, err)
	}
	if n, err := c.Write([]byte("abcdef")); n != 2 || err != io.ErrShortWrite {
		t.Fatal(n, err)
	}
	end := readTotals()
	if end.up-start.up != 2 || end.down-start.down != 4 {
		t.Fatal(start, end)
	}
}

func TestSiteHTTPSMovesBothSessionCounters(t *testing.T) {

	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(204) }))
	defer srv.Close()
	cfg, err := profile(2, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(srv.Certificate())
	defer cfg.Close()
	p := newProbeWithBudget(cfg.path("DIRECT"), roots, siteBudget)
	defer p.close()
	start := readTotals()
	result := checkSite(context.Background(), p.transport, srv.URL)
	end := readTotals()
	if result.code != 204 || end.up <= start.up || end.down <= start.down {
		t.Fatal(result, start, end)
	}
}

func TestTwoIntervalWindowIncludesShortBurstsThenReturnsToZero(t *testing.T) {
	start := time.Now()
	w := rateWindow{latest: totals{start, 400, 2000}}
	for _, row := range []struct{ ms, up, down, wantUp, wantDown int64 }{
		{500, 410, 2020, 20, 40},
		{1000, 410, 2020, 10, 20},
		{1500, 410, 2020, 0, 0},
		{2500, 413, 2035, 2, 10},
		{3000, 0, 0, 0, 0},
		{3500, 3, 7, 6, 14},
	} {
		up, down := w.sample(totals{start.Add(time.Duration(row.ms) * time.Millisecond), row.up, row.down})
		if up != row.wantUp || down != row.wantDown {
			t.Fatal(row, up, down)
		}
	}
}
