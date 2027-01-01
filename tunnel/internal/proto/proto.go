// Package proto defines the tuberl wire format: a 16 byte header, a PSK
// authenticated handshake and AES-GCM protected KCP payloads.
//
// Every datagram looks like:
//
//	0..1   magic  'M' 'K'
//	2      version (1)
//	3      type
//	4..7   conv        (channel id, big endian)
//	8..15  counter     (big endian, only meaningful for DATA)
//	16..   body
//
// The counter doubles as the AES-GCM nonce, which keeps DATA packets
// independent of arrival order (KCP may reorder datagrams freely).
package proto

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
)

const (
	Magic0  byte = 'M'
	Magic1  byte = 'K'
	Version byte = 1
	// HeaderLen is the fixed outer header size.
	HeaderLen = 16

	// TypePunch opens a NAT binding and probes reachability.
	TypePunch byte = 1
	// TypePunchAck answers a punch, which also opens the responder's binding.
	TypePunchAck byte = 2
	// TypeHello starts a channel (client to server).
	TypeHello byte = 3
	// TypeHelloAck accepts a channel (server to client).
	TypeHelloAck byte = 4
	// TypeData carries an encrypted KCP segment.
	TypeData byte = 5
	// TypeBye closes a channel.
	TypeBye byte = 6

	// MaxDatagram is the largest datagram either side emits.
	MaxDatagram = 1500
)

var (
	// ErrShort is returned for truncated datagrams.
	ErrShort = errors.New("proto: short datagram")
	// ErrMagic is returned for datagrams that are not tuberl traffic.
	ErrMagic = errors.New("proto: bad magic")
	// ErrAuth is returned when authentication fails.
	ErrAuth = errors.New("proto: authentication failed")
)

// Packet is a decoded datagram.
type Packet struct {
	Type    byte
	Conv    uint32
	Counter uint64
	Body    []byte
}

// TxID identifies a handshake nonce.
type TxID [16]byte

// AppendHeader writes a header for the given packet.
func AppendHeader(dst []byte, typ byte, conv uint32, counter uint64) []byte {
	dst = append(dst, Magic0, Magic1, Version, typ)
	dst = binary.BigEndian.AppendUint32(dst, conv)
	dst = binary.BigEndian.AppendUint64(dst, counter)
	return dst
}

// Parse decodes a datagram. The returned Body aliases b.
func Parse(b []byte) (Packet, error) {
	if len(b) < HeaderLen {
		return Packet{}, ErrShort
	}
	if b[0] != Magic0 || b[1] != Magic1 {
		return Packet{}, ErrMagic
	}
	if b[2] != Version {
		return Packet{}, fmt.Errorf("proto: unsupported version %d", b[2])
	}
	return Packet{
		Type:    b[3],
		Conv:    binary.BigEndian.Uint32(b[4:]),
		Counter: binary.BigEndian.Uint64(b[8:]),
		Body:    b[HeaderLen:],
	}, nil
}

// PSKKey derives the 32 byte root key from the shared passphrase.
func PSKKey(psk string) []byte {
	h := sha256.Sum256([]byte("tuberl-psk-v1|" + psk))
	return h[:]
}

func hmacOf(key []byte, parts ...[]byte) []byte {
	m := hmac.New(sha256.New, key)
	for _, p := range parts {
		m.Write(p)
	}
	return m.Sum(nil)
}

// Handshake modes carried in the first byte of a HELLO.
const (
	// ModeECDH derives the session key from an ephemeral X25519 exchange, the
	// way the vanilla client does it: no shared secret, no authentication, but
	// the traffic is encrypted.
	ModeECDH byte = 0
	// ModePSK authenticates with the shared secret.
	ModePSK byte = 1
)

// Hello is a parsed handshake.
type Hello struct {
	Mode  byte
	Nonce []byte
	Data  []byte // HMAC in ModePSK, X25519 public key in ModeECDH
	// ClientAddr is the public "ip:port" the client believes it has, when it
	// reported one. It can only come from the client: a tunnel in front of the
	// server rewrites the source address, so the server cannot see it.
	ClientAddr string
}

// AppendHello builds a HELLO body. An empty clientAddr keeps the 49 byte form,
// so older servers and clients keep working.
func AppendHello(mode byte, nonce, data []byte, clientAddr string) []byte {
	out := make([]byte, 0, 2+1+len(nonce)+len(data)+len(clientAddr))
	out = append(out, mode)
	out = append(out, nonce...)
	out = append(out, data...)
	if clientAddr != "" && len(clientAddr) < 64 {
		out = append(out, 0x01, byte(len(clientAddr)))
		out = append(out, clientAddr...)
	}
	return out
}

// ParseHello accepts both the current 49 byte form and the older 48 byte one,
// which carried the MAC directly after the nonce.
func ParseHello(body []byte) (Hello, bool) {
	if len(body) >= 1+16+32 {
		hello := Hello{Mode: body[0], Nonce: body[1:17], Data: body[17 : 1+16+32]}
		if rest := body[49:]; len(rest) >= 2 && rest[0] == 0x01 && int(rest[1])+2 <= len(rest) {
			if addr := string(rest[2 : 2+int(rest[1])]); net.ParseIP(hostPart(addr)) != nil {
				hello.ClientAddr = addr
			}
		}
		return hello, true
	}
	if len(body) >= 48 {
		return Hello{Mode: ModePSK, Nonce: body[0:16], Data: body[16:48]}, true
	}
	return Hello{}, false
}

