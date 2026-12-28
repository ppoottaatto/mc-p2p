// Command mckcp runs the home side of the mc-p2p tunnel: it terminates KCP on
// UDP 26000 and forwards every byte to the local Minecraft server on TCP 26000.
package main

import (
	"flag"
	"log"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/ppoottaatto/mc-p2p/tunnel/internal/tunnel"
)

func main() {
	var (
		listen     = flag.String("listen", ":26000", "UDP address to listen on")
		target     = flag.String("target", "127.0.0.1:26000", "TCP address of the Minecraft server")
		psk        = flag.String("psk", os.Getenv("MCKCP_PSK"), "shared secret (or MCKCP_PSK)")
		stunList   = flag.String("stun", "stun.miwifi.com:3478,stun.chat.bilibili.com:3478,stun.cloudflare.com:3478", "comma separated STUN servers")
		rendezvous = flag.String("rendezvous", "mqtt://broker.emqx.io:1883,mqtt://test.mosquitto.org:1883,https://ntfy.sh", "comma separated rendezvous transports (mqtt://host:1883 or https://ntfy.host), 'off' to disable")
		peer       = flag.String("peer", "", "static peer endpoint to punch (host:port)")
		verbose    = flag.Bool("v", false, "verbose logging")
		idle       = flag.Duration("idle", 90*time.Second, "close sessions idle for this long")
		refresh    = flag.Duration("refresh", 45*time.Second, "re-check the public endpoint this often (dynamic IP / CGNAT)")
	)
	flag.Parse()

	logger := log.New(os.Stdout, "mckcp ", log.LstdFlags|log.Lmicroseconds)

	if *psk == "" {
		logger.Fatal("a shared secret is required: -psk or MCKCP_PSK")
	}

	servers := splitList(*stunList)

	srv := tunnel.NewServer(tunnel.Config{
		Listen:          *listen,
		Target:          *target,
		PSK:             *psk,
		STUN:            servers,
		Rendezvous:      *rendezvous,
		Peer:            *peer,
		Verbose:         *verbose,
		IdleTimeout:     *idle,
		RefreshInterval: *refresh,
	}, logger)

	sig := make(chan os.Signal, 1)
	signal.Notify(sig, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-sig
		logger.Print("shutting down")
		srv.Close()
	}()

	logger.Printf("udp %s -> tcp %s", *listen, *target)
	if err := srv.Run(); err != nil {
		logger.Fatal(err)
	}
}

func splitList(s string) []string {
	parts := strings.Split(s, ",")
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		p = strings.TrimSpace(p)
		if p != "" {
			out = append(out, p)
		}
	}
	return out
}
