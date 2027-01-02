package main

import (
	"context"
	"fmt"
	"github.com/sagernet/sing-box/log"
	tun "github.com/sagernet/sing-tun"
	"net"
	"net/netip"
	"os"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

var reportTunFailure = func(stage string, err error) { fmt.Println(stage) }

func receiveFD(name string, delay string) (int, error) {
	listener, e := net.ListenUnix("unix", &net.UnixAddr{Name: "@" + name, Net: "unix"})
	if e != nil {
		return 0, e
	}
	defer listener.Close()
	listener.SetDeadline(time.Now().Add(10 * time.Second))
	fmt.Println("ready", delay)
	conn, e := listener.AcceptUnix()
	if e != nil {
		return 0, e
	}
	defer conn.Close()
	raw, e := conn.SyscallConn()
	if e != nil {
		return 0, e
	}
	var trusted bool
	raw.Control(func(fd uintptr) {
		cred, e := unix.GetsockoptUcred(int(fd), unix.SOL_SOCKET, unix.SO_PEERCRED)
		trusted = e == nil && int(cred.Uid) == os.Getuid() && int(cred.Pid) == os.Getppid()
	})
	if !trusted {
		return 0, fmt.Errorf("parent mismatch")
	}
	conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	control := make([]byte, unix.CmsgSpace(4))
	n, oob, flags, _, e := conn.ReadMsgUnix(make([]byte, 1), control)
	if e != nil || n != 1 || flags&unix.MSG_CTRUNC != 0 {
		return 0, fmt.Errorf("readmsg n=%d flags=%d err=%v", n, flags, e)
	}
	messages, e := unix.ParseSocketControlMessage(control[:oob])
	if e != nil || len(messages) != 1 {
		return 0, fmt.Errorf("oob len=%d messages=%d err=%v", oob, len(messages), e)
	}
	fds, e := unix.ParseUnixRights(&messages[0])
	if e != nil || len(fds) != 1 || fds[0] < 3 {
		return 0, invalid
	}
	return fds[0], nil
}

func ownPool() (func(), error) {
	f, err := os.OpenFile(".leases.lock", os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	if err = unix.Flock(int(f.Fd()), unix.LOCK_EX|unix.LOCK_NB); err != nil {
		f.Close()
		return nil, err
	}
	// Remove abandoned uncommitted temp files only while holding exclusive ownership.
	if files, e := os.ReadDir("."); e == nil {
		for _, entry := range files {
			if !entry.IsDir() && strings.HasPrefix(entry.Name(), ".leases-") {
				_ = os.Remove(entry.Name())
			}
		}
	}
	return func() { _ = f.Close() }, nil
}

func serveTun(name string, report string, cfg *session) {
	fd, e := receiveFD(name, report)
	if e != nil {
		reportTunFailure("fd-failed", e)
		return
	}
	// Exclude preflight bytes but include the very first forwarded connection.
	rates := rateWindow{latest: readTotals()}
	logger := log.NewNOPFactory().Logger()
	opts := tun.Options{Name: "Rain", MTU: 1500, FileDescriptor: fd, Logger: logger,
		Inet4Address: []netip.Prefix{netip.MustParsePrefix("172.19.0.1/30")},
		Inet6Address: []netip.Prefix{netip.MustParsePrefix("fdfe:dcba:9876::1/126")}}
	device, e := newPacketTun(opts)
	if e != nil {
		reportTunFailure("tun-failed", e)
		return
	}
	defer device.Close()
	// Handle TCP inside the worker too. Android can exclude the worker UID
	// from the VPN, making the mixed stack's local TCP redirect unreachable.
	stack, e := tun.NewStack("gvisor", tun.StackOptions{
		Context: context.Background(), Tun: device, TunOptions: opts, Logger: logger, Handler: cfg,
		UDPTimeout: 2 * time.Minute, ICMPTimeout: 10 * time.Second,
		UDPMapping: tun.NATMappingAddressAndPortDependent, UDPFiltering: tun.NATFilteringAddressAndPortDependent,
	})
	if e == nil {
		e = stack.Start()
	}
	if e != nil {
		reportTunFailure("tun-failed", e)
		return
	}
	defer stack.Close()
	if e = device.Start(); e != nil {
		reportTunFailure("tun-failed", e)
		return
	}
	fmt.Println("connected")
	if cfg.observer != nil {
		ctx, cancel := context.WithCancel(context.Background())
		defer cancel()
		go cfg.observer.run(ctx, os.Stdout)
		cfg.reportCapability()
	}
	var visible rateChanges
	clock := time.NewTicker(500 * time.Millisecond)
	defer clock.Stop()
	var lastReport time.Time
	ended := make(chan error, 1)
	go func() { ended <- receivePackets(device, device.input) }()
	for {
		var now time.Time
		select {
		case err := <-ended:
			reportTunFailure("tun-read-failed", err)
			return
		case now = <-clock.C:
		}
		if now.Sub(lastReport) >= time.Minute {
			cfg.resources(os.Stdout)
			lastReport = now
		}
		if cfg.observer != nil {
			cfg.observer.status(os.Stdout)
		}
		up, down := rates.sample(readTotals())
		if !visible.emit(up, down) {
			continue
		}
		if _, e = fmt.Println("rate", up, down); e != nil {
			return
		}
	}
}
