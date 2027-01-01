// Command tuberl-client is the reference client side of the tuberl tunnel. The
// Fabric mod embeds the same logic in Java; this binary exists so that the
// tunnel can be exercised end to end from a terminal and from CI.
package main

import (
	"flag"
	"log"
	"os"

	"github.com/ppoottaatto/tuberl/tunnel/internal/tunnel"
)

func main() {
	var (
		server  = flag.String("server", "127.0.0.1:25565", "public endpoint of the home tunnel")
		listen  = flag.String("listen", "127.0.0.1:25566", "local TCP address to expose")
		psk     = flag.String("psk", os.Getenv("TUBERL_PSK"), "shared secret (or TUBERL_PSK); empty means anonymous")
		punch   = flag.Bool("punch", false, "punch the NAT before the handshake")
		verbose = flag.Bool("v", false, "verbose logging")
	)
	flag.Parse()

	logger := log.New(os.Stdout, "tuberl-client ", log.LstdFlags|log.Lmicroseconds)

	err := tunnel.RunBridge(tunnel.ClientConfig{
		Server:  *server,
		PSK:     *psk,
		Punch:   *punch,
		Verbose: *verbose,
	}, *listen, logger)
	if err != nil {
		logger.Fatal(err)
	}
}
