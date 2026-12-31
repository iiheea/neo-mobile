package main

import (
	"context"
	"encoding/base64"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strings"
	"time"
)

// Only the parent can approve a redirect. Each hop goes through the same
// outbound and the same platform trust store. There is no local proxy port.
func runUpdate(req request, next <-chan request, out io.Writer) error {
	if len(req.Nodes) != 1 || req.Offline {
		return invalid
	}
	node, err := outbound(req.Nodes[0])
	if err != nil {
		return err
	}
	proxy, err := buildBox(node, bootstrap, false)
	if err != nil {
		return err
	}
	client := newProbeWithBudget(proxy, roots, connectionTimeout)
	defer client.close()
	client.transport.ResponseHeaderTimeout = connectionTimeout
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	defer cancel()
	return updateHops(ctx, client.transport, next, out)
}

func updateHops(ctx context.Context, transport http.RoundTripper, next <-chan request, out io.Writer) error {
	var key, location string
	var limit int64
	for hop := 0; hop <= 2; hop++ {
		var cmd request
		select {
		case <-ctx.Done():
			return ctx.Err()
		case cmd = <-next:
		}
		if cmd.Op != "fetch-update" || len(cmd.Key) != 36 || len(cmd.UpdateURL) > 8192 {
			return invalid
		}
		if hop == 0 {
			key, limit = cmd.Key, cmd.UpdateLimit
		} else if cmd.Key != key || cmd.UpdateURL != location || cmd.UpdateLimit != limit {
			return invalid
		}
		u, err := url.Parse(cmd.UpdateURL)
		if err != nil || u.Scheme != "https" || u.User != nil || u.Fragment != "" || limit <= 0 || limit > 96<<20 {
			return invalid
		}
		release := u.Host == "github.com" && strings.HasPrefix(u.EscapedPath(), "/iiheea/neo-mobile/releases/") && u.RawQuery == ""
		asset := hop > 0 && u.Host == "release-assets.githubusercontent.com" && strings.HasPrefix(u.EscapedPath(), "/github-production-release-asset/1431926042/")
		if !release && !asset {
			return invalid
		}
		r, err := http.NewRequestWithContext(dialOwner(ctx), http.MethodGet, cmd.UpdateURL, nil)
		if err != nil {
			return err
		}
		r.Header.Set("User-Agent", "Rain-Update/1")
		r.Header.Set("Accept-Encoding", "identity")
		res, err := transport.RoundTrip(r)
		if err != nil {
			return err
		}
		switch res.StatusCode {
		case 301, 302, 303, 307, 308:
			location = res.Header.Get("Location")
			res.Body.Close()
			if hop == 2 || len(location) == 0 || len(location) > 8192 {
				return invalid
			}
			if _, err := fmt.Fprintln(out, "redirect", base64.StdEncoding.EncodeToString([]byte(location))); err != nil {
				return err
			}
		case http.StatusOK:
			defer res.Body.Close()
			if res.ContentLength > limit {
				return invalid
			}
			return sendUpdate(res.Body, limit, out)
		default:
			res.Body.Close()
			return invalid
		}
	}
	return invalid
}

// WorkerChannel also services Android DNS over this pipe. Use bounded lines
// so cancellation and DNS replies do not require buffering a whole APK.
func sendUpdate(src io.Reader, limit int64, out io.Writer) error {
	buf := make([]byte, 24<<10)
	line := make([]byte, 5+base64.StdEncoding.EncodedLen(len(buf))+1)
	copy(line, "data ")
	for {
		n, err := src.Read(buf)
		if n > 0 {
			limit -= int64(n)
			if limit < 0 {
				return invalid
			}
			end := 5 + base64.StdEncoding.EncodedLen(n)
			base64.StdEncoding.Encode(line[5:end], buf[:n])
			line[end] = '\n'
			if _, e := out.Write(line[:end+1]); e != nil {
				return e
			}
		}
		if err == io.EOF {
			_, err = fmt.Fprintln(out, "complete")
			return err
		}
		if err != nil {
			return err
		}
	}
}
