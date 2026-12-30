package main

import (
	"sync"

	"github.com/sagernet/sing/common/buf"
	B "github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

// The two packet relays finish independently. The upload side may close
// immediately after the app sees a reply, before WritePacket returns and
// the successful write reaches the counters. Defer only the final callback
// in that window. Never hold a lock during a write or block router close.
type packetDelivery struct {
	N.PacketConn
	mu      sync.Mutex
	writing int
	ended   bool
	cause   error
	done    N.CloseHandlerFunc
}

func (c *packetDelivery) Upstream() any           { return c.PacketConn }
func (c *packetDelivery) ReaderReplaceable() bool { return true }
func (c *packetDelivery) begin() {
	c.mu.Lock()
	c.writing++
	c.mu.Unlock()
}
func (c *packetDelivery) sent() {
	c.mu.Lock()
	c.writing--
	c.flushLocked()
}
func (c *packetDelivery) finish(err error) {
	c.mu.Lock()
	if !c.ended {
		c.ended = true
		c.cause = err
	}
	c.flushLocked()
}
func (c *packetDelivery) flushLocked() {
	if c.writing > 0 || !c.ended || c.done == nil {
		c.mu.Unlock()
		return
	}
	callback, err := c.done, c.cause
	c.done = nil
	c.mu.Unlock()
	callback(err)
}
func (c *packetDelivery) WritePacket(b *buf.Buffer, dst M.Socksaddr) error {
	c.begin()
	defer c.sent()
	return c.PacketConn.WritePacket(b, dst)
}
func (c *packetDelivery) CreatePacketBatchWriter() (N.PacketBatchWriter, bool) {
	writer, ok := B.CreatePacketBatchWriter(c.PacketConn)
	if !ok {
		return nil, false
	}
	return &deliveryBatch{writer, c}, true
}

type deliveryBatch struct {
	writer N.PacketBatchWriter
	owner  *packetDelivery
}

func (b *deliveryBatch) WritePacketBatch(p []*buf.Buffer, dst []M.Socksaddr) error {
	b.owner.begin()
	defer b.owner.sent()
	return b.writer.WritePacketBatch(p, dst)
}
func (c *packetDelivery) CreateConnectedPacketBatchWriter() (N.ConnectedPacketBatchWriter, bool) {
	writer, ok := B.CreateConnectedPacketBatchWriter(c.PacketConn)
	if !ok {
		return nil, false
	}
	return &deliveryConnected{writer, c}, true
}

type deliveryConnected struct {
	writer N.ConnectedPacketBatchWriter
	owner  *packetDelivery
}

func (b *deliveryConnected) WriteConnectedPacketBatch(p []*buf.Buffer) error {
	b.owner.begin()
	defer b.owner.sent()
	return b.writer.WriteConnectedPacketBatch(p)
}
