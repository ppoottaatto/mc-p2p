package tunnel

import (
	"bytes"
	"context"
	"io"
	"testing"
	"time"
)

// TestAnonymousChannel covers the direct connection mode: no shared secret, the
// HELLO carries 32 zero bytes instead of a MAC and the KCP segments travel
// unencrypted.
func TestAnonymousChannel(t *testing.T) {
	target, stopEcho := startEcho(t)
	defer stopEcho()

	srv := NewServer(Config{
		Listen:     "127.0.0.1:0",
		Target:     target,
		PSK:        "",
		STUN:       []string{"off"},
		Rendezvous: "off",
	}, quietLogger())
	go srv.Run()
	defer srv.Close()
	select {
	case <-srv.Ready():
	case <-time.After(3 * time.Second):
		t.Fatal("tunnel did not start")
	}

	client, err := NewClient(ClientConfig{
		Server:    srv.LocalAddr().String(),
		PSK:       "",
		Anonymous: true,
	}, quietLogger())
	if err != nil {
		t.Fatal(err)
	}
	client.Start()
	defer client.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	stream, err := client.Open(ctx)
	if err != nil {
		t.Fatalf("open: %v", err)
	}
	defer stream.Close()

	payload := bytes.Repeat([]byte("anonymous "), 4096)
	go func() { stream.Write(payload) }()
	got := make([]byte, len(payload))
	if _, err := io.ReadFull(stream, got); err != nil {
		t.Fatalf("read: %v", err)
	}
	if !bytes.Equal(got, payload) {
		t.Fatal("payload mismatch")
	}
}

// TestPSKOnlyRejectsAnonymous makes sure the hardening switch actually works.
func TestPSKOnlyRejectsAnonymous(t *testing.T) {
	target, stopEcho := startEcho(t)
	defer stopEcho()

	srv := NewServer(Config{
		Listen:     "127.0.0.1:0",
		Target:     target,
		PSK:        "secret",
		PSKOnly:    true,
		STUN:       []string{"off"},
		Rendezvous: "off",
	}, quietLogger())
	go srv.Run()
	defer srv.Close()
	select {
	case <-srv.Ready():
	case <-time.After(3 * time.Second):
		t.Fatal("tunnel did not start")
	}

	client, err := NewClient(ClientConfig{
		Server:           srv.LocalAddr().String(),
		PSK:              "",
		Anonymous:        true,
		HandshakeTimeout: 900 * time.Millisecond,
	}, quietLogger())
	if err != nil {
		t.Fatal(err)
	}
	client.Start()
	defer client.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	if _, err := client.Open(ctx); err == nil {
		t.Fatal("an anonymous client must be rejected when the tunnel is -psk-only")
	}
}
