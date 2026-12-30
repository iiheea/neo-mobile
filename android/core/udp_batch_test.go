package main

import (
	"errors"
	"fmt"
	"github.com/sagernet/sing/common/buf"
	B "github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type willingBatch struct {
	*loopApp
	entered chan struct{}
	proceed chan struct{}
	reject  bool
}

func (s *willingBatch) WritePacketBatch(v []*buf.Buffer, d []M.Socksaddr) error {
	return s.WriteConnectedPacketBatch(v)
}
func (s *willingBatch) WriteConnectedPacketBatch(v []*buf.Buffer) error {
	s.entered <- struct{}{}
	<-s.proceed
	buf.ReleaseMulti(v)
	if s.reject {
		return net.ErrClosed
	}
	return nil
}
func TestUDPBatchSettlement(t *testing.T) {
	for _, connected := range []bool{true, false} {
		for _, reject := range []bool{true, false} {
			for round := range 100 {
				a := &willingBatch{entered: make(chan struct{}, 4), proceed: make(chan struct{}), reject: reject}
				count, ends := atomic.Int64{}, atomic.Int64{}
				terminal := make(chan int64, 2)
				seen := errors.New("original")
				wrap := &packetDelivery{PacketConn: B.NewCounterPacketConn(a, nil, []N.CountFunc{func(n int64) { count.Add(n) }}), done: func(e error) {
					if !errors.Is(e, seen) {
						t.Errorf("wrong cause %v", e)
					}
					ends.Add(1)
					terminal <- count.Load()
				}}
				if _, ok := B.CreatePacketBatchWriter(wrap); !ok {
					t.Fatal("no packet writer")
				}
				if _, ok := B.CreateConnectedPacketBatchWriter(wrap); !ok {
					t.Fatal("no connected writer")
				}
				var both sync.WaitGroup
				for range 2 {
					both.Add(1)
					go func() {
						defer both.Done()
						small := func(s string) *buf.Buffer { b := buf.NewSize(32); _, _ = b.WriteString(s); return b }
						v := []*buf.Buffer{small("abc"), small("defg")}
						var e error
						if connected {
							w, _ := B.CreateConnectedPacketBatchWriter(wrap)
							e = w.WriteConnectedPacketBatch(v)
						} else {
							w, _ := B.CreatePacketBatchWriter(wrap)
							e = w.WritePacketBatch(v, []M.Socksaddr{{}, {}})
						}
						if reject != (e != nil) {
							t.Errorf("reject %t, err %v", reject, e)
						}
					}()
				}
				for range 2 {
					select {
					case <-a.entered:
					case <-time.After(time.Second):
						t.Fatal("no write")
					}
				}
				wrap.finish(seen)
				wrap.finish(fmt.Errorf("second"))
				if len(terminal) > 0 {
					t.Fatal("finalized before pending writes")
				}
				close(a.proceed)
				both.Wait()
				want := int64(14)
				if reject {
					want = 0
				}
				if count.Load() != want || ends.Load() != 1 || <-terminal != want {
					t.Fatalf("round %d: count=%v ends=%d", round, count.Load(), ends.Load())
				}
			}
		}
	}
	t.Log("400 pairs of concurrent batch writes; accepted, rejected and duplicate close")
}

type discardPackets struct{ N.PacketConn }

func (p *discardPackets) WritePacket(b *buf.Buffer, d M.Socksaddr) error { return nil }
func BenchmarkUDPPacketDelivery(b *testing.B) {
	for _, enabled := range []bool{false, true} {
		b.Run(fmt.Sprintf("delivery=%t", enabled), func(b *testing.B) {
			var count atomic.Int64
			var conn N.PacketConn = B.NewCounterPacketConn(&discardPackets{}, nil, []N.CountFunc{func(n int64) { count.Add(n) }})
			if enabled {
				conn = &packetDelivery{PacketConn: conn, done: func(error) {}}
			}
			p := buf.NewSize(1320)
			p.Extend(1200)
			defer p.Release()
			b.ReportAllocs()
			b.ResetTimer()
			for range b.N {
				if e := conn.WritePacket(p, M.Socksaddr{}); e != nil {
					b.Fatal(e)
				}
			}
			if count.Load() != int64(b.N)*1200 {
				b.Fatal(count.Load())
			}
		})
	}
}
