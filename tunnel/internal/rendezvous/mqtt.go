package rendezvous

import (
	"bufio"
	"crypto/cipher"
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"
)

// MQTT 3.1.1 packet types used here.
const (
	mqttConnect    byte = 1
	mqttConnack    byte = 2
	mqttPublish    byte = 3
	mqttSubscribe  byte = 8
	mqttSuback     byte = 9
	mqttPingreq    byte = 12
	mqttPingresp   byte = 13
	mqttDisconnect byte = 14
)

// mqttTransport carries rendezvous messages over MQTT with retained messages:
// each role publishes to its own topic, so a peer that subscribes later still
// receives the latest announcement immediately.
type mqttTransport struct {
	addr     string
	topic    string
	clientID string
	aead     cipher.AEAD

	mu        sync.Mutex
	conn      net.Conn
	bw        *bufio.Writer
	connected bool

	packetID uint16

	out  chan Message
	stop chan struct{}
	once sync.Once

	seenMu sync.Mutex
	seen   map[string]time.Time
}

func newMQTT(addr, psk string) (Transport, error) {
	id := make([]byte, 4)
	if _, err := rand.Read(id); err != nil {
		return nil, err
	}
	return &mqttTransport{
		addr:     addr,
		topic:    topicFor(psk),
		clientID: "tuberl-" + hex.EncodeToString(id),
		aead:     keyFor(psk),
		out:      make(chan Message, 16),
		stop:     make(chan struct{}),
		seen:     make(map[string]time.Time),
	}, nil
}

func (m *mqttTransport) Name() string { return "mqtt://" + m.addr }

func (m *mqttTransport) Messages() <-chan Message { return m.out }

func (m *mqttTransport) Start() {
	go m.loop()
}

func (m *mqttTransport) Close() error {
	m.once.Do(func() { close(m.stop) })
	m.mu.Lock()
	if m.conn != nil {
		m.conn.Close()
	}
	m.mu.Unlock()
	return nil
}

func (m *mqttTransport) loop() {
	attempt := 0
	for {
		select {
		case <-m.stop:
			return
		default:
		}
		if err := m.session(); err != nil {
			select {
			case <-m.stop:
				return
			case <-time.After(backoff(attempt)):
			}
			attempt++
			continue
		}
		attempt = 0
	}
}

func (m *mqttTransport) session() error {
	conn, err := net.DialTimeout("tcp", m.addr, 10*time.Second)
	if err != nil {
		return err
	}
	defer conn.Close()

	m.mu.Lock()
	m.conn = conn
	m.bw = bufio.NewWriter(conn)
	m.mu.Unlock()

	if err := m.sendConnect(); err != nil {
		return err
	}
	br := bufio.NewReader(conn)
	if err := m.expectConnack(br); err != nil {
		return err
	}
	m.mu.Lock()
	m.connected = true
	m.mu.Unlock()
	defer func() {
		m.mu.Lock()
		m.connected = false
		m.mu.Unlock()
	}()
	// Subscribe to both roles; the consumer filters its own announcements.
	for _, suffix := range []string{"/cli", "/srv"} {
		if err := m.sendSubscribe(m.topic + suffix); err != nil {
			return err
		}
	}

	// keep alive
	go func() {
		t := time.NewTicker(30 * time.Second)
		defer t.Stop()
		for {
			select {
			case <-m.stop:
				return
			case <-t.C:
				if err := m.sendPing(); err != nil {
					conn.Close()
					return
				}
			}
		}
	}()

	for {
		packetType, flags, body, err := readPacket(br)
		if err != nil {
			return err
		}
		if packetType != mqttPublish {
			continue
		}
		m.handlePublish(flags, body)
	}
}

func (m *mqttTransport) handlePublish(flags byte, body []byte) {
	if len(body) < 2 {
		return
	}
	topicLen := int(binary.BigEndian.Uint16(body[0:]))
	if len(body) < 2+topicLen {
		return
	}
	payload := body[2+topicLen:]
	qos := (flags >> 1) & 0x03
	if qos > 0 {
		if len(payload) < 2 {
			return
		}
		payload = payload[2:]
	}
	msg, ok := decodePayload(m.aead, string(payload))
	if !ok {
		return
	}
	if !m.fresh(msg.ID) {
		return
	}
	select {
	case m.out <- msg:
	default:
	}
}

