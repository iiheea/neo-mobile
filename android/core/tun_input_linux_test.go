//go:build linux && with_gvisor

package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net/netip"
	"os"
	"testing"
	"time"

	D "github.com/miekg/dns"
	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/sing-box/log"
	tun "github.com/sagernet/sing-tun"
	"golang.org/x/sys/unix"
)

type packetSource func([]byte) (int, error)

func (r packetSource) Read(b []byte) (int, error) { return r(b) }

type packetCapture struct{ packets []*stack.PacketBuffer }

func (c *packetCapture) InjectInbound(n tcpip.NetworkProtocolNumber, p *stack.PacketBuffer) {
	if n != p.NetworkProtocolNumber {
		panic("incorrect IP protocol")
	}
	c.packets = append(c.packets, p.IncRef())
}

func TestTunnelInputErrors(t *testing.T) {
	for _, tc := range []struct {
		err   error
		calls int
	}{
		{unix.EINVAL, 4}, {unix.EINTR, 4}, {unix.EAGAIN, 4}, {unix.ENOBUFS, 4}, {unix.ETIMEDOUT, 4},
		{io.EOF, 1}, {unix.EBADF, 1}, {os.ErrClosed, 1}, {unix.EIO, 1}, {unix.ENODEV, 1}, {unix.EBADFD, 1},
	} {
		calls := 0
		err := receivePackets(packetSource(func([]byte) (int, error) {
			calls++
			if calls > tc.calls {
				t.Fatal("unbounded retries", tc.err)
			}
			return 0, &os.PathError{Op: "read", Path: "tun", Err: tc.err}
		}), nil)
		if !errors.Is(err, tc.err) || calls != tc.calls {
			t.Fatal(tc.err, err, calls)
		}
	}
	if err := receivePackets(bytes.NewReader(nil), nil); !errors.Is(err, io.EOF) {
		t.Fatal(err)
	}
	if err := receivePackets(packetSource(func([]byte) (int, error) { return 0, nil }), nil); !errors.Is(err, io.ErrNoProgress) {
		t.Fatal(err)
	}
}

func TestTunnelInputRecovery(t *testing.T) {
	var dst packetCapture
	defer func() {
		for _, p := range dst.packets {
			p.DecRef()
		}
	}()
	a := make([]byte, 64)
	a[0] = 0x45
	binary.BigEndian.PutUint16(a[2:4], uint16(len(a)))
	b := make([]byte, 1500)
	b[0] = 0x60
	binary.BigEndian.PutUint16(b[4:6], uint16(len(b)-40))
	for _, bad := range [][]byte{nil, {}, {0x45}, {0x60, 0}, {0x30}, a[:40], b[:100]} {
		deliverIP(&dst, bad)
	}
	calls := 0
	err := receivePackets(packetSource(func(s []byte) (int, error) {
		calls++
		switch calls {
		case 1, 3, 5, 6, 7:
			return 0, &os.PathError{Op: "read", Path: "tun", Err: unix.ETIMEDOUT}
		case 4:
			return copy(s, a), nil
		case 8:
			return copy(s, b), nil
		case 9:
			return 0, io.EOF
		default:
			return 0, unix.EINVAL
		}
	}), &dst)
	if !errors.Is(err, io.EOF) || calls != 9 || len(dst.packets) != 2 {
		t.Fatal(err, calls, len(dst.packets))
	}
	for i, original := range [][]byte{a, b} {
		p := dst.packets[i]
		payload, ok := p.Data().PullUp(len(original))
		if !ok || !bytes.Equal(payload, original) || p.Data().Size() != len(original) || p.NetworkProtocolNumber != []tcpip.NetworkProtocolNumber{header.IPv4ProtocolNumber, header.IPv6ProtocolNumber}[i] {
			t.Fatal("packet changed or duplicated", i)
		}
	}
}

