package main

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/quic-go/http3"
	"github.com/sagernet/sing/common/buf"
	M "github.com/sagernet/sing/common/metadata"
)

// A loopback socket acts as the app side of a single intercepted QUIC flow.
// The client, not the VPN, owns the decision to retry a bodyless GET on TCP.
type localQUICIngress struct {
	front *net.UDPConn
	dst   M.Socksaddr
	app   atomic.Pointer[net.UDPAddr]
}

func (in *localQUICIngress) Close() error                       { return in.front.Close() }
func (in *localQUICIngress) LocalAddr() net.Addr                { return in.front.LocalAddr() }
func (in *localQUICIngress) SetDeadline(at time.Time) error     { return in.front.SetDeadline(at) }
func (in *localQUICIngress) SetReadDeadline(at time.Time) error { return in.front.SetReadDeadline(at) }
func (in *localQUICIngress) SetWriteDeadline(at time.Time) error {
	return in.front.SetWriteDeadline(at)
}
func (in *localQUICIngress) ReadPacket(b *buf.Buffer) (M.Socksaddr, error) {
	n, a, err := in.front.ReadFromUDP(b.FreeBytes())
	if err != nil {
		return M.Socksaddr{}, err
	}
	in.app.Store(a)
	b.Truncate(b.Len() + n)
	return in.dst, nil
}
func (in *localQUICIngress) WritePacket(b *buf.Buffer, _ M.Socksaddr) error {
	defer b.Release()
	dst := in.app.Load()
	if dst == nil || !dst.IP.IsLoopback() {
		return net.ErrClosed
	}
	_, e := in.front.WriteToUDP(b.Bytes(), dst)
	return e
}
func localDatagram(t *testing.T) *net.UDPConn {
	t.Helper()
	c, e := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if e != nil {
		t.Fatal(e)
	}
	return c
}
func TestClientQUICFallback(t *testing.T) {
	for _, scenario := range []string{"httpProxy", "silent", "h3"} {
		t.Run(scenario, func(t *testing.T) {
			var tlsGets, quicGets, proxyCalls, silentPackets atomic.Int32
			handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.ProtoMajor == 3 {
					quicGets.Add(1)
				} else {
					tlsGets.Add(1)
				}
				w.WriteHeader(204)
			})
			tlsServer := httptest.NewTLSServer(handler)
			defer tlsServer.Close()
			const domain = "quic-fixture.example.invalid"
			gateway := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method != "CONNECT" || r.Host != domain+":443" {
					w.WriteHeader(400)
					return
				}
				proxyCalls.Add(1)
				c, _, e := w.(http.Hijacker).Hijack()
				if e != nil {
					return
				}
				defer c.Close()
				up, e := net.DialTimeout("tcp", tlsServer.Listener.Addr().String(), time.Second)
				if e != nil {
					return
				}
				defer up.Close()
				c.SetDeadline(time.Now().Add(4 * time.Second))
				up.SetDeadline(time.Now().Add(4 * time.Second))
				fmt.Fprint(c, "HTTP/1.1 200 Connection Established\r\n\r\n")
				go func() { io.Copy(up, c); up.(*net.TCPConn).CloseWrite() }()
				io.Copy(c, up)
			}))
			defer gateway.Close()
			remote := localDatagram(t)
			defer remote.Close()
			if scenario == "h3" {
				srv := &http3.Server{TLSConfig: tlsServer.TLS.Clone(), Handler: handler}
				defer srv.Close()
				go srv.Serve(remote)
			} else {
				go func() {
					b := make([]byte, 8192)
					for {
						if _, _, e := remote.ReadFromUDP(b); e != nil {
							return
						}
						silentPackets.Add(1)
					}
				}()
			}
			mode := 2
			var node fields
			if scenario == "httpProxy" {
				mode = 1
				_, port, _ := net.SplitHostPort(gateway.Listener.Addr().String())
				var e error
				node, e = outbound(fmt.Sprintf("{\"type\":\"http\",\"server\":\"127.0.0.1\",\"port\":%s}", port))
				if e != nil {
					t.Fatal(e)
				}
			}
			s, e := profile(mode, node, nil)
			if e != nil {
				t.Fatal(e)
			}
			defer s.Close()
			udpTarget := M.ParseSocksaddr(remote.LocalAddr().String())
			tcpTarget := M.ParseSocksaddr(tlsServer.Listener.Addr().String())
			if mode == 1 {
				temp, e := s.fake.Create(domain, false)
				if e != nil {
					t.Fatal(e)
				}
				tcpTarget = M.SocksaddrFrom(temp, 443)
				udpTarget = tcpTarget
			}
			for i := range 20 {
				o := newObserver("connection", mode, 1, 44)
				s.observer = o
				s.reportCapability()
				if (o.flags()&16 != 0) != (mode == 1) {
					t.Fatal("wrong protocol declaration")
				}
				initial := silentPackets.Load()
				udpFront := &localQUICIngress{front: localDatagram(t), dst: udpTarget}
				closed := make(chan error, 1)
				go s.NewPacketConnectionEx(context.Background(), udpFront, M.ParseSocksaddr("172.19.0.1:32010"), udpTarget, func(e error) { closed <- e })
				transport := &http3.Transport{TLSClientConfig: tlsServer.Client().Transport.(*http.Transport).TLSClientConfig.Clone()}
				timeout := 300 * time.Millisecond
				if scenario == "h3" {
					timeout = 3 * time.Second
				}
				client := &http.Client{Transport: transport, Timeout: timeout}
				begin := time.Now()
				h3resp, h3err := client.Get("https://" + udpFront.LocalAddr().String() + "/")
				h3ms := time.Since(begin).Milliseconds()
				if h3resp != nil {
					h3resp.Body.Close()
				}
				transport.Close()
				udpFront.Close()
				select {
				case <-closed:
				case <-time.After(3 * time.Second):
					t.Fatal("UDP close not delivered")
				}
				var udp sample
				for len(o.queue) > 0 {
					udp = <-o.queue
				}
				if udp.event == nil || udp.event.proto != "udp" {
					t.Fatal("missing UDP observation")
				}
				if scenario == "h3" {
					if h3err != nil || h3resp.ProtoMajor != 3 || h3resp.StatusCode != 204 || udp.up <= 0 || udp.down <= 0 || quicGets.Load() != int32(i+1) || tlsGets.Load() != 0 {
						t.Fatal("HTTP/3", h3err, udp.up, udp.down, quicGets.Load())
					}
					t.Logf("scenario=%s round=%d h3=204 elapsedMs=%d udpUp=%d udpDown=%d tcp=0", scenario, i, h3ms, udp.up, udp.down)
					continue
				}
				if h3err == nil || udp.down != 0 || o.flags()&4 != 0 || quicGets.Load() != 0 {
					t.Fatal("unexpected UDP success")
				}
				if scenario == "silent" && (udp.up == 0 || silentPackets.Load() == initial) {
					t.Fatal("QUIC packet never reached the silent endpoint", udp.up, udp.down, silentPackets.Load(), initial, h3err)
				}
				complete := make(chan error, 1)
				tr := &http.Transport{DisableKeepAlives: true, TLSClientConfig: tlsServer.Client().Transport.(*http.Transport).TLSClientConfig.Clone(), DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
					c, peer := net.Pipe()
					go s.NewConnectionEx(context.Background(), peer, M.ParseSocksaddr("172.19.0.1:32011"), tcpTarget, func(e error) { complete <- e })
					return c, nil
				}}
				web := &http.Client{Transport: tr, Timeout: 3 * time.Second}
				response, e := web.Get(tlsServer.URL)
				if e != nil {
					t.Fatal(e)
				}
				response.Body.Close()
				tr.CloseIdleConnections()
				select {
				case <-complete:
				case <-time.After(3 * time.Second):
					t.Fatal("TCP remained open")
				}
				var tcp sample
				for len(o.queue) > 0 {
					tcp = <-o.queue
				}
				if response.StatusCode != 204 || response.ProtoMajor != 1 || tlsGets.Load() != int32(i+1) || tcp.event == nil || tcp.event.proto != "tcp" || udp.event.path != tcp.event.path || tcp.up == 0 || tcp.down == 0 || o.flags()&12 != 0 {
					t.Fatal("client and kernel results disagree", tcp.up, tcp.down, o.flags())
				}
				if mode == 1 && (o.flags()&17 != 17 || proxyCalls.Load() != int32(i+1)) {
					t.Fatal("proxy path mismatch")
				}
				if o.active.Load() != 0 || s.policy.mode.Load() != int32(mode) {
					t.Fatal("changed route or leak")
				}
				t.Logf("scenario=%s round=%d h3=not-complete elapsedMs=%d udpUp=%d udpDown=%d udpCode=%d tcp=204 tcpDown=%d route=%s flags=%d", scenario, i, h3ms, udp.up, udp.down, udp.code, tcp.down, tcp.event.path, o.flags())
			}
		})
	}
}