// AppendAck builds a HELLO_ACK body: server nonce followed by the MAC (ModePSK)
// or the server's ephemeral public key (ModeECDH).
func AppendAck(nonceS, data []byte) []byte {
	out := make([]byte, 0, len(nonceS)+len(data))
	out = append(out, nonceS...)
	out = append(out, data...)
	return out
}

// ParseAck splits a HELLO_ACK body.
func ParseAck(body []byte) (nonceS, data []byte, ok bool) {
	if len(body) < 48 {
		return nil, nil, false
	}
	return body[:16], body[16:48], true
}

// Ephemeral is one half of an X25519 exchange.
type Ephemeral struct {
	priv *ecdh.PrivateKey
}

// NewEphemeral generates a key pair.
func NewEphemeral() (*Ephemeral, error) {
	priv, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return nil, err
	}
	return &Ephemeral{priv: priv}, nil
}

// Public returns the 32 byte public key.
func (e *Ephemeral) Public() []byte {
	return e.priv.PublicKey().Bytes()
}

// Shared computes the 32 byte shared secret with the peer's public key.
func (e *Ephemeral) Shared(peer []byte) ([]byte, error) {
	pub, err := ecdh.X25519().NewPublicKey(peer)
	if err != nil {
		return nil, err
	}
	return e.priv.ECDH(pub)
}

// HelloMAC authenticates a HELLO for conv with the client nonce.
func HelloMAC(psk string, conv uint32, nonceC []byte) []byte {
	var c [4]byte
	binary.BigEndian.PutUint32(c[:], conv)
	return hmacOf(PSKKey(psk), []byte("mk-hello"), c[:], nonceC)
}

// AckMAC authenticates the server's answer, binding both nonces.
func AckMAC(psk string, conv uint32, nonceC, nonceS []byte) []byte {
	var c [4]byte
	binary.BigEndian.PutUint32(c[:], conv)
	return hmacOf(PSKKey(psk), []byte("mk-ack"), c[:], nonceC, nonceS)
}

// Keys holds the two directional AES-GCM contexts of one channel.
type Keys struct {
	c2s cipher.AEAD
	s2c cipher.AEAD
}

func subkey(master []byte, label string) cipher.AEAD {
	k := hmacOf(master, []byte(label))[:16]
	block, err := aes.NewCipher(k)
	if err != nil {
		panic(err)
	}
	aead, err := cipher.NewGCM(block)
	if err != nil {
		panic(err)
	}
	return aead
}

// DeriveKeys builds the directional keys from the PSK and both nonces.
func DeriveKeys(psk string, nonceC, nonceS []byte) *Keys {
	return DeriveKeysFromSecret(PSKKey(psk), nonceC, nonceS)
}

// DeriveKeysFromSecret builds the directional keys from a raw session secret,
// which is either the PSK or the X25519 shared secret.
func DeriveKeysFromSecret(secret, nonceC, nonceS []byte) *Keys {
	master := hmacOf(secret, []byte("mk-session"), nonceC, nonceS)
	return &Keys{
		c2s: subkey(master, "c2s"),
		s2c: subkey(master, "s2c"),
	}
}

func nonce(prefix byte, counter uint64) []byte {
	n := make([]byte, 12)
	n[0] = prefix
	binary.BigEndian.PutUint64(n[4:], counter)
	return n
}

// Seal encrypts plaintext in the client to server direction.
func (k *Keys) Seal(plaintext []byte, counter uint64, fromClient bool) []byte {
	aead := k.s2c
	prefix := byte('s')
	if fromClient {
		aead = k.c2s
		prefix = byte('c')
	}
	out := make([]byte, 0, len(plaintext)+aead.Overhead())
	return aead.Seal(out, nonce(prefix, counter), plaintext, nil)
}

// Open decrypts a payload; fromClient describes the direction it travelled.
func (k *Keys) Open(ciphertext []byte, counter uint64, fromClient bool) ([]byte, error) {
	aead := k.s2c
	prefix := byte('s')
	if fromClient {
		aead = k.c2s
		prefix = byte('c')
	}
	out, err := aead.Open(nil, nonce(prefix, counter), ciphertext, nil)
	if err != nil {
		return nil, ErrAuth
	}
	return out, nil
}

// Rand fills a buffer with cryptographically strong random bytes.
func Rand(n int) []byte {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return b
}

// EndpointOf formats an address as ip:port.
func EndpointOf(a *net.UDPAddr) string {
	return net.JoinHostPort(a.IP.String(), strconv.Itoa(a.Port))
}

// ParseEndpoint parses ip:port or host:port.
func ParseEndpoint(s string) (*net.UDPAddr, error) {
	host, portStr, err := net.SplitHostPort(strings.TrimSpace(s))
	if err != nil {
		return nil, err
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port <= 0 || port > 65535 {
		return nil, fmt.Errorf("proto: bad port %q", portStr)
	}
	return net.ResolveUDPAddr("udp", net.JoinHostPort(host, strconv.Itoa(port)))
}

// hostPart strips the port from "host:port", tolerating "[v6]:port".
func hostPart(endpoint string) string {
	if host, _, err := net.SplitHostPort(endpoint); err == nil {
		return host
	}
	return endpoint
}
