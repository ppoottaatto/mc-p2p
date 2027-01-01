package tunnel

import (
	"context"
	"crypto/hmac"
	"errors"
	"io"
	"log"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"github.com/ppoottaatto/tuberl/tunnel/internal/kcp"
	"github.com/ppoottaatto/tuberl/tunnel/internal/proto"
)

// ClientConfig configures the client side tunnel.
type ClientConfig struct {
	// Server is the public endpoint of the home tunnel.
	Server string
	// PSK must match the server. Empty means anonymous (no authentication).
	PSK string
	// Anonymous connects without a secret; the tunnel must not be -psk-only.
	Anonymous bool
	// Punch sends PUNCH datagrams before the handshake to open NAT bindings.
	Punch bool
	// HandshakeTimeout bounds the HELLO/ACK exchange.
	HandshakeTimeout time.Duration
	// Verbose logs channel lifecycle.
	Verbose bool
}

// Client multiplexes several KCP channels over one UDP socket.
type Client struct {
	cfg  ClientConfig
	conn *net.UDPConn
	addr *net.UDPAddr
	log  *log.Logger

	wmu sync.Mutex
	mu  sync.Mutex

	channels map[uint32]*clientChannel
	started  bool
	stop     chan struct{}
}

type clientChannel struct {
	conv      uint32
	anonymous bool
	acked     bool
	stream    *kcp.Stream
	eph       *proto.Ephemeral
	keys      *proto.Keys
	nonceC    []byte
	ctrC      atomic.Uint64
	ready     chan error
	seen      atomic.Int64
	closed    atomic.Bool
}

// NewClient binds a UDP socket.
func NewClient(cfg ClientConfig, logger *log.Logger) (*Client, error) {
	if cfg.HandshakeTimeout <= 0 {
		cfg.HandshakeTimeout = 8 * time.Second
	}
	addr, err := net.ResolveUDPAddr("udp", cfg.Server)
	if err != nil {
		return nil, err
	}
	conn, err := net.ListenUDP("udp", nil)
	if err != nil {
		return nil, err
	}
	return &Client{
		cfg:      cfg,
		conn:     conn,
		addr:     addr,
		log:      logger,
		channels: make(map[uint32]*clientChannel),
		stop:     make(chan struct{}),
	}, nil
}

// LocalAddr is the local UDP endpoint used for punching and STUN.
func (c *Client) LocalAddr() *net.UDPAddr { return c.conn.LocalAddr().(*net.UDPAddr) }

// Conn exposes the socket for STUN discovery before Start is called.
func (c *Client) Conn() *net.UDPConn { return c.conn }

// Start launches the reader and timer goroutines.
func (c *Client) Start() {
	c.mu.Lock()
	if c.started {
		c.mu.Unlock()
		return
	}
	c.started = true
	c.mu.Unlock()
	go c.readLoop()
	go c.tickLoop()
}

// Close shuts the client down.
func (c *Client) Close() {
	close(c.stop)
	c.conn.Close()
}

// Open establishes one KCP channel and returns its stream.
func (c *Client) Open(ctx context.Context) (*kcp.Stream, error) {
	conv := uint32(time.Now().UnixNano()) ^ uint32(rand32())
	if conv == 0 {
		conv = 1
	}
	ch := &clientChannel{conv: conv, anonymous: c.cfg.Anonymous || c.cfg.PSK == "", ready: make(chan error, 1), nonceC: proto.Rand(16)}
	ch.stream = kcp.NewStream(conv, func(b []byte) error { return c.writeData(ch, b) })

	c.mu.Lock()
	c.channels[conv] = ch
	c.mu.Unlock()

	keep := false
	defer func() {
		if !keep {
			c.mu.Lock()
			delete(c.channels, conv)
			c.mu.Unlock()
		}
	}()

	if c.cfg.Punch {
		go c.punch(ch.conv)
	}

	deadline := time.Now().Add(c.cfg.HandshakeTimeout)
	t := time.NewTicker(200 * time.Millisecond)
	defer t.Stop()

	if err := c.sendHello(ch); err != nil {
		return nil, err
	}
	for {
		select {
		case err := <-ch.ready:
			if err != nil {
				return nil, err
			}
			keep = true
			return ch.stream, nil
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-t.C:
			if time.Now().After(deadline) {
				return nil, errors.New("handshake timeout")
			}
			if err := c.sendHello(ch); err != nil {
				return nil, err
			}
		}
	}
}

func (c *Client) punch(conv uint32) {
	t := time.NewTicker(120 * time.Millisecond)
	defer t.Stop()
	for i := 0; i < 12; i++ {
		select {
		case <-c.stop:
			return
		case <-t.C:
		}
		body := proto.Rand(8)
		buf := proto.AppendHeader(nil, proto.TypePunch, 0, 0)
		buf = append(buf, body...)
		c.writeTo(buf)
	}
}

func (c *Client) sendHello(ch *clientChannel) error {
	var body []byte
	if ch.anonymous {
		if ch.eph == nil {
			eph, err := proto.NewEphemeral()
			if err != nil {
				return err
			}
			ch.eph = eph
		}
		body = proto.AppendHello(proto.ModeECDH, ch.nonceC, ch.eph.Public(), "")
	} else {
		body = proto.AppendHello(proto.ModePSK, ch.nonceC, proto.HelloMAC(c.cfg.PSK, ch.conv, ch.nonceC), "")
	}
	buf := proto.AppendHeader(nil, proto.TypeHello, ch.conv, 0)
	buf = append(buf, body...)
	return c.writeTo(buf)
}

