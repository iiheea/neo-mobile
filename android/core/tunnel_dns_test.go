package main

import (
	"context"
	"encoding/binary"
	D "github.com/miekg/dns"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/buf"
	M "github.com/sagernet/sing/common/metadata"
	"io"
	"net"
	"net/netip"
	"testing"
	"time"
)

// The two addresses published by the VPN are endpoints INSIDE the tunnel.
// No traffic is sent by this test. It checks the real router selection and
// separate logging callbacks. Client queries on port 53 are dispatched before
// this path in NewConnectionEx / JudgeFlow.
func TestTunnelDNSOtherPortsStayLocal(t *testing.T) {
	n, err := outbound("trojan://test@127.0.0.1:8443")
	if err != nil {
		t.Fatal(err)
	}
	for mode := 0; mode <= 2; mode++ {
		s, err := profile(mode, n, []string{"127.0.0.1"})
		if err != nil {
			t.Fatal(err)
		}
		s.policy.resetNetwork(request{NAT64: "2001:db8:64::/96", Generation: 3})
		o := newObserver("session", mode, 3, 7)
		s.observer = o
		bad, closure, mislabel, total, neighbor := 0, 0, 0, 0, 0
		for i := 0; i < 20; i++ {
			for _, network := range []string{"tcp", "udp"} {
				for _, addr := range []string{"172.19.0.2", "fdfe:dcba:9876::2", "::ffff:172.19.0.2", "64:ff9b::ac13:2", "2001:db8:64::ac13:2"} {
					ip := netip.MustParseAddr(addr)
					src := M.ParseSocksaddr("172.19.0.1:43012")
					for _, p := range []uint16{853, 443, 8443} {
						total++
						k, _, _, finish := s.selectObserved(src, M.Socksaddr{Addr: ip, Port: p}, network, func(error) { closure++ })
						if k != nil {
							bad++
						}
						if finish == nil {
							t.Fatal("missing close")
						}
						finish(invalid)
						finish(invalid)
						if len(o.queue) != 2 {
							t.Fatal("wrong event count", len(o.queue))
						}
						first, end := <-o.queue, <-o.queue
						if first.event != end.event || end.event.path != "reject" || end.state != "blocked" || end.event.why != "tundns" || end.code != -13 || end.event.host != ip.Unmap().String() {
							mislabel++
						}
					}
				}
				for _, ip := range []string{"172.19.0.3", "172.19.1.2", "192.168.0.1", "fdfe:dcba:9876::3", "64:ff9b::ac13:3", "2001:db8:64::ac13:3"} {
					k, _, finish := s.selectFlow(M.ParseSocksaddr("172.19.0.1:42012"), M.Socksaddr{Addr: netip.MustParseAddr(ip), Port: 853}, network, nil)
					if k == s.direct {
						neighbor++
					}
					if finish != nil {
						finish(nil)
					}
				}
			}
		}
		t.Logf("mode=%d choices=%d outbounds=%d wrongLabels=%d closures=%d ordinaryLAN=%d active=%d evidence=%d", mode, total, bad, mislabel, closure, neighbor, o.active.Load(), o.flags())
		if total != 600 || closure != total || neighbor != 240 || bad != 0 || mislabel != 0 || o.flags() != 0 || o.active.Load() != 0 {
			t.Errorf("unexpected route, metadata, or close in mode %d", mode)
		}
		s.Close()
	}
}

type dnsResponse struct {
	answer chan []byte
}

func (w *dnsResponse) WritePacket(b *buf.Buffer, _ M.Socksaddr) error {
	defer b.Release()
	w.answer <- append([]byte(nil), b.Bytes()...)
	return nil
}

func TestTunnelDNSStillServesQueries(t *testing.T) {
	n, err := outbound("trojan://test@127.0.0.1:8443")
	if err != nil {
		t.Fatal(err)
	}
	s, err := profile(0, n, []string{"127.0.0.1"})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	host := "www.instagram.com."
	src := M.ParseSocksaddr("172.19.0.1:31900")
	nTCP, nUDP := 0, 0
	for _, dst := range []M.Socksaddr{M.ParseSocksaddr("172.19.0.2:53"), M.ParseSocksaddr("[fdfe:dcba:9876::2]:53")} {
		for _, typ := range []uint16{D.TypeA, D.TypeAAAA} {
			for round := 0; round < 20; round++ {
				msg := new(D.Msg).SetQuestion(host, typ)
				pkt, err := msg.Pack()
				if err != nil {
					t.Fatal(err)
				}
				verify := func(raw []byte) {
					ans := new(D.Msg)
					if err := ans.Unpack(raw); err != nil || !ans.Response || ans.Id != msg.Id || len(ans.Answer) != 1 || ans.Answer[0].Header().Rrtype != typ || ans.Answer[0].Header().Name != host {
						t.Fatal("DNS answer", err, ans)
					}
				}
				if s.JudgeFlow(17, src.AddrPort(), dst.AddrPort(), pkt).Action != tun.ActionHijackDNS {
					t.Fatal("missing UDP DNS handler")
				}
				w := &dnsResponse{answer: make(chan []byte, 1)}
				s.NewDNSPacket(pkt, src, dst, w)
				select {
				case resp := <-w.answer:
					verify(resp)
					nUDP++
				case <-time.After(3 * time.Second):
					t.Fatal("UDP answer timeout")
				}
				client, peer := net.Pipe()
				closed := make(chan error, 2)
				go s.NewConnectionEx(context.Background(), peer, src, dst, func(err error) { closed <- err })
				client.SetDeadline(time.Now().Add(3 * time.Second))
				request := binary.BigEndian.AppendUint16(nil, uint16(len(pkt)))
				if _, err = client.Write(append(request, pkt...)); err != nil {
					t.Fatal(err)
				}
				var size uint16
				if err = binary.Read(client, binary.BigEndian, &size); err != nil {
					t.Fatal(err)
				}
				resp := make([]byte, size)
				if _, err = io.ReadFull(client, resp); err != nil {
					t.Fatal(err)
				}
				verify(resp)
				nTCP++
				client.Close()
				select {
				case <-closed:
				case <-time.After(time.Second):
					t.Fatal("still open")
				}
			}
		}
	}
	t.Logf("tunnel port=53 tcp=%d udp=%d", nTCP, nUDP)
}
func TestTunnelDNSNeverChosenAsPhysicalResolver(t *testing.T) {
	actual, alt := physicalDNS([]string{"172.19.0.2", "fdfe:dcba:9876::2", "::ffff:172.19.0.2", "64:ff9b::ac13:2", "192.168.4.1"})
	if actual != "192.168.4.1" || alt != "" {
		t.Fatal(actual, alt)
	}
}
