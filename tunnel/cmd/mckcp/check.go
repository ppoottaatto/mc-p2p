package main

import (
	"fmt"
	"log"
	"time"

	"github.com/ppoottaatto/mc-p2p/tunnel/internal/rendezvous"
)

// masked hides the host part of an endpoint, like the tunnel logs do.\nfunc masked(endpoint string) string {\n	i := strings.LastIndex(endpoint, ":")\n	if i < 0 {\n		return "?"\n	}\n	host, port := endpoint[:i], endpoint[i+1:]\n	if ip := net.ParseIP(strings.Trim(host, "[]")); ip != nil {\n		if ip4 := ip.To4(); ip4 != nil {\n			return fmt.Sprintf("%d.%d.%d.x:%s", ip4[0], ip4[1], ip4[2], port)\n		}\n		if len(host) > 6 {\n			return host[:6] + "**:…"\n		}\n	}\n	return endpoint\n}\n\n// probeEndpoint is a placeholder: the check only needs somebody to answer, the
// address it carries is never used.
const probeEndpoint = "127.0.0.1:9"

// runCheck asks the rendezvous whether any server already answers on this
// secret, and returns 0 when the secret is free, 3 when it is in use.
//
// Two servers that share a secret also share a rendezvous topic, so clients
// would get answers from both and could be sent to the wrong machine. That is
// worth knowing before the tunnel is started.
func runCheck(psk string, specs []string, window time.Duration, logger *log.Logger) int {
	if psk == "" {
		logger.Print("-check-psk needs -psk")
		return 2
	}
	transports := rendezvous.OpenAll(specs, psk)
	if len(transports) == 0 {
		logger.Print("no rendezvous transport could be opened")
		return 2
	}

	logger.Printf("asking %d transport(s) whether this secret is in use ...", len(transports))

	messages := make(chan rendezvous.Message, 64)
	for _, transport := range transports {
		transport.Start()
		defer transport.Close()
		current := transport
		go func() {
			for msg := range current.Messages() {
				messages <- msg
			}
		}()
	}

	// Ask once now and once more halfway through: a tunnel only answers when it
	// sees a request, and a single lost message would look like a free secret.
	probe := func() {
		for _, transport := range transports {
			// A fresh instance id per probe keeps the payload well formed; the
			// value is irrelevant for a "cli" announcement.
			_ = transport.Publish("cli", probeEndpoint, "", "check")
		}
	}
	probe()

	deadline := time.Now().Add(window)
	reprobe := time.NewTicker(window / 3)
	defer reprobe.Stop()

	type answer struct {
		endpoint string
		instance string
	}
	seen := make(map[string]answer)
	order := make([]string, 0, 4)

	for time.Now().Before(deadline) {
		select {
		case msg := <-messages:
			if msg.Role != "srv" {
				continue
			}
			// Only a live server answers a probe with a fresh timestamp; a
			// retained message from a stopped one is old and must not count.
			if msg.Stamp > 0 && time.Since(time.UnixMilli(msg.Stamp)) > time.Minute {
				continue
			}
			key := msg.Instance
			if key == "" {
				key = msg.Endpoint
			}
			if _, ok := seen[key]; !ok {
				seen[key] = answer{endpoint: msg.Endpoint, instance: msg.Instance}
				order = append(order, key)
			}
		case <-reprobe.C:
			probe()
		}
	}

	if len(order) == 0 {
		fmt.Println("secret is FREE: no server answered on this secret")
		return 0
	}

	fmt.Printf("secret is ALREADY IN USE by %d server(s):\n", len(order))
	for i, key := range order {
		entry := seen[key]
		if entry.instance == "" {
			fmt.Printf("  %d. %s (older peer without an instance id)\n", i+1, entry.endpoint)
		} else {
			fmt.Printf("  %d. %s (instance %s)\n", i+1, entry.endpoint, entry.instance)
		}
	}
	fmt.Println("Two servers sharing a secret share a rendezvous topic, so clients may be sent to the")
	fmt.Println("wrong machine. Use a unique -psk.")
	return 3
}
