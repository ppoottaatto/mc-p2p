package netutil

import (
	"net"
	"testing"
)

func TestEndpointOfBracketsIPv6(t *testing.T) {
	cases := []struct {
		ip   string
		port int
		want string
	}{
		{"203.0.113.7", 26000, "203.0.113.7:26000"},
		{"2408:8215:3c1b:2331::1", 26000, "[2408:8215:3c1b:2331::1]:26000"},
	}
	for _, c := range cases {
		got := EndpointOf(net.ParseIP(c.ip), c.port)
		if got != c.want {
			t.Fatalf("EndpointOf(%s) = %q, want %q", c.ip, got, c.want)
		}
		// and it must round trip through the parser the tunnel uses
		if _, err := net.ResolveUDPAddr("udp", got); err != nil {
			t.Fatalf("ResolveUDPAddr(%q): %v", got, err)
		}
	}
}

func TestGlobalIPv6IsRoutable(t *testing.T) {
	ip := GlobalIPv6()
	if ip == nil {
		t.Skip("no global IPv6 on this host")
	}
	if ip.To4() != nil {
		t.Fatalf("returned an IPv4 address: %v", ip)
	}
	if ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip.IsPrivate() {
		t.Fatalf("returned a non routable address: %v", ip)
	}
	if ip[0]&0xe0 != 0x20 {
		t.Fatalf("returned an address outside 2000::/3: %v", ip)
	}
}
