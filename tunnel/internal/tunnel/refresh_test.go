package tunnel

import (
	"encoding/binary"
	"net"
	"sync/atomic"
	"testing"
	"time"
)

// fakeSTUN answers binding requests with whatever address the test stores in
// reported, which lets a test simulate a dynamic public IP or a re-allocated
// NAT port.
func fakeSTUN(t *testing.T, reported *atomic.Value) (string, func()) {
	t.Helper()
	conn, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	go func() {
		buf := make([]byte, 1500)
		for {
			n, from, err := conn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if n < 20 {
				continue
			}
			addr, ok := reported.Load().(*net.UDPAddr)
			if !ok || addr == nil {
				continue
			}
			conn.WriteToUDP(bindingResponse(buf[:n], addr), from)
		}
	}()
	return conn.LocalAddr().String(), func() { conn.Close() }
}

func bindingResponse(request []byte, mapped *net.UDPAddr) []byte {
	const magic uint32 = 0x2112A442
	attr := make([]byte, 12)
	binary.BigEndian.PutUint16(attr[0:], 0x0020) // XOR-MAPPED-ADDRESS
	binary.BigEndian.PutUint16(attr[2:], 8)
	attr[5] = 0x01 // IPv4
	binary.BigEndian.PutUint16(attr[6:], uint16(mapped.Port)^uint16(magic>>16))
	ip := mapped.IP.To4()
	binary.BigEndian.PutUint32(attr[8:], binary.BigEndian.Uint32(ip)^magic)

	resp := make([]byte, 20)
	binary.BigEndian.PutUint16(resp[0:], 0x0101) // BINDING_SUCCESS
	binary.BigEndian.PutUint16(resp[2:], uint16(len(attr)))
	binary.BigEndian.PutUint32(resp[4:], magic)
	copy(resp[8:20], request[8:20]) // transaction id
	return append(resp, attr...)
}

func waitUntil(t *testing.T, what string, cond func() bool) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

// TestPublicEndpointFollowsChanges simulates a dynamic public IP: the STUN
// answer changes and the server must pick it up without a restart.
func TestPublicEndpointFollowsChanges(t *testing.T) {
	var reported atomic.Value
	first := &net.UDPAddr{IP: net.IPv4(203, 0, 113, 7), Port: 26000}
	reported.Store(first)

	server, stop := fakeSTUN(t, &reported)
	defer stop()

	srv := NewServer(Config{
		Listen:          "127.0.0.1:0",
		Target:          "127.0.0.1:1",
		PSK:             "refresh-test",
		STUN:            []string{server},
		Rendezvous:      "off",
		RefreshInterval: 40 * time.Millisecond,
		ProbeTimeout:    500 * time.Millisecond,
	}, quietLogger())
	go srv.Run()
	defer srv.Close()

	select {
	case <-srv.Ready():
	case <-time.After(3 * time.Second):
		t.Fatal("tunnel did not start")
	}

	waitUntil(t, "initial endpoint", func() bool {
		return srv.PublicEndpoint() == "203.0.113.7:26000"
	})

	// same address, different port: what a re-created NAT binding looks like
	reported.Store(&net.UDPAddr{IP: net.IPv4(203, 0, 113, 7), Port: 31000})
	waitUntil(t, "port change", func() bool {
		return srv.PublicEndpoint() == "203.0.113.7:31000"
	})

	// new address: what a PPPoE redial looks like
	reported.Store(&net.UDPAddr{IP: net.IPv4(198, 51, 100, 42), Port: 31000})
	waitUntil(t, "address change", func() bool {
		return srv.PublicEndpoint() == "198.51.100.42:31000"
	})
}
