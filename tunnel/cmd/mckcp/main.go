// Command mckcp runs the server side of the mc-p2p tunnel: it terminates KCP
// on UDP <port> and forwards every byte to the local Minecraft server on TCP
// <port>. Both use the same port by design, which defaults to the Minecraft
// default 25565.
package main

import (
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/ppoottaatto/mc-p2p/tunnel/internal/tunnel"
)

// Version of the forwarder; bumped together with the mod release.
const Version = "1.0.1"

func main() {
	var (
		port       = flag.Int("port", 25565, "port used for both the UDP listener and the TCP target")
		psk        = flag.String("psk", os.Getenv("MCKCP_PSK"), "shared secret for rendezvous clients (optional)")
		pskOnly    = flag.Bool("psk-only", false, "reject direct clients that cannot present the shared secret")
		stunList   = flag.String("stun", "stun.miwifi.com:3478,stun.chat.bilibili.com:3478,stun.cloudflare.com:3478", "comma separated STUN servers")
		rendezvous = flag.String("rendezvous", "mqtt://broker.emqx.io:1883,mqtt://test.mosquitto.org:1883,https://ntfy.sh", "comma separated rendezvous transports (mqtt://host:1883 or https://ntfy.host), 'off' to disable")
		peer       = flag.String("peer", "", "static peer endpoint to punch (host:port)")
		verbose    = flag.Bool("v", false, "verbose logging")
		idle       = flag.Duration("idle", 90*time.Second, "close sessions idle for this long")
		checkPsk   = flag.Bool("check-psk", false, "only check whether the secret is already used by another server, then exit")
		showVer    = flag.Bool("version", false, "print the version and exit")
		refresh    = flag.Duration("refresh", 45*time.Second, "re-check the public endpoint this often (dynamic IP / CGNAT / IPv6 rotation)")
		logPath    = flag.String("log", "", "append the log to this file as well (useful when running headless)")
	)
	flag.Parse()

	logger := log.New(os.Stdout, "mckcp ", log.LstdFlags|log.Lmicroseconds)

	if *showVer {
		fmt.Println("mckcp " + Version)
		return
	}

	if *logPath != "" {
		file, err := os.OpenFile(*logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
		if err != nil {
			logger.Fatalf("cannot open %s: %v", *logPath, err)
		}
		defer file.Close()
		logger.SetOutput(io.MultiWriter(os.Stdout, file))
	}
	logger.Printf("mckcp %s starting", Version)

	if *checkPsk {
		os.Exit(runCheck(*psk, splitList(*rendezvous), 6*time.Second, logger))
	}

	if *port <= 0 || *port > 65535 {
		logger.Fatalf("invalid port %d", *port)
	}
	if *pskOnly && *psk == "" {
		logger.Fatal("-psk-only needs -psk")
	}

	listenAddr := fmt.Sprintf(":%d", *port)
	targetAddr := fmt.Sprintf("127.0.0.1:%d", *port)
	servers := splitList(*stunList)

	rendezvousSpec := *rendezvous
	if *psk == "" {
		// The rendezvous topic is derived from the secret, so without one there
		// is nothing to derive and anonymous direct clients are the only mode.
		rendezvousSpec = "off"
		logger.Print("no shared secret: direct (anonymous) clients only, rendezvous disabled")
	}

	srv := tunnel.NewServer(tunnel.Config{
		Listen:          listenAddr,
		Target:          targetAddr,
		PSK:             *psk,
		PSKOnly:         *pskOnly,
		STUN:            servers,
		Rendezvous:      rendezvousSpec,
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

	logger.Printf("udp %s -> tcp %s", listenAddr, targetAddr)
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
