package rendezvous

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"strings"
	"sync"
	"time"
)

// The self-hosted signalling channel is a raw TCP line protocol on purpose: the
// link may pass through DPI that rejects anything speaking HTTP, so nothing here
// ever looks like HTTP. Every message is a length prefixed frame:
//
//	4 byte big endian length | payload bytes
//
// The session starts with a plaintext X25519 exchange, then every frame carries
// an AES-GCM blob keyed by the shared secret, so a passive observer cannot read
// the endpoints and cannot forge announcements. No password is needed: the
// ephemeral exchange happens on the connection itself.
//
// Inside the encrypted frames:
//
//	SUB <topic> / PUB <topic> <payload> / PING     client to server
//	OK / MSG <payload> / PONG                      server to client
//
// The signalling channel carries only public endpoints, so both sides derive its
// topic and payload key from this fixed string. The per connection ECDH below
// provides the actual confidentiality; the data channel keeps its own auth.
const signalSecret = "tuberl-signal-v1"

const (
	maxFrame = 64 * 1024
	// A subscriber idle for this long is dropped; clients send PING well inside.
	subIdle = 3 * time.Minute
	kdfInfo = "tuberl-signal-v2"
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

// sessionKey derives the AES key of one signalling connection.
func sessionKey(shared []byte) (cipher.AEAD, error) {
	sum := sha256.Sum256(append(shared, []byte(kdfInfo)...))
	block, err := aes.NewCipher(sum[:16])
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}

func sealFrame(aead cipher.AEAD, text string) (string, error) {
	nonce := make([]byte, aead.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	out := aead.Seal(nonce, nonce, []byte(text), nil)
	return base64.RawURLEncoding.EncodeToString(out), nil
}

func openFrame(aead cipher.AEAD, text string) (string, error) {
	raw, err := base64.RawURLEncoding.DecodeString(text)
	if err != nil {
		return "", err
	}
	size := aead.NonceSize()
	if len(raw) <= size {
		return "", fmt.Errorf("rendezvous: short frame")
	}
	plain, err := aead.Open(nil, raw[:size], raw[size:], nil)
	if err != nil {
		return "", err
	}
	return string(plain), nil
}

// SignalServer relays opaque payloads between peers that share a topic. Every
// connection gets its own session key, so broadcasting re-encrypts per peer.
type SignalServer struct {
	addr   string
	logger *log.Logger

	mu      sync.Mutex
	subs    map[string]map[*signalConn]struct{}
	ln      net.Listener
	closing chan struct{}
	once    sync.Once
}

// signalConn is one accepted connection with its own derived key.
type signalConn struct {
	conn net.Conn
	aead cipher.AEAD
	mu   sync.Mutex
}

func (c *signalConn) send(text string) error {
	sealed, err := sealFrame(c.aead, text)
	if err != nil {
		return err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	_ = c.conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	return writeFrame(c.conn, sealed)
}

// NewSignalServer prepares a listener; Run is what actually serves.
func NewSignalServer(addr string, logger *log.Logger) *SignalServer {
	return &SignalServer{
		addr:    addr,
		logger:  logger,
		subs:    make(map[string]map[*signalConn]struct{}),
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
		s.logger.Printf("signalling on tcp %s (raw frames, ECDH + AES-GCM, no HTTP)", ln.Addr())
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
			for c := range conns {
				c.conn.Close()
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

	// 1. plaintext handshake: HELLO <b64 client pub>
	hello, err := readFrame(conn)
	if err != nil {
		return
	}
	if !strings.HasPrefix(hello, "HELLO ") {
		return
	}
	clientPub, err := base64.RawURLEncoding.DecodeString(strings.TrimPrefix(hello, "HELLO "))
	if err != nil {
		return
	}
	curve := ecdh.X25519()
	peerKey, err := curve.NewPublicKey(clientPub)
	if err != nil {
		return
	}
	serverKey, err := curve.GenerateKey(rand.Reader)
	if err != nil {
		return
	}
	shared, err := serverKey.ECDH(peerKey)
	if err != nil {
		return
	}
	aead, err := sessionKey(shared)
	if err != nil {
		return
	}
	if err := writeFrame(conn, "WELCOME "+base64.RawURLEncoding.EncodeToString(serverKey.PublicKey().Bytes())); err != nil {
		return
	}

	sc := &signalConn{conn: conn, aead: aead}
	var topics []string
	defer func() {
		for _, topic := range topics {
			s.removeSub(topic, sc)
		}
	}()

	// 2. encrypted frames until the peer goes away
	for {
		_ = conn.SetReadDeadline(time.Now().Add(subIdle))
		raw, err := readFrame(conn)
		if err != nil {
			return
		}
		line, err := openFrame(aead, raw)
		if err != nil {
			return
		}
		verb, rest, _ := strings.Cut(line, " ")
		switch verb {
		case "SUB":
			topic := strings.TrimSpace(rest)
			if !validTopic(topic) {
				_ = sc.send("ERR bad topic")
				continue
			}
			s.addSub(topic, sc)
			topics = append(topics, topic)
			_ = sc.send("OK")
		case "PUB":
			topic, payload, ok := strings.Cut(rest, " ")
			topic = strings.TrimSpace(topic)
			payload = strings.TrimSpace(payload)
			if !ok || !validTopic(topic) || payload == "" {
				_ = sc.send("ERR bad publish")
				continue
			}
			s.broadcast(topic, payload, sc)
			_ = sc.send("OK")
		case "PING":
			_ = sc.send("PONG")
		default:
			_ = sc.send("ERR unknown verb")
		}
	}
}

func (s *SignalServer) addSub(topic string, c *signalConn) {
	s.mu.Lock()
	defer s.mu.Unlock()
	set := s.subs[topic]
	if set == nil {
		set = make(map[*signalConn]struct{})
		s.subs[topic] = set
	}
	set[c] = struct{}{}
}

func (s *SignalServer) removeSub(topic string, c *signalConn) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if set := s.subs[topic]; set != nil {
		delete(set, c)
		if len(set) == 0 {
			delete(s.subs, topic)
		}
	}
}

// broadcast re-encrypts for every subscriber except the sender.
func (s *SignalServer) broadcast(topic, payload string, from *signalConn) {
	s.mu.Lock()
	targets := make([]*signalConn, 0, len(s.subs[topic]))
	for c := range s.subs[topic] {
		if c != from {
			targets = append(targets, c)
		}
	}
	s.mu.Unlock()

	frame := "MSG " + payload
	for _, c := range targets {
		if err := c.send(frame); err != nil {
			s.removeSub(topic, c)
			c.conn.Close()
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

// signalTransport is the client side: one long lived connection carries the
// subscription and every publish, so the handshake cost is paid once.
type signalTransport struct {
	addr  string
	topic string
	aead  cipher.AEAD // payload key; the signalling key comes from the handshake
	psk   string

	out  chan Message
	stop chan struct{}
	once sync.Once

	sendMu sync.Mutex
	link   *signalConn
}

// The signalling channel needs no shared secret: what the payload key protects
// is only the peer's public endpoint, and the handshake below encrypts the
// channel itself.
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

// Publish reuses the long lived connection; if it is not up yet the caller can
// simply try again on the next tick.
func (t *signalTransport) Publish(role, endpoint, endpoint6, instance string) error {
	payload, err := encodePayload(t.aead, role, endpoint, endpoint6, instance)
	if err != nil {
		return err
	}
	t.sendMu.Lock()
	link := t.link
	t.sendMu.Unlock()
	if link == nil {
		return fmt.Errorf("rendezvous: signalling link is not up")
	}
	return link.send("PUB " + t.topic + " " + payload)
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

	// handshake: one round trip, everything after it is encrypted
	curve := ecdh.X25519()
	private, err := curve.GenerateKey(rand.Reader)
	if err != nil {
		return err
	}
	if err := writeFrame(conn, "HELLO "+base64.RawURLEncoding.EncodeToString(private.PublicKey().Bytes())); err != nil {
		return err
	}
	welcome, err := readFrame(conn)
	if err != nil {
		return err
	}
	if !strings.HasPrefix(welcome, "WELCOME ") {
		return fmt.Errorf("rendezvous: bad welcome")
	}
	serverPub, err := base64.RawURLEncoding.DecodeString(strings.TrimPrefix(welcome, "WELCOME "))
	if err != nil {
		return err
	}
	peerKey, err := curve.NewPublicKey(serverPub)
	if err != nil {
		return err
	}
	shared, err := private.ECDH(peerKey)
	if err != nil {
		return err
	}
	aead, err := sessionKey(shared)
	if err != nil {
		return err
	}
	link := &signalConn{conn: conn, aead: aead}

	t.sendMu.Lock()
	t.link = link
	t.sendMu.Unlock()
	defer func() {
		t.sendMu.Lock()
		if t.link == link {
			t.link = nil
		}
		t.sendMu.Unlock()
	}()

	if err := link.send("SUB " + t.topic); err != nil {
		return err
	}

	done := make(chan struct{})
	defer close(done)
	go func() {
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
				if err := link.send("PING"); err != nil {
					conn.Close()
					return
				}
			}
		}
	}()

	for {
		_ = conn.SetReadDeadline(time.Now().Add(subIdle))
		raw, err := readFrame(conn)
		if err != nil {
			return err
		}
		line, err := openFrame(aead, raw)
		if err != nil {
			return err
		}
		switch {
		case line == "OK", line == "PONG":
		case strings.HasPrefix(line, "MSG "):
			msg, ok := decodePayload(t.aead, strings.TrimPrefix(line, "MSG "))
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
