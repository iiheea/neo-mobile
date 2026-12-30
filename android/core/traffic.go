package main

import (
	"net"
	"sync/atomic"
	"time"
)

// Diagnostic HTTPS clients dial an adapter directly and never enter the TUN
// trackers. Count the same inner stream boundary (including target TLS) once.
// Only wrap the private HTTP transport, never an application relay connection.
var uploaded, downloaded atomic.Int64

type diagnosticConn struct{ net.Conn }

func (c diagnosticConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 {
		downloaded.Add(int64(n))
	}
	return n, err
}

func (c diagnosticConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	if n > 0 {
		uploaded.Add(int64(n))
	}
	return n, err
}

type totals struct {
	at       time.Time
	up, down int64
}

func readTotals() totals {
	u, d := uploaded.Load(), downloaded.Load()
	return totals{time.Now(), u, d}
}

// Refresh twice a second using the last two intervals. Never assume a timer
// fired exactly on time; the first sample uses just the first interval.
type rateWindow struct{ previous, latest totals }

func (w *rateWindow) sample(now totals) (int64, int64) {
	start := w.previous
	if start.at.IsZero() {
		start = w.latest
	}
	elapsed := now.at.Sub(start.at).Seconds()
	if elapsed <= 0 || now.up < w.latest.up || now.down < w.latest.down {
		*w = rateWindow{latest: now}
		return 0, 0
	}
	w.previous, w.latest = w.latest, now
	return int64(float64(now.up-start.up) / elapsed), int64(float64(now.down-start.down) / elapsed)
}

// The UI already advances its rolling window against the monotonic clock.
// A single zero stops the displayed rate. Suppress repeating idle pipe writes.
type rateChanges struct{ idle bool }

func (r *rateChanges) emit(up, down int64) bool {
	idle := up == 0 && down == 0
	changed := !idle || !r.idle
	r.idle = idle
	return changed
}
