// Package rendezvous lets two peers behind NAT exchange their public UDP
// endpoints. It deliberately supports several interchangeable transports,
// because any single public service can be blocked, rate limited or shut down:
//
//	mqtt://broker.emqx.io:1883      MQTT 3.1.1, retained messages, no quota
//	https://ntfy.sh                 ntfy raw topic, publish on demand
//
// Both derive the topic and the payload key from the shared secret, so the
// channel cannot be discovered and the endpoints cannot be read by the service
// provider.
package rendezvous

import (
	"fmt"
	"strings"
	"time"
)

// DefaultSpecs is the transport list used when none is configured. MQTT comes
// first because public MQTT brokers are reachable from mainland China more
// reliably than ntfy.sh.
var DefaultSpecs = []string{
	"mqtt://broker.emqx.io:1883",
	"mqtt://test.mosquitto.org:1883",
	"https://ntfy.sh",
}

// Open creates one transport from a spec such as "mqtt://host:1883" or
// "https://ntfy.sh". An empty spec or "off" returns nil.
func Open(spec, psk string) (Transport, error) {
	spec = strings.TrimSpace(spec)
	if spec == "" || spec == "off" {
		return nil, nil
	}
	switch {
	case strings.HasPrefix(spec, "mqtt://"):
		return newMQTT(strings.TrimPrefix(spec, "mqtt://"), psk)
	case strings.HasPrefix(spec, "signal://"):
		return newSignal(strings.TrimPrefix(spec, "signal://"), psk), nil
	case strings.HasPrefix(spec, "http://"), strings.HasPrefix(spec, "https://"):
		return newNtfy(spec, psk), nil
	default:
		return nil, fmt.Errorf("rendezvous: unknown transport %q", spec)
	}
}

// OpenAll creates every transport in specs, skipping the ones that cannot be
// set up (for example because the broker refuses the connection).
func OpenAll(specs []string, psk string) []Transport {
	out := make([]Transport, 0, len(specs))
	for _, spec := range specs {
		t, err := Open(spec, psk)
		if err != nil || t == nil {
			continue
		}
		out = append(out, t)
	}
	return out
}

// backoff sleeps with a growing delay, used by the reconnect loops.
func backoff(attempt int) time.Duration {
	d := time.Second << uint(min(attempt, 4))
	if d > 15*time.Second {
		d = 15 * time.Second
	}
	return d
}
