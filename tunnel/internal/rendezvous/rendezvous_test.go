package rendezvous

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"testing"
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
	encoded, err := encodePayload(aead, "cli", "1.2.3.4:5678")
	if err != nil {
		t.Fatal(err)
	}
	msg, ok := decodePayload(aead, encoded)
	if !ok {
		t.Fatal("payload did not decode")
	}
	if msg.Role != "cli" || msg.Endpoint != "1.2.3.4:5678" {
		t.Fatalf("unexpected message %+v", msg)
	}

	// a different secret must not decode
	other := keyFor("other-test")
	if _, ok := decodePayload(other, encoded); ok {
		t.Fatal("payload decoded with the wrong key")
	}
}
