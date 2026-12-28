// Package netutil holds small network helpers shared by the tunnel.
package netutil

import (
	"net"
	"strconv"
)

// GlobalIPv6 returns the first global unicast IPv6 address of this host, or nil
// when the host has no public IPv6.
//
// Only 2000::/3 is considered: link local, loopback and unique local addresses
// (fc00::/7) cannot be reached from the internet, and a host that only has
// those behaves exactly like an IPv4-only host.
func GlobalIPv6() net.IP {
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return nil
	}
	for _, addr := range addrs {
		ipnet, ok := addr.(*net.IPNet)
		if !ok {
			continue
		}
		ip := ipnet.IP.To16()
		if ip == nil || ip.To4() != nil {
			continue
		}
		if ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsPrivate() {
			continue
		}
		// 2000::/3, the range the RIRs hand out for global unicast.
		if ip[0]&0xe0 != 0x20 {
			continue
		}
		return ip
	}
	return nil
}

// EndpointOf formats an address as host:port, bracketing IPv6 literals.
func EndpointOf(ip net.IP, port int) string {
	return net.JoinHostPort(ip.String(), strconv.Itoa(port))
}