func (c *Client) writeData(ch *clientChannel, segment []byte) error {
	if ch.keys == nil {
		return errors.New("channel not ready")
	}
	ctr := ch.ctrC.Add(1) - 1
	sealed := ch.keys.Seal(segment, ctr, true)
	buf := make([]byte, 0, proto.HeaderLen+len(sealed))
	buf = proto.AppendHeader(buf, proto.TypeData, ch.conv, ctr)
	buf = append(buf, sealed...)
	return c.writeTo(buf)
}

func (c *Client) writeTo(b []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	_, err := c.conn.WriteToUDP(b, c.addr)
	return err
}

func (c *Client) readLoop() {
	buf := make([]byte, proto.MaxDatagram)
	for {
		n, _, err := c.conn.ReadFromUDP(buf)
		if err != nil {
			select {
			case <-c.stop:
				return
			default:
			}
			if errors.Is(err, net.ErrClosed) {
				return
			}
			continue
		}
		pkt, err := proto.Parse(buf[:n])
		if err != nil {
			continue
		}
		switch pkt.Type {
		case proto.TypeHelloAck:
			c.handleAck(pkt)
		case proto.TypeData:
			c.mu.Lock()
			ch := c.channels[pkt.Conv]
			c.mu.Unlock()
			if ch == nil || ch.keys == nil {
				continue
			}
			ch.seen.Store(time.Now().UnixMilli())
			plain, err := ch.keys.Open(pkt.Body, pkt.Counter, false)
			if err != nil {
				continue
			}
			ch.stream.HandlePacket(plain)
		case proto.TypeBye:
			c.mu.Lock()
			ch := c.channels[pkt.Conv]
			c.mu.Unlock()
			if ch != nil && ch.closed.CompareAndSwap(false, true) {
				ch.stream.Close()
			}
		}
	}
}

func (c *Client) handleAck(pkt proto.Packet) {
	nonceS, data, ok := proto.ParseAck(pkt.Body)
	if !ok {
		return
	}
	c.mu.Lock()
	ch := c.channels[pkt.Conv]
	c.mu.Unlock()
	if ch == nil || ch.acked {
		return
	}
	ch.acked = true

	if ch.anonymous {
		if ch.eph == nil {
			return
		}
		shared, err := ch.eph.Shared(data)
		if err != nil {
			select {
			case ch.ready <- errors.New("bad server key"):
			default:
			}
			return
		}
		ch.keys = proto.DeriveKeysFromSecret(shared, ch.nonceC, nonceS)
	} else {
		want := proto.AckMAC(c.cfg.PSK, pkt.Conv, ch.nonceC, nonceS)
		if !hmac.Equal(want, data) {
			select {
			case ch.ready <- errors.New("server failed authentication"):
			default:
			}
			return
		}
		ch.keys = proto.DeriveKeys(c.cfg.PSK, ch.nonceC, nonceS)
	}
	ch.seen.Store(time.Now().UnixMilli())
	select {
	case ch.ready <- nil:
	default:
	}
}

func (c *Client) tickLoop() {
	t := time.NewTicker(5 * time.Millisecond)
	defer t.Stop()
	for {
		select {
		case <-c.stop:
			return
		case <-t.C:
		}
		c.mu.Lock()
		chans := make([]*clientChannel, 0, len(c.channels))
		for _, ch := range c.channels {
			chans = append(chans, ch)
		}
		c.mu.Unlock()
		for _, ch := range chans {
			if ch.keys == nil {
				continue
			}
			ch.stream.Tick()
			if ch.stream.Closed() {
				if ch.closed.CompareAndSwap(false, true) {
					ch.stream.Close()
				}
			}
		}
	}
}

var randState atomic.Uint64

func rand32() uint32 {
	s := randState.Add(0x9E3779B97F4A7C15)
	s ^= s >> 30
	s *= 0xBF58476D1CE4E5B9
	s ^= s >> 27
	return uint32(s >> 32)
}

// RunBridge listens on a local TCP address and forwards every connection over
// a fresh KCP channel. This is exactly what the Fabric mod does inside the
// game process, which is why the tunnel can be tested against the real server
// with an unmodified client stack.
func RunBridge(cfg ClientConfig, listen string, logger *log.Logger) error {
	client, err := NewClient(cfg, logger)
	if err != nil {
		return err
	}
	client.Start()
	defer client.Close()

	ln, err := net.Listen("tcp", listen)
	if err != nil {
		return err
	}
	defer ln.Close()
	if logger != nil {
		logger.Printf("bridge listening on %s -> %s", ln.Addr(), redact(proto.EndpointOf(client.addr)))
	}

	for {
		conn, err := ln.Accept()
		if err != nil {
			return err
		}
		go func() {
			defer conn.Close()
			ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
			defer cancel()
			stream, err := client.Open(ctx)
			if err != nil {
				if logger != nil && cfg.Verbose {
					logger.Printf("channel failed: %v", err)
				}
				return
			}
			defer stream.Close()
			pipe(conn, stream)
		}()
	}
}

func pipe(tcp net.Conn, stream *kcp.Stream) {
	var once sync.Once
	done := make(chan struct{}, 2)
	go func() {
		io.Copy(stream, tcp)
		done <- struct{}{}
	}()
	go func() {
		io.Copy(tcp, stream)
		done <- struct{}{}
	}()
	<-done
	once.Do(func() {})
	tcp.Close()
	stream.Close()
	<-done
}
