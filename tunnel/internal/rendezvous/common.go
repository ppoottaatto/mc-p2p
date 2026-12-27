package rendezvous

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"fmt"
	"strings"
	"time"
)

// Message is one decoded rendezvous announcement.
type Message struct {
	Role     string
	Endpoint string
	Stamp    int64
	ID       string
}

// Transport is one rendezvous channel. Several can run at once; the tunnel
// answers on whichever one delivered a request, and the client accepts an
// answer from any of them.
type Transport interface {
	// Name identifies the transport in logs.
	Name() string
	// Start begins receiving in the background.
	Start()
	// Publish announces role and endpoint on the channel.
	Publish(role, endpoint string) error
	// Messages yields announcements from the peer.
	Messages() <-chan Message
	// Close releases resources.
	Close() error
}

// topicFor derives the rendezvous topic from the shared secret.
func topicFor(psk string) string {
	sum := sha256.Sum256([]byte("mc-p2p-topic-v1|" + psk))
	return "mc-p2p-" + hex.EncodeToString(sum[:])[:20]
}

// keyFor derives the payload encryption key from the shared secret.
func keyFor(psk string) cipher.AEAD {
	sum := sha256.Sum256([]byte("mc-p2p-rendezvous-v1|" + psk))
	block, err := aes.NewCipher(sum[:16])
	if err != nil {
		panic(err)
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		panic(err)
	}
	return aead
}

func encodePayload(aead cipher.AEAD, role, endpoint string) (string, error) {
	id := make([]byte, 6)
	if _, err := rand.Read(id); err != nil {
		return "", err
	}
	plain := fmt.Sprintf("1|%s|%s|%d|%s", role, endpoint, time.Now().UnixMilli(), hex.EncodeToString(id))
	nonce := make([]byte, aead.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return "", err
	}
	sealed := aead.Seal(nil, nonce, []byte(plain), nil)
	return base64.RawURLEncoding.EncodeToString(append(nonce, sealed...)), nil
}

func decodePayload(aead cipher.AEAD, text string) (Message, bool) {
	raw, err := base64.RawURLEncoding.DecodeString(strings.TrimSpace(text))
	if err != nil {
		return Message{}, false
	}
	ns := aead.NonceSize()
	if len(raw) <= ns {
		return Message{}, false
	}
	plain, err := aead.Open(nil, raw[:ns], raw[ns:], nil)
	if err != nil {
		return Message{}, false
	}
	fields := strings.Split(string(plain), "|")
	if len(fields) != 5 || fields[0] != "1" {
		return Message{}, false
	}
	msg := Message{Role: fields[1], Endpoint: fields[2], ID: fields[4]}
	if _, err := fmt.Sscanf(fields[3], "%d", &msg.Stamp); err != nil {
		msg.Stamp = 0
	}
	if msg.Endpoint == "" || !strings.Contains(msg.Endpoint, ":") {
		return Message{}, false
	}
	if msg.Stamp > 0 && time.Since(time.UnixMilli(msg.Stamp)) > 10*time.Minute {
		return Message{}, false // stale announcement from an earlier attempt
	}
	return msg, true
}