// Use a local datagram pair in place of Android's TUN. A synthetic system
// error before each of two DNS packets must not reset the stack or lease.
func TestTunnelInputWithStack(t *testing.T) {
	pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer unix.Close(pair[1])
	logger := log.NewNOPFactory().Logger()
	opts := tun.Options{Name: "Rain", MTU: 1500, FileDescriptor: pair[0], Logger: logger,
		Inet4Address: []netip.Prefix{netip.MustParsePrefix("172.19.0.1/30")},
		Inet6Address: []netip.Prefix{netip.MustParsePrefix("fdfe:dcba:9876::1/126")}}
	dev, err := newPacketTun(opts)
	if err != nil {
		t.Fatal(err)
	}
	defer dev.Close()
	s := serviceSession(t)
	link, err := tun.NewStack("gvisor", tun.StackOptions{Context: context.Background(), Tun: dev, TunOptions: opts, Logger: logger, Handler: s,
		UDPTimeout: 2 * time.Minute, ICMPTimeout: 10 * time.Second, UDPMapping: tun.NATMappingAddressAndPortDependent, UDPFiltering: tun.NATFilteringAddressAndPortDependent})
	if err != nil {
		t.Fatal(err)
	}
	if err = link.Start(); err != nil {
		t.Fatal(err)
	}
	defer link.Close()
	if err = dev.Start(); err != nil {
		t.Fatal(err)
	}
	calls := 0
	ended := make(chan error, 1)
	go func() {
		ended <- receivePackets(packetSource(func(data []byte) (int, error) {
			calls++
			if calls == 3 {
				return 0, &os.PathError{Op: "read", Path: "tun", Err: unix.ETIMEDOUT}
			}
			if calls == 1 {
				return 0, unix.EINVAL
			}
			if calls == 5 {
				return 0, io.EOF
			}
			return dev.Read(data)
		}), dev.input)
	}()
	var lease string
	for i := 0; i < 2; i++ {
		q := new(D.Msg).SetQuestion("www.carnival.com.", D.TypeA)
		q.Id = uint16(1200 + i)
		query, err := q.Pack()
		if err != nil {
			t.Fatal(err)
		}
		buf := make([]byte, len(query)+28)
		ip := header.IPv4(buf)
		ip.Encode(&header.IPv4Fields{TTL: 64, Protocol: 17, TotalLength: uint16(len(buf)),
			SrcAddr: tcpip.AddrFrom4([4]byte{172, 19, 0, 1}), DstAddr: tcpip.AddrFrom4([4]byte{172, 19, 0, 2})})
		ip.SetChecksum(^ip.CalculateChecksum())
		header.UDP(buf[20:]).Encode(&header.UDPFields{SrcPort: 12500, DstPort: 53, Length: uint16(len(buf) - 20)})
		copy(buf[28:], query)
		if _, err = unix.Write(pair[1], buf); err != nil {
			t.Fatal(err)
		}
		poll := []unix.PollFd{{Fd: int32(pair[1]), Events: unix.POLLIN}}
		for {
			n, e := unix.Poll(poll, 3000)
			if e == unix.EINTR {
				continue
			}
			if n != 1 || e != nil {
				t.Fatal("no DNS response", i, e)
			}
			break
		}
		out := make([]byte, 1500)
		n, e := unix.Read(pair[1], out)
		reply := new(D.Msg)
		if e != nil || n < 28 || reply.Unpack(out[28:n]) != nil || !reply.Response || reply.Id != q.Id || len(reply.Answer) != 1 {
			t.Fatal("bad reply", i, n, e)
		}
		addr := reply.Answer[0].(*D.A).A.String()
		if name, ok := s.fake.Lookup(netip.MustParseAddr(addr)); !ok || name != "www.carnival.com" || i > 0 && lease != addr {
			t.Fatal("lost mapping", i, addr)
		}
		lease = addr
	}
	select {
	case err := <-ended:
		if !errors.Is(err, io.EOF) || calls != 5 {
			t.Fatal(err, calls)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("lost reader exit")
	}
	t.Log("EINVAL and ETIMEDOUT, two DNS replies, same virtual address, reader exit observed")
}
