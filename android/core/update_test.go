package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"io"
	"net/http"
	"strings"
	"testing"
)

const feedURL = "https://github.com/iiheea/neo-mobile/releases/latest/download/Rain-Android.rainapp"
const versionedURL = "https://github.com/iiheea/neo-mobile/releases/download/v0.1.0/Rain-Android.rainapp"
const assetURL = "https://release-assets.githubusercontent.com/github-production-release-asset/1431926042/22222222-3333-4444-aaaa-777777777777?test=1"

func updateRequest(u string) request {
	return request{Op: "fetch-update", Key: "00000000-0000-0000-0000-000000000001", UpdateURL: u, UpdateLimit: 262800}
}

func updateCommands(urls ...string) chan request {
	c := make(chan request, len(urls))
	for _, u := range urls {
		c <- updateRequest(u)
	}
	close(c)
	return c
}

func TestUpdateRequiresExplicitHops(t *testing.T) {
	var payload, output bytes.Buffer
	hits := 0
	body := bytes.Repeat([]byte{0, 10, 13, 255, 1}, 32000)
	tr := localRoundTrip(func(r *http.Request) (*http.Response, error) {
		hits++
		if r.Method != http.MethodGet || r.Header.Get("Accept-Encoding") != "identity" || r.Header.Get("User-Agent") != "Rain-Update/1" {
			t.Fatal("unexpected request")
		}
		res := &http.Response{Body: http.NoBody, StatusCode: 302, Header: make(http.Header)}
		switch r.URL.String() {
		case feedURL:
			res.Header.Set("Location", versionedURL)
		case versionedURL:
			res.Header.Set("Location", assetURL)
		case assetURL:
			res.StatusCode = 200
			res.Body = io.NopCloser(bytes.NewReader(body))
		default:
			t.Fatal("unapproved URL")
		}
		return res, nil
	})
	for _, urls := range [][]string{{feedURL}, {feedURL, assetURL}, {feedURL, versionedURL, versionedURL}} {
		hits = 0
		if updateHops(context.Background(), tr, updateCommands(urls...), io.Discard) == nil || hits != max(1, len(urls)-1) {
			t.Fatal("missing or mismatched approval", hits)
		}
	}
	hits = 0
	if err := updateHops(context.Background(), tr, updateCommands(feedURL, versionedURL, assetURL), &output); err != nil || hits != 3 {
		t.Fatal(hits, err)
	}
	rows := strings.Split(strings.TrimSpace(output.String()), "\n")
	if rows[0] != "redirect "+base64.StdEncoding.EncodeToString([]byte(versionedURL)) || rows[1] != "redirect "+base64.StdEncoding.EncodeToString([]byte(assetURL)) || rows[len(rows)-1] != "complete" {
		t.Fatal("unexpected response framing")
	}
	for _, row := range rows[2 : len(rows)-1] {
		if !strings.HasPrefix(row, "data ") || len(row) > 32773 {
			t.Fatal("chunk boundary")
		}
		raw, err := base64.StdEncoding.DecodeString(row[5:])
		if err != nil {
			t.Fatal(err)
		}
		payload.Write(raw)
	}
	if !bytes.Equal(payload.Bytes(), body) {
		t.Fatal("payload differs")
	}
}

func TestUpdateRejectsForeignHostsAndBadResponses(t *testing.T) {
	for _, u := range []string{"http://github.com/iiheea/neo-mobile/releases/download/a", "https://github.com/other/repo/releases/a", "https://github.com.example.org/iiheea/neo-mobile/releases/a", "https://user@github.com/iiheea/neo-mobile/releases/a", assetURL} {
		tr := localRoundTrip(func(*http.Request) (*http.Response, error) {
			t.Fatal("unexpected outbound request")
			return nil, invalid
		})
		if updateHops(context.Background(), tr, updateCommands(u), io.Discard) == nil {
			t.Fatal(u)
		}
	}
	for _, tc := range []struct {
		status int
		length int64
		size   int
	}{{200, 262801, 0}, {200, -1, 262801}, {500, 0, 0}, {302, 0, 0}, {206, 12, 12}} {
		tr := localRoundTrip(func(*http.Request) (*http.Response, error) {
			return &http.Response{StatusCode: tc.status, ContentLength: tc.length, Body: io.NopCloser(bytes.NewReader(make([]byte, tc.size)))}, nil
		})
		var output bytes.Buffer
		if updateHops(context.Background(), tr, updateCommands(feedURL), &output) == nil || strings.Contains(output.String(), "complete") {
			t.Fatal(tc)
		}
	}
	if runUpdate(request{}, nil, io.Discard) == nil {
		t.Fatal("empty node set cannot use a direct connection")
	}
}

func TestUpdateCancellationAndInvalidNode(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	if updateHops(ctx, nil, nil, io.Discard) != context.Canceled {
		t.Fatal("cancelled wait")
	}
	if runUpdate(request{Nodes: []string{"invalid"}}, nil, io.Discard) == nil {
		t.Fatal("invalid node")
	}
}
