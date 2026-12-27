package stun

import (
	"encoding/binary"
	"net"
	"testing"
	"time"
)

// startFakeSTUN answers exactly like a real server: BINDING_SUCCESS plus an
// XOR-MAPPED-ADDRESS of 1.2.3.4:5678.
func startFakeSTUN(t *testing.T) (string, func()) {
	t.Helper()
	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		buf := make([]byte, 1500)
		for {
			n, addr, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if n < 20 {
				continue
			}
			attr := make([]byte, 12)
			binary.BigEndian.PutUint16(attr[0:], attrXORMappedAddress)
			binary.BigEndian.PutUint16(attr[2:], 8)
			attr[5] = 0x01 // IPv4
			binary.BigEndian.PutUint16(attr[6:], 5678^uint16(magicCookie>>16))
			binary.BigEndian.PutUint32(attr[8:], 0x01020304^magicCookie)

			resp := make([]byte, 20)
			binary.BigEndian.PutUint16(resp[0:], bindingSuccess)
			binary.BigEndian.PutUint16(resp[2:], uint16(len(attr)))
			binary.BigEndian.PutUint32(resp[4:], magicCookie)
			copy(resp[8:20], buf[8:20])
			resp = append(resp, attr...)
			conn.WriteToUDP(resp, addr)
		}
	}()
	return conn.LocalAddr().String(), func() { conn.Close() }
}

func TestDiscoverParsesXORMappedAddress(t *testing.T) {
	server, stop := startFakeSTUN(t)
	defer stop()

	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()

	mapped, err := Discover(conn, server, 2*time.Second)
	if err != nil {
		t.Fatalf("discover: %v", err)
	}
	if mapped.IP.String() != "1.2.3.4" || mapped.Port != 5678 {
		t.Fatalf("mapped address %v", mapped)
	}
}

// TestSocketIsUsableAfterDiscover is a regression test: Discover installs a
// read deadline to implement its timeout, and if that deadline is left behind
// the tunnel's read loop starts failing as soon as it expires (about one
// timeout after startup), which silently drops every packet.
func TestSocketIsUsableAfterDiscover(t *testing.T) {
	server, stop := startFakeSTUN(t)
	defer stop()

	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()

	const timeout = 500 * time.Millisecond
	if _, err := Discover(conn, server, timeout); err != nil {
		t.Fatalf("discover: %v", err)
	}

	// Wait until any deadline left behind by Discover would have expired.
	time.Sleep(timeout + 300*time.Millisecond)

	peer, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer peer.Close()
	if _, err := peer.WriteToUDP([]byte("ping"), conn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}

	type result struct {
		data string
		err  error
	}
	ch := make(chan result, 1)
	go func() {
		buf := make([]byte, 64)
		n, _, err := conn.ReadFromUDP(buf)
		ch <- result{string(buf[:n]), err}
	}()

	select {
	case r := <-ch:
		if r.err != nil {
			t.Fatalf("socket unusable after STUN: %v", r.err)
		}
		if r.data != "ping" {
			t.Fatalf("unexpected payload %q", r.data)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timeout: socket did not receive a plain datagram after STUN")
	}
}
