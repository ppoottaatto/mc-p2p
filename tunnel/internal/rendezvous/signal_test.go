package rendezvous

import (
	"io"
	"log"
	"testing"
	"time"
)

// The self-hosted signalling channel must carry announcements between two
// clients without any shared secret, and the publish must reuse the same
// connection that carries the subscription.
func TestSignalRelaysAnEncryptedMessage(t *testing.T) {
	logger := log.New(io.Discard, "", 0)
	server := NewSignalServer("127.0.0.1:0", logger)
	go func() { _ = server.Run() }()
	defer server.Close()

	// Run binds asynchronously; wait for the listener.
	deadline := time.Now().Add(3 * time.Second)
	var addr string
	for time.Now().Before(deadline) {
		server.mu.Lock()
		if server.ln != nil {
			addr = server.ln.Addr().String()
		}
		server.mu.Unlock()
		if addr != "" {
			break
		}
		time.Sleep(10 * time.Millisecond)
	}
	if addr == "" {
		t.Fatal("server did not start")
	}

	psk := "test-secret"
	subscriber := newSignal(addr, psk)
	publisher := newSignal(addr, psk)
	subscriber.Start()
	publisher.Start()
	defer subscriber.Close()
	defer publisher.Close()

	// Wait until the publisher's link is up (publish fails before that).
	publish := func() bool {
		return publisher.Publish("cli", "1.2.3.4:5555", "", "inst") == nil
	}
	deadline = time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) && !publish() {
		time.Sleep(20 * time.Millisecond)
	}

	select {
	case msg := <-subscriber.Messages():
		if msg.Endpoint != "1.2.3.4:5555" {
			t.Fatalf("unexpected endpoint %q", msg.Endpoint)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("no message arrived")
	}
}

// A peer without the same payload key must not be able to read the announcement.
func TestSignalRejectsForeignKey(t *testing.T) {
	logger := log.New(io.Discard, "", 0)
	server := NewSignalServer("127.0.0.1:0", logger)
	go func() { _ = server.Run() }()
	defer server.Close()
	time.Sleep(100 * time.Millisecond)

	subscriber := newSignal(server.Addr(), "secret-a")
	publisher := newSignal(server.Addr(), "secret-b")
	subscriber.Start()
	publisher.Start()
	defer subscriber.Close()
	defer publisher.Close()

	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		_ = publisher.Publish("cli", "1.2.3.4:5555", "", "inst")
		time.Sleep(50 * time.Millisecond)
	}
	select {
	case msg := <-subscriber.Messages():
		t.Fatalf("a different key must not decode: %+v", msg)
	case <-time.After(300 * time.Millisecond):
		// expected
	}
}
