//go:build with_quic

package main

import (
	out "github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/protocol/hysteria"
	"github.com/sagernet/sing-box/protocol/hysteria2"
	"github.com/sagernet/sing-box/protocol/tuic"
	_ "github.com/sagernet/sing-box/transport/v2rayquic"
)

func registerClientQUIC(routes *out.Registry) {
	hysteria.RegisterOutbound(routes)
	hysteria2.RegisterOutbound(routes)
	tuic.RegisterOutbound(routes)
}
