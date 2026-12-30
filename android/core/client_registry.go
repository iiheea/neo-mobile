package main

import (
	"context"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/adapter/certificate"
	endpoints "github.com/sagernet/sing-box/adapter/endpoint"
	"github.com/sagernet/sing-box/adapter/inbound"
	out "github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/adapter/service"
	"github.com/sagernet/sing-box/dns"
	dnstransport "github.com/sagernet/sing-box/dns/transport"
	"github.com/sagernet/sing-box/protocol/anytls"
	"github.com/sagernet/sing-box/protocol/direct"
	"github.com/sagernet/sing-box/protocol/http"
	"github.com/sagernet/sing-box/protocol/shadowsocks"
	"github.com/sagernet/sing-box/protocol/socks"
	"github.com/sagernet/sing-box/protocol/trojan"
	"github.com/sagernet/sing-box/protocol/vless"
	"github.com/sagernet/sing-box/protocol/vmess"
)

// Only buildBoxAt constructs a box. Android owns the TUN. Rain never
// imports an arbitrary server configuration, listeners or control services.
// Keep the list in sync with nodes.go and TestBoxProtocolImports.
func withPhysicalDNS(ctx context.Context) context.Context {
	routes := out.NewRegistry()
	direct.RegisterOutbound(routes)
	http.RegisterOutbound(routes)
	socks.RegisterOutbound(routes)
	anytls.RegisterOutbound(routes)
	shadowsocks.RegisterOutbound(routes)
	trojan.RegisterOutbound(routes)
	vless.RegisterOutbound(routes)
	vmess.RegisterOutbound(routes)
	registerClientQUIC(routes)
	resolvers := dns.NewTransportRegistry()
	dns.RegisterTransport(resolvers, physicalType, newPhysicalTransport)
	dnstransport.RegisterHTTPS(resolvers)

	return box.Context(ctx, inbound.NewRegistry(), routes, endpoints.NewRegistry(),
		resolvers, service.NewRegistry(), certificate.NewRegistry())
}
