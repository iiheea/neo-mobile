//go:build !with_quic

package main

import out "github.com/sagernet/sing-box/adapter/outbound"

func registerClientQUIC(*out.Registry) {}