func (m *mqttTransport) fresh(id string) bool {
	m.seenMu.Lock()
	defer m.seenMu.Unlock()
	if _, dup := m.seen[id]; dup {
		return false
	}
	m.seen[id] = time.Now()
	if len(m.seen) > 256 {
		for k, t := range m.seen {
			if time.Since(t) > 10*time.Minute {
				delete(m.seen, k)
			}
		}
	}
	return true
}

func (m *mqttTransport) Publish(role, endpoint, endpoint6, instance string) error {
	body, err := encodePayload(m.aead, role, endpoint, endpoint6, instance)
	if err != nil {
		return err
	}

	// The transport may still be connecting; wait briefly instead of dropping
	// the announcement (the caller retries anyway).
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		m.mu.Lock()
		ready := m.connected
		m.mu.Unlock()
		if ready {
			break
		}
		select {
		case <-m.stop:
			return errors.New("mqtt: closed")
		case <-time.After(50 * time.Millisecond):
		}
	}
	return m.writePacket(mqttPublish, 0x01, mqttPayloadPublish(m.topic+"/"+role, []byte(body)))
}

// --- packet encoding -------------------------------------------------------

func appendVarLen(dst []byte, n int) []byte {
	for {
		b := byte(n % 128)
		n /= 128
		if n > 0 {
			b |= 0x80
		}
		dst = append(dst, b)
		if n == 0 {
			return dst
		}
	}
}

func mqttStr(s string) []byte {
	out := make([]byte, 2, 2+len(s))
	binary.BigEndian.PutUint16(out, uint16(len(s)))
	return append(out, s...)
}

func mqttPayloadPublish(topic string, payload []byte) []byte {
	out := mqttStr(topic)
	return append(out, payload...)
}

func (m *mqttTransport) writePacket(packetType byte, flags byte, payload []byte) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.conn == nil || m.bw == nil {
		return errors.New("mqtt: not connected")
	}
	packet := make([]byte, 0, len(payload)+5)
	packet = append(packet, packetType<<4|flags)
	packet = appendVarLen(packet, len(payload))
	packet = append(packet, payload...)
	if _, err := m.bw.Write(packet); err != nil {
		return err
	}
	return m.bw.Flush()
}

func (m *mqttTransport) sendConnect() error {
	payload := []byte{0x00, 0x04, 'M', 'Q', 'T', 'T', 0x04, 0x02, 0x00, 0x3C}
	payload = append(payload, mqttStr(m.clientID)...)
	return m.writePacket(mqttConnect, 0, payload)
}

func (m *mqttTransport) expectConnack(br *bufio.Reader) error {
	packetType, _, body, err := readPacket(br)
	if err != nil {
		return err
	}
	if packetType != mqttConnack || len(body) < 2 {
		return fmt.Errorf("mqtt: unexpected reply to CONNECT")
	}
	if body[1] != 0 {
		return fmt.Errorf("mqtt: connection refused (%d)", body[1])
	}
	return nil
}

func (m *mqttTransport) sendSubscribe(filter string) error {
	m.mu.Lock()
	m.packetID++
	id := m.packetID
	m.mu.Unlock()

	payload := make([]byte, 2)
	binary.BigEndian.PutUint16(payload, id)
	payload = append(payload, mqttStr(filter)...)
	payload = append(payload, 0x00) // QoS 0
	return m.writePacket(mqttSubscribe, 0x02, payload)
}

func (m *mqttTransport) sendPing() error {
	return m.writePacket(mqttPingreq, 0, nil)
}

// readPacket reads one MQTT control packet.
func readPacket(br *bufio.Reader) (packetType byte, flags byte, payload []byte, err error) {
	first, err := br.ReadByte()
	if err != nil {
		return 0, 0, nil, err
	}
	packetType = first >> 4
	flags = first & 0x0f

	length := 0
	multiplier := 1
	for i := 0; i < 4; i++ {
		b, err := br.ReadByte()
		if err != nil {
			return 0, 0, nil, err
		}
		length += int(b&0x7f) * multiplier
		if b&0x80 == 0 {
			break
		}
		multiplier *= 128
	}
	if length == 0 {
		return packetType, flags, nil, nil
	}
	buf := make([]byte, length)
	if _, err := io.ReadFull(br, buf); err != nil {
		return 0, 0, nil, err
	}
	return packetType, flags, buf, nil
}
