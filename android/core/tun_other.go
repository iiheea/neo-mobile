//go:build !android

package main

// Host builds run parser and loopback transport tests only.
func ownPool() (func(), error)          { return func() {}, nil }
func serveTun(string, string, *session) { panic("VpnService is only available on Android") }
