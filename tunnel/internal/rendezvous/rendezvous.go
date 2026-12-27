// Package rendezvous lets two peers behind NAT exchange their public UDP
// endpoints. It uses a public ntfy-compatible topic (default https://ntfy.sh)
// as a dumb broadcast channel.
//
// Design notes:
//
//   - the topic name is derived from the shared secret, so it cannot be guessed
//     and the channel cannot be discovered by scanning;
//   - the payload is AES-GCM encrypted with a key derived from the same secret,
//     so even somebody who learns the topic URL cannot read the endpoints;
//   - messages are only published on demand (a connect attempt), never
//     periodically, to stay far below the public service rate limits.
package rendezvous

import (
	"bufio"
	"bytes"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

// DefaultBase is the public ntfy instance used when none is configured.
const DefaultBase = "https://ntfy.sh"

// Message is one decoded rendezvous announcement.
type Message struct {
	Role     string
	Endpoint string
	Stamp    int64
	ID       string
}

// Client publishes and subscribes to the channel derived from psk.
type Client struct {
	base  string
	psk   string
	topic string
	aead  cipher.AEAD

	http *http.Client

	mu   sync.Mutex
	seen map[string]time.Time

	once sync.Once
	out  chan Message
}

// New creates a rendezvous client. base may be empty to use DefaultBase.
func New(base, psk string) *Client {
	if base == "" {
		base = DefaultBase
	}
	base = strings.TrimRight(base, "/")

	sum := sha256.Sum256([]byte("mc-p2p-topic-v1|" + psk))
	topic := "mc-p2p-" + hex.EncodeToString(sum[:])[:20]

	key := sha256.Sum256([]byte("mc-p2p-rendezvous-v1|" + psk))
	block, err := aes.NewCipher(key[:16])
	if err != nil {
		panic(err)
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		panic(err)
	}

	return &Client{
		base:  base,
		psk:   psk,
		topic: topic,
		aead:  aead,
		http:  &http.Client{Transport: &http.Transport{DisableCompression: true}},
		seen:  make(map[string]time.Time),
		out:   make(chan Message, 16),
	}
}

// Topic exposes the derived topic name (safe to log, it is a hash).
func (c *Client) Topic() string { return c.topic }

// Publish announces role and endpoint on the channel.
func (c *Client) Publish(role, endpoint string) error {
	idBytes := make([]byte, 6)
	if _, err := rand.Read(idBytes); err != nil {
		return err
	}
	id := hex.EncodeToString(idBytes)
	plain := fmt.Sprintf("1|%s|%s|%d|%s", role, endpoint, time.Now().UnixMilli(), id)

	nonce := make([]byte, c.aead.NonceSize())
	if _, err := rand.Read(nonce); err != nil {
		return err
	}
	sealed := c.aead.Seal(nil, nonce, []byte(plain), nil)
	body := base64.RawURLEncoding.EncodeToString(append(nonce, sealed...))

	req, err := http.NewRequest(http.MethodPost, c.base+"/"+c.topic, bytes.NewBufferString(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "text/plain")
	req.Header.Set("X-Cache", "yes")
	req.Header.Set("X-Firebase-No-Cache", "no")

	hc := &http.Client{Timeout: 10 * time.Second}
	resp, err := hc.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	io.Copy(io.Discard, resp.Body)
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("rendezvous: publish returned %s", resp.Status)
	}
	return nil
}

// Messages returns the channel of announcements received from the peer.
func (c *Client) Messages() <-chan Message { return c.out }

// Start begins streaming the topic in the background; it reconnects forever.
func (c *Client) Start() {
	c.once.Do(func() { go c.loop() })
}

func (c *Client) loop() {
	backoff := time.Second
	for {
		err := c.stream()
		if err != nil {
			time.Sleep(backoff)
			if backoff < 15*time.Second {
				backoff *= 2
			}
		} else {
			backoff = time.Second
		}
	}
}

func (c *Client) stream() error {
	url := c.base + "/" + c.topic + "/raw?since=all"
	req, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		return err
	}
	hc := &http.Client{}
	resp, err := hc.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("rendezvous: subscribe returned %s", resp.Status)
	}

	sc := bufio.NewScanner(resp.Body)
	sc.Buffer(make([]byte, 0, 8192), 1<<20)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" {
			continue
		}
		if msg, ok := c.decode(line); ok {
			select {
			case c.out <- msg:
			default:
				// drop when the consumer is not keeping up; a fresh
				// announcement follows every connect attempt anyway
			}
		}
	}
	return sc.Err()
}

func (c *Client) decode(line string) (Message, bool) {
	raw, err := base64.RawURLEncoding.DecodeString(strings.TrimSpace(line))
	if err != nil {
		return Message{}, false
	}
	ns := c.aead.NonceSize()
	if len(raw) <= ns {
		return Message{}, false
	}
	plain, err := c.aead.Open(nil, raw[:ns], raw[ns:], nil)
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

	c.mu.Lock()
	if _, dup := c.seen[msg.ID]; dup {
		c.mu.Unlock()
		return Message{}, false
	}
	c.seen[msg.ID] = time.Now()
	if len(c.seen) > 512 {
		for k, t := range c.seen {
			if time.Since(t) > 10*time.Minute {
				delete(c.seen, k)
			}
		}
	}
	c.mu.Unlock()

	if msg.Stamp > 0 && time.Since(time.UnixMilli(msg.Stamp)) > 10*time.Minute {
		return Message{}, false // stale announcement from an earlier attempt
	}
	return msg, true
}

// Close releases resources.
func (c *Client) Close() error {
	select {
	case <-c.out:
	default:
	}
	return nil
}

var errNotReady = errors.New("rendezvous: not ready")
