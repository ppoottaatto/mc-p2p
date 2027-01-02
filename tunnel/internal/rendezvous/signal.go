package rendezvous

import (
	"crypto/cipher"
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"strings"
	"sync"
	"time"
)

// The self-hosted signalling channel is a raw TCP line protocol on purpose:
// the link may pass through DPI that rejects anything speaking HTTP, so nothing
// here ever looks like HTTP. Every message is a length prefixed frame:
//
//	4 byte big endian length | payload bytes
//
// and the payload is a single ASCII line:
//
//	SUB <topic>          subscribe, the connection stays open and receives MSG
//	PUB <topic> <b64>    publish one payload, answered with OK
//	PING                 answered with PONG
//	MSG <b64>            server to subscriber
//	ERR <text>           server to client on a malformed frame
const (
	maxFrame = 64 * 1024
	// A subscriber idle for this long is dropped; clients send PING well inside.
	subIdle = 3 * time.Minute
)

func writeFrame(conn net.Conn, text string) error {
	if len(text) > maxFrame {
		return fmt.Errorf("rendezvous: frame too large")
	}
	var head [4]byte
	binary.BigEndian.PutUint32(head[:], uint32(len(text)))
	if _, err := conn.Write(head[:]); err != nil {
		return err
	}
	_, err := io.WriteString(conn, text)
	return err
}

func readFrame(conn net.Conn) (string, error) {
	var head [4]byte
	if _, err := io.ReadFull(conn, head[:]); err != nil {
		return "", err
	}
	size := binary.BigEndian.Uint32(head[:])
	if size == 0 || size > maxFrame {
		return "", fmt.Errorf("rendezvous: bad frame size %d", size)
	}
	body := make([]byte, size)
	if _, err := io.ReadFull(conn, body); err != nil {
		return "", err
	}
	return string(body), nil
}

// SignalServer relays opaque payloads between peers that share a topic. It never
// learns the plaintext: topics are hashes and payloads are AES-GCM blobs.
type SignalServer struct {
	addr   string
	logger *log.Logger

	mu      sync.Mutex
	subs    map[string]map[net.Conn]struct{}
	ln      net.Listener
	closing chan struct{}
	once    sync.Once
}

// NewSignalServer prepares a listener; Run is what actually serves.
func NewSignalServer(addr string, logger *log.Logger) *SignalServer {
	return &SignalServer{
		addr:    addr,
		logger:  logger,
		subs:    make(map[string]map[net.Conn]struct{}),
		closing: make(chan struct{}),
	}
}

// Addr reports the address the server bound to, useful when the port was 0.
func (s *SignalServer) Addr() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.ln == nil {
		return s.addr
	}
	return s.ln.Addr().String()
}

// Run serves until Close is called.
func (s *SignalServer) Run() error {
	ln, err := net.Listen("tcp", s.addr)
	if err != nil {
		return err
	}
	s.mu.Lock()
	s.ln = ln
	s.mu.Unlock()
	if s.logger != nil {
		s.logger.Printf("signalling on tcp %s (raw frames, no HTTP)", ln.Addr())
	}
	for {
		conn, err := ln.Accept()
		if err != nil {
			select {
			case <-s.closing:
				return nil
			default:
			}
			return err
		}
		go s.handle(conn)
	}
}

// Close stops the listener and drops every subscriber.
func (s *SignalServer) Close() error {
	s.once.Do(func() {
		close(s.closing)
		s.mu.Lock()
		if s.ln != nil {
			s.ln.Close()
		}
		for topic, conns := range s.subs {
			for conn := range conns {
				conn.Close()
			}
			delete(s.subs, topic)
		}
		s.mu.Unlock()
	})
	return nil
}

func (s *SignalServer) handle(conn net.Conn) {
	defer conn.Close()
	_ = conn.SetReadDeadline(time.Now().Add(subIdle))
	line, err := readFrame(conn)
	if err != nil {
		return
	}
	verb, rest, _ := strings.Cut(line, " ")
	switch verb {
	case "SUB":
		topic := strings.TrimSpace(rest)
		if !validTopic(topic) {
			_ = writeFrame(conn, "ERR bad topic")
			return
		}
		s.addSub(topic, conn)
		defer s.removeSub(topic, conn)
		if err := writeFrame(conn, "OK"); err != nil {
			return
		}
		for {
			_ = conn.SetReadDeadline(time.Now().Add(subIdle))
			frame, err := readFrame(conn)
			if err != nil {
				return
			}
			if frame == "PING" {
				if err := writeFrame(conn, "PONG"); err != nil {
					return
				}
			}
		}
	case "PUB":
		topic, payload, ok := strings.Cut(rest, " ")
		topic = strings.TrimSpace(topic)
		payload = strings.TrimSpace(payload)
		if !ok || !validTopic(topic) || payload == "" {
			_ = writeFrame(conn, "ERR bad publish")
			return
		}
		s.broadcast(topic, payload)
		_ = writeFrame(conn, "OK")
	case "PING":
		_ = writeFrame(conn, "PONG")
	default:
		_ = writeFrame(conn, "ERR unknown verb")
	}
}

