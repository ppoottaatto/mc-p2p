// Command tuberld runs the server side of the tuberl tunnel: it terminates KCP
// on UDP <port> and forwards every byte to the local Minecraft server on TCP
// <port>. Both use the same port by design, which defaults to the Minecraft
// default 25565.
package main

import (
	"bytes"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unicode/utf8"

	rendezvouspkg "github.com/ppoottaatto/tuberl/tunnel/internal/rendezvous"
	"github.com/ppoottaatto/tuberl/tunnel/internal/tunnel"
)

// Version of the forwarder; bumped together with the mod release.
const Version = "1.2.0"

func main() {
	// A text file next to the binary whose name matches it (extension ignored)
	// supplies extra arguments, so a shortcut can be kept free of flags.
	os.Args = append(os.Args, appendSidecarArgs()...)

	var (
		port       = flag.Int("port", 25565, "port used for both the UDP listener and the Minecraft TCP target")
		portUDP    = flag.Int("port-udp", 0, "external UDP port of the tunnel (defaults to -port)")
		portMC     = flag.Int("port-mc", 0, "TCP port of the local Minecraft server (defaults to -port)")
		portTCP    = flag.Int("port-tcp", 0, "also listen on this TCP port and forward raw bytes (disabled when 0)")
		signalPort = flag.Int("signal-port", 0, "serve a raw TCP signalling port (no HTTP) for p2p:{host:port} clients; public MQTT/ntfy are then disabled")
		psk        = flag.String("psk", os.Getenv("TUBERL_PSK"), "shared secret for rendezvous clients (optional)")
		pskOnly    = flag.Bool("psk-only", false, "reject direct clients that cannot present the shared secret")
		proxyProto = flag.Bool("proxy-protocol", false, "send a PROXY protocol header with the address the client reported, so the Minecraft server sees the player instead of 127.0.0.1")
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

	logger := log.New(os.Stdout, "tuberld ", log.LstdFlags|log.Lmicroseconds)

	if *showVer {
		fmt.Println("tuberld " + Version)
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
	logger.Printf("tuberld %s starting", Version)

	if *checkPsk {
		os.Exit(runCheck(*psk, splitList(*rendezvous), 6*time.Second, logger))
	}

	if *port <= 0 || *port > 65535 {
		logger.Fatalf("invalid port %d", *port)
	}
	if *portUDP < 0 || *portUDP > 65535 {
		logger.Fatalf("invalid -port-udp %d", *portUDP)
	}
	if *portMC < 0 || *portMC > 65535 {
		logger.Fatalf("invalid -port-mc %d", *portMC)
	}
	if *portTCP < 0 || *portTCP > 65535 {
		logger.Fatalf("invalid -port-tcp %d", *portTCP)
	}

	// -port-udp / -port-mc override -port; whatever is not given keeps -port.
	udpPort := *port
	if *portUDP > 0 {
		udpPort = *portUDP
	}
	mcPort := *port
	if *portMC > 0 {
		mcPort = *portMC
	}
	if *pskOnly && *psk == "" {
		logger.Fatal("-psk-only needs -psk")
	}

	listenAddr := fmt.Sprintf(":%d", udpPort)
	targetAddr := fmt.Sprintf("127.0.0.1:%d", mcPort)
	logger.Printf("udp %d -> minecraft 127.0.0.1:%d", udpPort, mcPort)
	if *portTCP > 0 {
		logger.Printf("tcp %d -> minecraft 127.0.0.1:%d (raw forward)", *portTCP, mcPort)
		go forwardTCP(fmt.Sprintf(":%d", *portTCP), targetAddr, logger)
	}
	servers := splitList(*stunList)

	rendezvousSpec := *rendezvous
	if *signalPort > 0 {
		if *signalPort > 65535 {
			logger.Fatalf("invalid -signal-port %d", *signalPort)
		}
		signal := rendezvouspkg.NewSignalServer(fmt.Sprintf(":%d", *signalPort), logger)
		go func() {
			if err := signal.Run(); err != nil {
				logger.Printf("signalling stopped: %v", err)
			}
		}()
		// 鑷缓淇′护鍚敤鍚庝笉鍐嶆壘鍏叡 MQTT / ntfy
		rendezvousSpec = fmt.Sprintf("signal://127.0.0.1:%d", *signalPort)
		logger.Printf("self-hosted signalling on tcp %d (raw frames, no HTTP)", *signalPort)
	}
	if *psk == "" && *signalPort == 0 {
		// The public transports derive their topic from the secret, so without
		// one there is nothing to derive. A self-hosted signalling port has a
		// fixed topic and must keep working without a secret.
		rendezvousSpec = "off"
		logger.Print("no shared secret: direct (anonymous) clients only, rendezvous disabled")
	}

	srv := tunnel.NewServer(tunnel.Config{
		Listen:          listenAddr,
		Target:          targetAddr,
		PSK:             *psk,
		PSKOnly:         *pskOnly,
		ProxyProtocol:   *proxyProto,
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

	if err := srv.Run(); err != nil {
		logger.Fatal(err)
	}
}

// forwardTCP accepts plain TCP connections and relays them byte for byte to the
// Minecraft server. No PROXY protocol, no address rewriting: identical to what a
// player would get from connecting directly.
func forwardTCP(listenAddr, targetAddr string, logger *log.Logger) {
	listener, err := net.Listen("tcp", listenAddr)
	if err != nil {
		logger.Printf("tcp forward disabled: %v", err)
		return
	}
	for {
		conn, err := listener.Accept()
		if err != nil {
			logger.Printf("tcp accept: %v", err)
			return
		}
		go func(client net.Conn) {
			defer client.Close()
			backend, err := net.DialTimeout("tcp", targetAddr, 10*time.Second)
			if err != nil {
				logger.Printf("tcp dial %s: %v", targetAddr, err)
				return
			}
			defer backend.Close()
			done := make(chan struct{}, 2)
			go func() { _, _ = io.Copy(backend, client); done <- struct{}{} }()
			go func() { _, _ = io.Copy(client, backend); done <- struct{}{} }()
			<-done
		}(conn)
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

// appendSidecarArgs reads the arguments from a text file whose name matches the
// executable, ignoring the extension: tuberld.exe looks for tuberld.txt,
// tuberld.conf, tuberld (or any other stem that equals "tuberld").
//
// It only acts when exactly one such file exists and it looks like text; anything
// else means no extra arguments. Whatever the file contains is appended to the
// real command line, so a malformed flag fails exactly as if it had been typed.
func appendSidecarArgs() []string {
	self, err := os.Executable()
	if err != nil {
		return nil
	}
	selfName := filepath.Base(self)
	stem := strings.TrimSuffix(selfName, filepath.Ext(selfName))

	// Look next to the executable: double clicking in Explorer starts us there,
	// while a shortcut or a service may set a different working directory.
	dir := filepath.Dir(self)
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil
	}
	matches := make([]string, 0, 2)
	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		name := entry.Name()
		if strings.EqualFold(name, selfName) {
			continue
		}
		if !strings.EqualFold(strings.TrimSuffix(name, filepath.Ext(name)), stem) {
			continue
		}
		// Logs, backups and binaries share the stem but never carry arguments.
		switch strings.ToLower(filepath.Ext(name)) {
		case ".log", ".exe", ".dll", ".sys", ".old", ".bak", ".tmp", ".syso":
			continue
		}
		matches = append(matches, name)
	}
	if len(matches) != 1 {
		return nil
	}

	data, err := os.ReadFile(filepath.Join(dir, matches[0]))
	if err != nil || len(data) > 64*1024 {
		return nil
	}
	if bytes.IndexByte(data, 0) >= 0 || !utf8.Valid(data) {
		return nil // not text
	}
	return splitArgs(string(data))
}

// splitArgs splits a text file into arguments: whitespace separates them, single
// or double quotes group a value and support no escapes inside.
func splitArgs(text string) []string {
	var (
		args    []string
		current strings.Builder
		quote   rune
		started bool
	)
	flush := func() {
		if started {
			args = append(args, current.String())
			current.Reset()
			started = false
		}
	}
	for _, r := range text {
		switch {
		case quote != 0:
			if r == quote {
				quote = 0
				continue
			}
			current.WriteRune(r)
		case r == '"' || r == '\'':
			quote = r
			started = true
		case r == ' ' || r == '\t' || r == '\r' || r == '\n':
			flush()
		default:
			current.WriteRune(r)
			started = true
		}
	}
	flush()
	return args
}
