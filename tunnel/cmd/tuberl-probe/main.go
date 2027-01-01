// Command tuberl-probe exercises the rendezvous transports: it announces a fake
// client endpoint and waits for the tunnel to answer. Useful for checking which
// transports are reachable from a given network.
package main

import (
	"flag"
	"fmt"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/ppoottaatto/tuberl/tunnel/internal/rendezvous"
)

func main() {
	spec := flag.String("rendezvous", "mqtt://broker.emqx.io:1883", "transport spec")
	psk := flag.String("psk", os.Getenv("TUBERL_PSK"), "shared secret")
	wait := flag.Duration("wait", 20*time.Second, "how long to wait for an answer")
	flag.Parse()

	if *psk == "" {
		fmt.Println("a shared secret is required: -psk or TUBERL_PSK")
		os.Exit(2)
	}

	transport, err := rendezvous.Open(*spec, *psk)
	if err != nil {
		fmt.Printf("open: %v\n", err)
		os.Exit(1)
	}
	if transport == nil {
		fmt.Println("transport disabled")
		os.Exit(2)
	}
	fmt.Printf("using %s\n", transport.Name())
	transport.Start()
	defer transport.Close()

	stop := make(chan os.Signal, 1)
	signal.Notify(stop, os.Interrupt, syscall.SIGTERM)

	deadline := time.After(*wait)
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()

	publish := func() {
		if err := transport.Publish("cli", "127.0.0.1:9", "", ""); err != nil {
			fmt.Printf("publish: %v\n", err)
		}
	}
	publish()

	for {
		select {
		case msg := <-transport.Messages():
			if strings.EqualFold(msg.Role, "srv") {
				if msg.Endpoint6 != "" {
					fmt.Printf("RECEIVED %s %s (ipv6 %s)\n", msg.Role, msg.Endpoint, msg.Endpoint6)
				} else {
					fmt.Printf("RECEIVED %s %s\n", msg.Role, msg.Endpoint)
				}
				return
			}
		case <-ticker.C:
			publish()
		case <-deadline:
			fmt.Println("TIMEOUT")
			os.Exit(1)
		case <-stop:
			return
		}
	}
}
