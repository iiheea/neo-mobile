//go:build android && rain_fd_check

package main

// Only compiled into the separate debug test helper. A local socket pair
// replaces the OS TUN. DNS is restricted to a local fake-IP query.
import (
	"fmt"

	"io"
	"os"
)

func init() {
	reportTunFailure = func(stage string, err error) { fmt.Println(stage, err) }
	if len(os.Args) != 2 {
		os.Exit(1)
	}
	c, e := profile(2, nil, []string{"127.0.0.1"})
	if e != nil {
		fmt.Println("invalid")
		os.Exit(2)
	}

	go func() { io.Copy(io.Discard, os.Stdin); os.Exit(0) }()
	serveTun(os.Args[1], "0", c)
	os.Exit(0)
}
