package rendezvous

import (
	"bufio"
	"bytes"
	"crypto/cipher"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"
)

// ntfyTransport uses an ntfy compatible topic as a broadcast channel. The
// service caches recent messages, so a subscription started shortly after a
// publish still sees it.
type ntfyTransport struct {
	base  string
	topic string
	aead  cipher.AEAD
	http  *http.Client

	out  chan Message
	stop chan struct{}
	once sync.Once

	seenMu sync.Mutex
	seen   map[string]time.Time
}

func newNtfy(base, psk string) Transport {
	return &ntfyTransport{
		base:  strings.TrimRight(base, "/"),
		topic: topicFor(psk),
		aead:  keyFor(psk),
		http:  &http.Client{Transport: &http.Transport{DisableCompression: true}},
		out:   make(chan Message, 16),
		stop:  make(chan struct{}),
		seen:  make(map[string]time.Time),
	}
}

func (n *ntfyTransport) Name() string { return n.base }

func (n *ntfyTransport) Messages() <-chan Message { return n.out }

func (n *ntfyTransport) Start() { go n.loop() }

func (n *ntfyTransport) Close() error {
	n.once.Do(func() { close(n.stop) })
	return nil
}

func (n *ntfyTransport) loop() {
	attempt := 0
	for {
		select {
		case <-n.stop:
			return
		default:
		}
		if err := n.stream(); err != nil {
			select {
			case <-n.stop:
				return
			case <-time.After(backoff(attempt)):
			}
			attempt++
			continue
		}
		attempt = 0
	}
}

func (n *ntfyTransport) stream() error {
	url := n.base + "/" + n.topic + "/raw?since=all"
	req, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		return err
	}
	resp, err := n.http.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("ntfy: subscribe returned %s", resp.Status)
	}

	sc := bufio.NewScanner(resp.Body)
	sc.Buffer(make([]byte, 0, 8192), 1<<20)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" {
			continue
		}
		msg, ok := decodePayload(n.aead, line)
		if !ok || !n.fresh(msg.ID) {
			continue
		}
		select {
		case n.out <- msg:
		default:
		}
	}
	return sc.Err()
}

func (n *ntfyTransport) fresh(id string) bool {
	n.seenMu.Lock()
	defer n.seenMu.Unlock()
	if _, dup := n.seen[id]; dup {
		return false
	}
	n.seen[id] = time.Now()
	if len(n.seen) > 256 {
		for k, t := range n.seen {
			if time.Since(t) > 10*time.Minute {
				delete(n.seen, k)
			}
		}
	}
	return true
}

func (n *ntfyTransport) Publish(role, endpoint, endpoint6, instance string) error {
	body, err := encodePayload(n.aead, role, endpoint, endpoint6, instance)
	if err != nil {
		return err
	}
	req, err := http.NewRequest(http.MethodPost, n.base+"/"+n.topic, bytes.NewBufferString(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "text/plain")
	req.Header.Set("X-Cache", "yes")

	client := &http.Client{Timeout: 10 * time.Second}
	resp, err := client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	io.Copy(io.Discard, resp.Body)
	if resp.StatusCode/100 != 2 {
		return fmt.Errorf("ntfy: publish returned %s", resp.Status)
	}
	return nil
}
