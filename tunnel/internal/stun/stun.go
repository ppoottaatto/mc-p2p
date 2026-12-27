// Package stun implements the small subset of RFC 5389 needed to learn the
// public address of a UDP socket: a plain Binding Request and XOR-MAPPED-ADDRESS
// parsing.
package stun

import (
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"time"
)

const (
	magicCookie    uint32 = 0x2112A442
	bindingRequest uint16 = 0x0001
	bindingSuccess uint16 = 0x0101

	attrMappedAddress    uint16 = 0x0001
	attrXORMappedAddress uint16 = 0x0020
)

// Servers are the public STUN endpoints tried in order by the mod and the
// tunnel (Xiaomi, Bilibili, Cloudflare).
var Servers = []string{
	"stun.miwifi.com:3478",
	"stun.chat.bilibili.com:3478",
	"stun.cloudflare.com:3478",
}

// Discover sends a binding request from conn and returns the reflexive
// address. The socket must not be read by anybody else while this runs; the
// read deadline it sets is cleared again before returning so that the caller
// can keep using the socket for the tunnel itself.
func Discover(conn *net.UDPConn, server string, timeout time.Duration) (*net.UDPAddr, error) {
	defer conn.SetReadDeadline(time.Time{})

	raddr, err := net.ResolveUDPAddr("udp", server)
	if err != nil {
		return nil, err
	}

	var txid [12]byte
	if _, err := rand.Read(txid[:]); err != nil {
		return nil, err
	}

	req := make([]byte, 20)
	binary.BigEndian.PutUint16(req[0:], bindingRequest)
	binary.BigEndian.PutUint16(req[2:], 0)
	binary.BigEndian.PutUint32(req[4:], magicCookie)
	copy(req[8:], txid[:])

	if _, err := conn.WriteToUDP(req, raddr); err != nil {
		return nil, err
	}

	deadline := time.Now().Add(timeout)
	buf := make([]byte, 1500)
	for {
		remaining := time.Until(deadline)
		if remaining <= 0 {
			return nil, fmt.Errorf("stun: timeout talking to %s", server)
		}
		if err := conn.SetReadDeadline(time.Now().Add(remaining)); err != nil {
			return nil, err
		}
		n, from, err := conn.ReadFromUDP(buf)
		if err != nil {
			var ne net.Error
			if errors.As(err, &ne) && ne.Timeout() {
				return nil, fmt.Errorf("stun: timeout talking to %s", server)
			}
			return nil, err
		}
		if from.Port != raddr.Port || !from.IP.Equal(raddr.IP) {
			continue // stray packet, not our STUN server
		}
		addr, err := parseResponse(buf[:n], txid)
		if err != nil {
			continue
		}
		return addr, nil
	}
}

func parseResponse(b []byte, txid [12]byte) (*net.UDPAddr, error) {
	if len(b) < 20 {
		return nil, errors.New("stun: short response")
	}
	if binary.BigEndian.Uint16(b[0:]) != bindingSuccess {
		return nil, fmt.Errorf("stun: unexpected message type %#x", binary.BigEndian.Uint16(b[0:]))
	}
	if binary.BigEndian.Uint32(b[4:]) != magicCookie {
		return nil, errors.New("stun: bad cookie")
	}
	if string(b[8:20]) != string(txid[:]) {
		return nil, errors.New("stun: transaction mismatch")
	}
	length := int(binary.BigEndian.Uint16(b[2:]))
	if 20+length > len(b) {
		return nil, errors.New("stun: truncated attributes")
	}
	attrs := b[20 : 20+length]

	for len(attrs) >= 4 {
		typ := binary.BigEndian.Uint16(attrs[0:])
		alen := int(binary.BigEndian.Uint16(attrs[2:]))
		if 4+alen > len(attrs) {
			return nil, errors.New("stun: truncated attribute")
		}
		val := attrs[4 : 4+alen]
		switch typ {
		case attrXORMappedAddress:
			return parseAddress(val, true)
		case attrMappedAddress:
			return parseAddress(val, false)
		}
		// attributes are padded to 4 bytes
		pad := (4 - alen%4) % 4
		if 4+alen+pad > len(attrs) {
			return nil, errors.New("stun: bad padding")
		}
		attrs = attrs[4+alen+pad:]
	}
	return nil, errors.New("stun: no mapped address in response")
}

func parseAddress(val []byte, xor bool) (*net.UDPAddr, error) {
	if len(val) < 4 {
		return nil, errors.New("stun: short address")
	}
	family := val[1]
	port := binary.BigEndian.Uint16(val[2:])
	ip := make(net.IP, 0, 16)
	switch family {
	case 0x01: // IPv4
		if len(val) < 8 {
			return nil, errors.New("stun: short ipv4 address")
		}
		ip = append(ip, val[4:8]...)
		if xor {
			port ^= uint16(magicCookie >> 16)
			magic := make([]byte, 4)
			binary.BigEndian.PutUint32(magic, magicCookie)
			for i := 0; i < 4; i++ {
				ip[i] ^= magic[i]
			}
		}
	case 0x02: // IPv6
		if len(val) < 20 {
			return nil, errors.New("stun: short ipv6 address")
		}
		ip = append(ip, val[4:20]...)
		if xor {
			port ^= uint16(magicCookie >> 16)
			magic := make([]byte, 16)
			binary.BigEndian.PutUint32(magic[0:], magicCookie)
			// the remaining 12 bytes are the transaction id, which we do not
			// have here; IPv6 STUN servers are not used by this project.
			for i := 0; i < 16; i++ {
				ip[i] ^= magic[i]
			}
		}
	default:
		return nil, fmt.Errorf("stun: unsupported family %d", family)
	}
	return &net.UDPAddr{IP: ip, Port: int(port)}, nil
}
