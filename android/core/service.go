package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"net"
	"strings"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/sniff"
	"github.com/sagernet/sing/common/buf"
	B "github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
)

// Apps can reuse an address from before VPN startup or use their own DNS.
// Only a reviewed service name can turn a public IP into a named node
// destination. Never infer ownership from a CDN address or a country TLD.
func (t *routeIndex) service(host string) bool {
	if !canonicalHost(host) {
		return false
	}
	if t.tlsExact.contains(host) {
		return t.domain(host) == remote
	}
	for suffix := host; suffix != ""; {
		if t.tls.contains(suffix) {
			return t.domain(host) == remote
		}
		_, suffix, _ = strings.Cut(suffix, ".")
	}
	return false
}

func (s *session) publicTLS(dst M.Socksaddr) bool {
	if dst.Port != 443 || !dst.Addr.IsValid() || dst.Fqdn != "" || dst.Addr.Zone() != "" ||
		s.policy.mode.Load() == 2 || s.reservedDNS(dst.Addr) || s.fake.Contains(s.virtualAddress(dst.Addr)) {
		return false
	}
	ip := dst.Addr.Unmap()
	if n := s.policy.network.Load(); n != nil {
		ip = translatedAddress(ip, n.custom)
	}
	ip = translatedAddress(ip, nat64)
	return ip.IsGlobalUnicast() && s.policy.table.address(ip) != local
}

// Read only complete handshake records into a bounded look-ahead buffer.
// The existing TLS parser gets a read-only view. All bytes (even a partial
// header after a timeout) are relayed once and the app verifies the certificate.
func readServiceName(ctx context.Context, c net.Conn, b *buf.Buffer) string {
	// The four-byte handshake header can itself span records. Wait for
	// the declared message before calling the parser, whose EOF result
	// cannot distinguish a record boundary from a closed connection.
	var header [4]byte
	n, total := 0, 0
	for range 4 {
		off := b.Len()
		if _, err := b.ReadFullFrom(c, 1); err != nil || b.Bytes()[off] != 22 {
			return ""
		}
		if _, err := b.ReadFullFrom(c, 4); err != nil || b.Bytes()[off+1] != 3 {
			return ""
		}
		size := int(binary.BigEndian.Uint16(b.Bytes()[off+3:]))
		if size == 0 {
			return ""
		}
		if _, err := b.ReadFullFrom(c, size); err != nil {
			return ""
		}
		n += copy(header[n:], b.Bytes()[off+5:])
		total += size
		if header[0] != 1 {
			return ""
		}
		if n < len(header) || total < 4+int(binary.BigEndian.Uint32(header[:])&0xffffff) {
			continue
		}
		var meta adapter.InboundContext
		if sniff.TLSClientHello(ctx, &meta, bytes.NewReader(b.Bytes())) != nil {
			return ""
		}
		return strings.ToLower(meta.Domain)
	}
	return ""
}

func (s *session) serviceHint(ctx context.Context, c net.Conn, dst M.Socksaddr) (net.Conn, string) {
	if !s.publicTLS(dst) || ctx.Err() != nil {
		return c, ""
	}
	select {
	case s.helloSlots <- struct{}{}:
		defer func() { <-s.helloSlots }()
	default:
		return c, ""
	}
	// A browser opening a cached connection may still be scheduling
	// its TLS worker. Bound the entire handshake, including fragmented
	// records, by one deadline. Ready data never waits for the timer.
	end := time.Now().Add(750 * time.Millisecond)
	if earlier, ok := ctx.Deadline(); ok && earlier.Before(end) {
		end = earlier
	}
	if err := c.SetReadDeadline(end); err != nil {
		return c, ""
	}
	b := buf.NewSize(8192)
	name := readServiceName(ctx, c, b)
	_ = c.SetReadDeadline(time.Time{})
	if b.Len() == 0 {
		b.Release()
		return c, ""
	}
	cached := B.NewCachedConn(c, b)
	if s.policy.table.service(name) {
		return cached, name
	}
	return cached, ""
}
