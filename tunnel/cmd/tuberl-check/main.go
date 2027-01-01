// Command tuberl-check tells you whether hole punching can work from this network,
// and whether a direct IPv6 path exists.
//
// It asks two different STUN servers for the mapping of the *same* local UDP
// socket and compares the answers. That comparison measures the property that
// actually decides whether two NATed peers can meet:
//
//	cone          the external port does not depend on the destination
//	              -> punching works, and so does a CGNAT in between
//	symmetric     every destination gets a different external port
//	              -> punching cannot work, no matter how many STUN servers
//
// It also reports whether you are behind NAT at all, whether the first hop
// looks like carrier grade NAT, and whether this host has a public IPv6
// address (which needs no punching at all).
package main

import (
	"flag"
	"fmt"
	"net"
	"os"
	"strings"
	"time"

	"github.com/ppoottaatto/tuberl/tunnel/internal/netutil"
	"github.com/ppoottaatto/tuberl/tunnel/internal/stun"
)

func main() {
	servers := flag.String("stun", strings.Join(stun.Servers, ","), "comma separated STUN servers (two is enough)")
	timeout := flag.Duration("timeout", 3*time.Second, "per server timeout")
	flag.Parse()

	list := split(*servers)
	if len(list) < 2 {
		fmt.Println("at least two STUN servers are needed to tell cone from symmetric")
		os.Exit(2)
	}

	locals := localAddresses()
	fmt.Println("local addresses:")
	for _, ip := range locals {
		fmt.Printf("  %s  (%s)\n", ip, describe(ip))
	}

	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4zero})
	if err != nil {
		fmt.Printf("cannot open a UDP socket: %v\n", err)
		os.Exit(1)
	}
	defer conn.Close()
	fmt.Printf("probe socket: %s\n\n", conn.LocalAddr())

	type probe struct {
		server   string
		endpoint *net.UDPAddr
	}
	// Public STUN servers are flaky; keep trying until two of them answered.
	results := make([]probe, 0, 2)
	for _, server := range list {
		if len(results) >= 2 {
			break
		}
		var addr *net.UDPAddr
		var err error
		for attempt := 0; attempt < 2; attempt++ {
			addr, err = stun.Discover(conn, server, *timeout)
			if err == nil {
				break
			}
		}
		if err != nil {
			fmt.Printf("%-34s -> failed: %v\n", server, err)
			continue
		}
		results = append(results, probe{server: server, endpoint: addr})
		fmt.Printf("%-34s -> %s\n", server, addr)
	}

	if len(results) == 0 {
		fmt.Println("\nno STUN server answered; the network blocks UDP 3478 or DNS is broken")
		os.Exit(1)
	}
	if len(results) < 2 {
		fmt.Println("\nonly one server answered, cannot classify the NAT")
		os.Exit(1)
	}

	a, b := results[0].endpoint, results[1].endpoint
	fmt.Println()
	switch {
	case !a.IP.Equal(b.IP):
		fmt.Println("mapping behaviour : symmetric-ish (different public IP per destination)")
		fmt.Println("verdict           : 打洞基本会失败 / punching will most likely fail")
		os.Exit(1)
	case a.Port != b.Port:
		fmt.Println("mapping behaviour : address-dependent (same IP, different public port)")
		fmt.Println("verdict           : 打洞会失败 / punching will fail (symmetric NAT)")
		os.Exit(1)
	default:
		fmt.Println("mapping behaviour : endpoint-independent (cone)")
		fmt.Println("verdict           : 打洞可行 / punching should work")
	}

	behindNAT := true
	for _, ip := range locals {
		if ip.Equal(a.IP) {
			behindNAT = false
		}
	}
	fmt.Printf("behind NAT        : %v\n", behindNAT)
	if isCGNAT(locals) {
		fmt.Println("carrier grade NAT : yes (a local address is in 100.64.0.0/10)")
		fmt.Println("                    that is fine for punching as long as the mapping is cone type,")
		fmt.Println("                    which is exactly what this check measured")
	} else {
		fmt.Println("carrier grade NAT : not detected from the first hop")
	}
	fmt.Printf("public endpoint   : %s\n", a)

	if ip6 := netutil.GlobalIPv6(); ip6 != nil {
		fmt.Printf("public ipv6       : %s\n", ip6)
		fmt.Println("                    IPv6 has no NAT: clients try it first and punch only if the")
		fmt.Println("                    router firewall filters inbound packets")
	} else {
		fmt.Println("public ipv6       : none (IPv4 punching only)")
	}
}

func split(s string) []string {
	out := make([]string, 0, 4)
	for _, part := range strings.Split(s, ",") {
		part = strings.TrimSpace(part)
		if part != "" {
			out = append(out, part)
		}
	}
	return out
}

func localAddresses() []net.IP {
	var out []net.IP
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return out
	}
	for _, addr := range addrs {
		if ipnet, ok := addr.(*net.IPNet); ok && !ipnet.IP.IsLoopback() {
			if ip4 := ipnet.IP.To4(); ip4 != nil {
				out = append(out, ip4)
			}
		}
	}
	return out
}

func describe(ip net.IP) string {
	switch {
	case isCGNAT([]net.IP{ip}):
		return "carrier grade NAT (100.64.0.0/10)"
	case ip.IsPrivate():
		return "private (home router LAN)"
	default:
		return "public"
	}
}

func isCGNAT(ips []net.IP) bool {
	_, cgnat, _ := net.ParseCIDR("100.64.0.0/10")
	for _, ip := range ips {
		if cgnat.Contains(ip) {
			return true
		}
	}
	return false
}