func (s *SignalServer) addSub(topic string, conn net.Conn) {
	s.mu.Lock()
	defer s.mu.Unlock()
	set := s.subs[topic]
	if set == nil {
		set = make(map[net.Conn]struct{})
		s.subs[topic] = set
	}
	set[conn] = struct{}{}
}

func (s *SignalServer) removeSub(topic string, conn net.Conn) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if set := s.subs[topic]; set != nil {
		delete(set, conn)
		if len(set) == 0 {
			delete(s.subs, topic)
		}
	}
}

func (s *SignalServer) broadcast(topic, payload string) {
	s.mu.Lock()
	targets := make([]net.Conn, 0, len(s.subs[topic]))
	for conn := range s.subs[topic] {
		targets = append(targets, conn)
	}
	s.mu.Unlock()

	frame := "MSG " + payload
	for _, conn := range targets {
		_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
		if err := writeFrame(conn, frame); err != nil {
			s.removeSub(topic, conn)
			conn.Close()
		}
	}
}

func validTopic(topic string) bool {
	if len(topic) < 8 || len(topic) > 80 {
		return false
	}
	for _, r := range topic {
		if !(r >= '0' && r <= '9' || r >= 'a' && r <= 'z' || r == '-') {
			return false
		}
	}
	return true
}

// signalTransport is the client side: it subscribes on one connection and
// publishes on short lived ones, all over the same raw TCP protocol.
type signalTransport struct {
	addr  string
	topic string
	aead  cipher.AEAD

	out  chan Message
	stop chan struct{}
	once sync.Once
}

// The signalling channel is self-hosted, so it carries no separate secret: the
// topic and the payload key are fixed. What travels here is only the peer's
// public UDP endpoint, and the data channel still authenticates with the
// tunnel's own secret (or anonymous ECDH when it has none).
const signalSecret = "tuberl-signal-v1"

func newSignal(addr, _ string) Transport {
	return &signalTransport{
		addr:  strings.TrimSpace(addr),
		topic: topicFor(signalSecret),
		aead:  keyFor(signalSecret),
		out:   make(chan Message, 16),
		stop:  make(chan struct{}),
	}
}

func (t *signalTransport) Name() string { return "signal://" + t.addr }

func (t *signalTransport) Messages() <-chan Message { return t.out }

func (t *signalTransport) Start() { go t.loop() }

func (t *signalTransport) Close() error {
	t.once.Do(func() { close(t.stop) })
	return nil
}

func (t *signalTransport) Publish(role, endpoint, endpoint6, instance string) error {
	payload, err := encodePayload(t.aead, role, endpoint, endpoint6, instance)
	if err != nil {
		return err
	}
	conn, err := net.DialTimeout("tcp", t.addr, 5*time.Second)
	if err != nil {
		return err
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(10 * time.Second))
	if err := writeFrame(conn, "PUB "+t.topic+" "+payload); err != nil {
		return err
	}
	reply, err := readFrame(conn)
	if err != nil {
		return err
	}
	if !strings.HasPrefix(reply, "OK") {
		return fmt.Errorf("rendezvous: publish rejected: %s", reply)
	}
	return nil
}

func (t *signalTransport) loop() {
	attempt := 0
	for {
		select {
		case <-t.stop:
			return
		default:
		}
		if err := t.stream(); err != nil {
			select {
			case <-t.stop:
				return
			case <-time.After(backoff(attempt)):
			}
			attempt++
			continue
		}
		attempt = 0
	}
}

func (t *signalTransport) stream() error {
	conn, err := net.DialTimeout("tcp", t.addr, 5*time.Second)
	if err != nil {
		return err
	}
	defer conn.Close()

	done := make(chan struct{})
	defer close(done)
	go func() {
		// keep the subscription alive and notice a dead link
		ticker := time.NewTicker(45 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-t.stop:
				conn.Close()
				return
			case <-done:
				return
			case <-ticker.C:
				_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
				if err := writeFrame(conn, "PING"); err != nil {
					conn.Close()
					return
				}
			}
		}
	}()

	if err := writeFrame(conn, "SUB "+t.topic); err != nil {
		return err
	}
	for {
		_ = conn.SetReadDeadline(time.Now().Add(subIdle))
		frame, err := readFrame(conn)
		if err != nil {
			return err
		}
		switch {
		case frame == "OK", frame == "PONG":
			// handshake / keepalive answer
		case strings.HasPrefix(frame, "MSG "):
			msg, ok := decodePayload(t.aead, strings.TrimPrefix(frame, "MSG "))
			if !ok {
				continue
			}
			select {
			case t.out <- msg:
			case <-t.stop:
				return nil
			}
		}
	}
}
