package tunnel

import (
	"bytes"
	"context"
	"io"
	"log"
	"net"
	"sync"
	"testing"
	"time"
)

func quietLogger() *log.Logger { return log.New(io.Discard, "", 0) }

func startEcho(t *testing.T) (string, func()) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			wg.Add(1)
			go func() {
				defer wg.Done()
				defer conn.Close()
				io.Copy(conn, conn)
			}()
		}
	}()
	return ln.Addr().String(), func() { ln.Close(); wg.Wait() }
}

func startTunnel(t *testing.T, target, psk string) *Server {
	t.Helper()
	srv := NewServer(Config{
		Listen:     "127.0.0.1:0",
		Target:     target,
		PSK:        psk,
		STUN:       []string{"off"},
		Rendezvous: "off",
	}, quietLogger())
	go srv.Run()
	select {
	case <-srv.Ready():
	case <-time.After(3 * time.Second):
		t.Fatal("tunnel did not start")
	}
	return srv
}

func TestEndToEndLargeTransfer(t *testing.T) {
	target, stopEcho := startEcho(t)
	defer stopEcho()

	srv := startTunnel(t, target, "unit-test-secret")
	defer srv.Close()

	client, err := NewClient(ClientConfig{Server: srv.LocalAddr().String(), PSK: "unit-test-secret"}, quietLogger())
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

	payload := make([]byte, 512*1024)
	for i := range payload {
		payload[i] = byte(i*13 + 7)
	}

	done := make(chan error, 1)
	go func() {
		got := make([]byte, len(payload))
		if _, err := io.ReadFull(stream, got); err != nil {
			done <- err
			return
		}
		if !bytes.Equal(got, payload) {
			done <- errMismatch
			return
		}
		done <- nil
	}()

	if _, err := stream.Write(payload); err != nil {
		t.Fatalf("write: %v", err)
	}
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("echo mismatch: %v", err)
		}
	case <-time.After(30 * time.Second):
		t.Fatal("timeout waiting for echo")
	}
}

var errMismatch = &mismatchError{}

type mismatchError struct{}

func (*mismatchError) Error() string { return "payload mismatch" }

func TestWrongSecretRejected(t *testing.T) {
	target, stopEcho := startEcho(t)
	defer stopEcho()

	srv := startTunnel(t, target, "right-secret")
	defer srv.Close()

	client, err := NewClient(ClientConfig{
		Server:           srv.LocalAddr().String(),
		PSK:              "wrong-secret",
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
		t.Fatal("handshake with a wrong secret must fail")
	}
}

func TestMultipleChannels(t *testing.T) {
	target, stopEcho := startEcho(t)
	defer stopEcho()

	srv := startTunnel(t, target, "multi")
	defer srv.Close()

	client, err := NewClient(ClientConfig{Server: srv.LocalAddr().String(), PSK: "multi", Punch: true}, quietLogger())
	if err != nil {
		t.Fatal(err)
	}
	client.Start()
	defer client.Close()

	const channels = 4
	var wg sync.WaitGroup
	errs := make(chan error, channels)
	for i := 0; i < channels; i++ {
		wg.Add(1)
		go func(n int) {
			defer wg.Done()
			ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
			defer cancel()
			stream, err := client.Open(ctx)
			if err != nil {
				errs <- err
				return
			}
			defer stream.Close()
			msg := bytes.Repeat([]byte{byte('a' + n)}, 20_000)
			go func() { stream.Write(msg) }()
			got := make([]byte, len(msg))
			if _, err := io.ReadFull(stream, got); err != nil {
				errs <- err
				return
			}
			if !bytes.Equal(got, msg) {
				errs <- errMismatch
			}
		}(i)
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Fatalf("channel error: %v", err)
	}
}
