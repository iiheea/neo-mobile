// Rain's private Android worker. One process per VPN session or bounded batch.
// All configuration enters over an inherited pipe. No controller or proxy port.
package main

import (
	"bufio"
	"context"
	"crypto/x509"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"

	"os"

	"strings"
	"sync"
	"syscall"
	"time"
)

type request struct {
	UpdateURL   string
	UpdateLimit int64
	Backup      string
	Op          string
	Nodes       []string
	Mode        int
	DNS         []string
	Socket      string
	Roots       [][]byte
	Key         string
	Sites       []int
	AndroidDNS  bool
	Details     int64
	Parallel    int
	Generation  int64
	Private     bool
	Offline     bool
	IPv4        bool
	IPv6        bool
	NAT64       string
	LookupID    uint64
	Answer      []byte
	Addresses   []string
	RuleVersion int64
	Pack        []string
	Personal    map[string]string
}

const pingURL = "https://www.gstatic.com/generate_204"

var invalid = errors.New("invalid node")

// Only stable result codes cross the process boundary. Errors from adapters may
// contain subscription URLs, peer addresses or credentials.
func failureCode(err error) int {
	var timeout net.Error
	var dns *net.DNSError
	var unknown x509.UnknownAuthorityError
	var hostname x509.HostnameError
	var certificate x509.CertificateInvalidError
	switch {
	case errors.Is(err, context.DeadlineExceeded) || (errors.As(err, &timeout) && timeout.Timeout()):
		return -3
	case errors.As(err, &dns):
		return -4
	case errors.As(err, &unknown) || errors.As(err, &hostname) || errors.As(err, &certificate):
		return -5
	case errors.Is(err, syscall.ECONNREFUSED):
		return -6
	case errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF) || errors.Is(err, syscall.ECONNRESET):
		return -7
	case errors.Is(err, syscall.ENETUNREACH) || errors.Is(err, syscall.EHOSTUNREACH):
		return -8
	}
	// Some transports use fmt.Errorf("... %s", err.Error()), losing
	// the original error type. Match known messages locally; never return text.
	s := strings.ToLower(err.Error())
	if code := proxyHandshakeCode(s); code != 0 {
		return code
	}
	switch {
	case strings.Contains(s, "reality authentication failed"):
		return -10
	case strings.Contains(s, "deadline exceeded"), strings.Contains(s, "timeout"), strings.Contains(s, "timed out"):
		return -3
	case strings.Contains(s, "no such host"), strings.Contains(s, "dns resolve failed"), strings.Contains(s, "couldn't find ip"):
		return -4
	case strings.Contains(s, "x509:"), strings.Contains(s, "failed to verify certificate"):
		return -5
	case strings.Contains(s, "connection refused"):
		return -6
	case strings.HasSuffix(s, "eof"), strings.Contains(s, "connection reset"), strings.Contains(s, "broken pipe"):
		return -7
	case strings.Contains(s, "network is unreachable"), strings.Contains(s, "no route to host"):
		return -8
	case strings.Contains(s, "tls:"), strings.Contains(s, "handshake failure"):
		return -11
	}
	return -1
}

func inspect(raw string) (ms int) {
	defer func() {
		if recover() != nil {
			ms = -2
		}
	}()
	node, e := outbound(raw)
	if e != nil {
		return -2
	}
	p, e := buildBox(node, nil, true)
	if e != nil {
		return -2
	}
	defer p.Close()
	return 0
}

func inspectBatch(req request) {
	results := make([]int, len(req.Nodes))
	var jobs sync.WaitGroup
	slots := make(chan struct{}, 4)
	for i, raw := range req.Nodes {
		slots <- struct{}{}
		jobs.Add(1)
		go func() {
			defer jobs.Done()
			defer func() { <-slots }()
			results[i] = inspect(raw)
		}()
	}
	jobs.Wait()
	json.NewEncoder(os.Stdout).Encode(results)
}

func main() {
	// Only the parent app asks for the worker ID, over its private pipe.
	// No memory sampling runs in the tunnel or while the UI is in the background.
	if os.Getenv("RAIN_REPORT_WORKER") == "1" {
		fmt.Println("rain-worker", os.Getpid())
	}
	input := bufio.NewScanner(os.Stdin)
	input.Buffer(make([]byte, 64<<10), 16<<20)
	var req request
	if !input.Scan() || json.Unmarshal(input.Bytes(), &req) != nil || len(req.Nodes) > 3000 {
		return
	}
	if req.Op == "eligibility" {
		result := make([]int, len(req.Nodes))
		for i, h := range req.Nodes {
			result[i] = index().eligibility(h)
		}
		json.NewEncoder(os.Stdout).Encode(result)
		return
	}
	if req.Op == "inspect" {
		inspectBatch(req)
		return
	}
	certs, err := platformRoots(req.Roots)
	if err != nil {
		fmt.Println("trust-failed")
		return
	}
	anchors = certs
	bootstrap = req.DNS
	initDNS(req)
	switch req.Op {
	case "update":
		if err := runUpdate(req, commands(input), os.Stdout); err != nil {
			fmt.Println("failed", failureCode(err))
		}
	case "probe":
		probeLoop(req.Nodes, input, req.Parallel)
	case "start", "sites":
		queue := commands(input)
		var node map[string]any
		var verifiedRaw string
		if req.Mode != 2 {
			if len(req.Nodes) != 1 {
				return
			}
			node, err = outbound(req.Nodes[0])
			if err != nil {
				fmt.Println("invalid")
				return
			}
			verifiedRaw = req.Nodes[0]
		}
		cfg, err := profile(req.Mode, node, req.DNS)
		if err != nil {
			fmt.Println("invalid")
			return
		}
		defer cfg.Close()
		if !cfg.policy.loadRules(req, false) {
			fmt.Println("rules-failed")
			return
		}
		cfg.policy.resetNetwork(req)
		r := cfg.proxy
		proxy := cfg.path(cfg.policy.Adapter())
		if req.Op == "sites" {
			checkSites(context.Background(), cfg, req)
			return
		}

		release, lockErr := ownPool()
		if lockErr != nil {
			fmt.Println("pool-failed")
			return
		}
		defer release()
		pool, poolErr := openPool("leases-v1.json", time.Now)
		if poolErr != nil || pool.reserve() != nil {
			fmt.Println("pool-failed")
			return
		}
		cfg.fake = pool
		client := newProbeWithBudget(proxy, roots, connectionTimeout)
		var measured timing
		if req.Mode == 2 {
			measured = client.validateDirect(context.Background())
		} else {
			measured = client.preflight(context.Background())
		}
		client.transport.CloseIdleConnections()
		report := measured.report(measured.exchange)
		if measured.exchange < 0 {
			fmt.Println("unreachable", report)
			return
		}
		cfg.observer = newObserver(req.Key, req.Mode, req.Generation, req.Details)
		if req.RuleVersion != 0 {
			cfg.observer.identify(req.Key, int32(req.Mode), req.Generation, req.RuleVersion)
		}
		go controlLoop(queue, r, cfg, verifiedRaw, os.Stdout)
		serveTun(req.Socket, report, cfg)
	}
}
