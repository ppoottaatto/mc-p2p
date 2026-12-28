// Package proto defines the mc-p2p wire format: a 16 byte header, a PSK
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
	// ErrMagic is returned for datagrams that are not mc-p2p traffic.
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
	h := sha256.Sum256([]byte("mc-p2p-psk-v1|" + psk))
	return h[:]
}

func hmacOf(key []byte, parts ...[]byte) []byte {
	m := hmac.New(sha256.New, key)
	for _, p := range parts {
		m.Write(p)
	}
	return m.Sum(nil)
}

// HelloMAC authenticates a HELLO for conv with the client nonce.
func HelloMAC(psk string, conv uint32, nonceC []byte) []byte {
	var c [4]byte
	binary.BigEndian.PutUint32(c[:], conv)
	return hmacOf(PSKKey(psk), []byte("mk-hello"), c[:], nonceC)
}

// IsAnonymous reports whether a HELLO carries no authentication.
//
// A direct connection ("udp:host:port") has no shared secret to prove, so its
// HELLO sends 32 zero bytes instead of a MAC. An HMAC is never all zero, so the
// marker is unambiguous and the packet keeps its size.
func IsAnonymous(mac []byte) bool {
	if len(mac) != 32 {
		return false
	}
	for _, b := range mac {
		if b != 0 {
			return false
		}
	}
	return true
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
	master := hmacOf(PSKKey(psk), []byte("mk-session"), nonceC, nonceS)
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
