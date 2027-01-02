//go:build linux && with_gvisor

package main

import (
	"errors"
	"io"
	"time"

	"github.com/sagernet/gvisor/pkg/buffer"
	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/link/fdbased"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	tun "github.com/sagernet/sing-tun"
	"golang.org/x/sys/unix"
)

// Android supplies one non-blocking IP descriptor, without virtio headers.
// Keep sing-tun's filters, TCP/UDP stack and fd-backed writes. Own just the
// reader: a failed readv/poll used to silently end the sole input loop while
// the rest of the service continued to report a connected VPN.
type packetTun struct {
	tun.GVisorTun
	input *fdbased.InjectableEndpoint
}

func newPacketTun(opts tun.Options) (*packetTun, error) {
	if opts.FileDescriptor < 3 || opts.GSO {
		return nil, invalid
	}
	fd := opts.FileDescriptor
	// Do this before os.NewFile so the native reader participates in Go's
	// readiness poller. Do not poll on a timer or restart an idle tunnel.
	if err := unix.SetNonblock(fd, true); err != nil {
		return nil, err
	}
	input, err := fdbased.NewInjectable(fd, opts.MTU, stack.CapabilityRXChecksumOffload)
	if err != nil {
		return nil, err
	}
	device, err := tun.New(opts)
	if err != nil {
		return nil, err
	}
	native, ok := device.(tun.GVisorTun)
	if !ok {
		device.Close()
		return nil, invalid
	}
	return &packetTun{native, input}, nil
}

func (d *packetTun) NewEndpoint() (stack.LinkEndpoint, stack.NICOptions, error) {
	return d.input, stack.NICOptions{}, nil
}

type packetInput interface {
	InjectInbound(tcpip.NetworkProtocolNumber, *stack.PacketBuffer)
}

func deliverIP(dst packetInput, data []byte) {
	if len(data) == 0 {
		return
	}
	var proto tcpip.NetworkProtocolNumber
	switch header.IPVersion(data) {
	case header.IPv4Version:
		if len(data) < header.IPv4MinimumSize || !header.IPv4(data).IsValid(len(data)) {
			return
		}
		proto = header.IPv4ProtocolNumber
	case header.IPv6Version:
		if len(data) < header.IPv6MinimumSize || !header.IPv6(data).IsValid(len(data)) {
			return
		}
		proto = header.IPv6ProtocolNumber
	default:
		return
	}
	// MakeWithData copies only the packet. A retained SYN or UDP packet must
	// neither alias the next read nor pin a 64 KiB input buffer.
	packet := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(data)})
	packet.NetworkProtocolNumber = proto
	dst.InjectInbound(proto, packet)
	packet.DecRef()
}

func receivePackets(src io.Reader, dst packetInput) error {
	var data [65535]byte
	retries := 0
	for {
		n, err := src.Read(data[:])
		if n > 0 {
			deliverIP(dst, data[:n])
			retries = 0
		}
		if err == nil {
			if n == 0 {
				return io.ErrNoProgress
			}
			continue
		}
		// Android returned isolated EINVAL and ETIMEDOUT on the TUN
		// under load. Retry only reads that returned no data. Preserve the
		// stack, flows and DNS leases. EOF and closed descriptors stop now.
		if retries >= 3 || n != 0 || !(errors.Is(err, unix.EINVAL) ||
			errors.Is(err, unix.EINTR) || errors.Is(err, unix.ENOBUFS) ||
			errors.Is(err, unix.EAGAIN) || errors.Is(err, unix.ETIMEDOUT)) {
			return err
		}
		time.Sleep(5 * time.Millisecond << (2 * retries))
		retries++
	}
}
