package rendezvous

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"strconv"
	"testing"
	"time"
)

func TestVarLenEncoding(t *testing.T) {
	cases := []struct {
		in   int
		want []byte
	}{
		{0, []byte{0x00}},
		{127, []byte{0x7f}},
		{128, []byte{0x80, 0x01}},
		{16383, []byte{0xff, 0x7f}},
		{16384, []byte{0x80, 0x80, 0x01}},
		{2097151, []byte{0xff, 0xff, 0x7f}},
	}
	for _, c := range cases {
		got := appendVarLen(nil, c.in)
		if !bytes.Equal(got, c.want) {
			t.Fatalf("varLen(%d) = %v, want %v", c.in, got, c.want)
		}
	}
}

func TestMQTTString(t *testing.T) {
	got := mqttStr("abc")
	want := []byte{0x00, 0x03, 'a', 'b', 'c'}
	if !bytes.Equal(got, want) {
		t.Fatalf("mqttStr = %v, want %v", got, want)
	}
}

func TestReadPublishPacket(t *testing.T) {
	topic := "mc-p2p-abc/cli"
	payload := []byte("hello")

	body := mqttPayloadPublish(topic, payload)
	var raw []byte
	raw = append(raw, mqttPublish<<4|0x01) // retain
	raw = appendVarLen(raw, len(body))
	raw = append(raw, body...)

	br := bufio.NewReader(bytes.NewReader(raw))
	packetType, flags, got, err := readPacket(br)
	if err != nil {
		t.Fatal(err)
	}
	if packetType != mqttPublish || flags != 0x01 {
		t.Fatalf("type=%d flags=%d", packetType, flags)
	}

	topicLen := int(binary.BigEndian.Uint16(got[0:]))
	if string(got[2:2+topicLen]) != topic {
		t.Fatalf("topic = %q", got[2:2+topicLen])
	}
	if string(got[2+topicLen:]) != string(payload) {
		t.Fatalf("payload = %q", got[2+topicLen:])
	}
}

func TestPayloadCodecRoundTrip(t *testing.T) {
	aead := keyFor("unit-test")
	encoded, err := encodePayload(aead, "cli", "1.2.3.4:5678", "[2408::1]:26000", "instance-1")
	if err != nil {
		t.Fatal(err)
	}
	msg, ok := decodePayload(aead, encoded)
	if !ok {
		t.Fatal("payload did not decode")
	}
	if msg.Role != "cli" || msg.Endpoint != "1.2.3.4:5678" || msg.Endpoint6 != "[2408::1]:26000" || msg.Instance != "instance-1" {
		t.Fatalf("unexpected message %+v", msg)
	}
	if msg.ID == "" || msg.Stamp == 0 {
		t.Fatalf("missing metadata %+v", msg)
	}

	// a different secret must not decode
	other := keyFor("other-test")
	if _, ok := decodePayload(other, encoded); ok {
		t.Fatal("payload decoded with the wrong key")
	}
}

// TestDecodeVersion1Payload keeps older announcements readable: version 2 only
// added the trailing IPv6 field.
func TestDecodeVersion1Payload(t *testing.T) {
	aead := keyFor("unit-test")
	plain := "1|srv|203.0.113.7:26000|" + strconv.FormatInt(time.Now().UnixMilli(), 10) + "|abcdef"
	nonce := make([]byte, aead.NonceSize())
	sealed := aead.Seal(nil, nonce, []byte(plain), nil)
	encoded := base64.RawURLEncoding.EncodeToString(append(nonce, sealed...))

	msg, ok := decodePayload(aead, encoded)
	if !ok {
		t.Fatal("version 1 payload did not decode")
	}
	if msg.Endpoint != "203.0.113.7:26000" || msg.Endpoint6 != "" {
		t.Fatalf("unexpected message %+v", msg)
	}
}
