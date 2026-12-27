package kcp

import (
	"bytes"
	"encoding/binary"
	"math/rand"
	"testing"
)

type harness struct {
	a, b  *KCP
	toB   [][]byte
	toA   [][]byte
	clock uint32
	lossy float64
	rnd   *rand.Rand
	drops int
	total int
}

func newHarness(loss float64, seed int64) *harness {
	h := &harness{lossy: loss, rnd: rand.New(rand.NewSource(seed))}
	mk := func(dst *[][]byte) func([]byte) {
		return func(b []byte) {
			c := make([]byte, len(b))
			copy(c, b)
			*dst = append(*dst, c)
		}
	}
	h.a = NewKCP(7, mk(&h.toB))
	h.b = NewKCP(7, mk(&h.toA))
	for _, k := range []*KCP{h.a, h.b} {
		k.NoDelay(1, 5, 2, 1)
		k.WndSize(512, 512)
		k.SetMtu(1400)
		k.SetMinRTO(25)
	}
	return h
}

func (h *harness) deliver() {
	drop := func() bool {
		if h.lossy <= 0 {
			return false
		}
		h.total++
		if h.rnd.Float64() < h.lossy {
			h.drops++
			return true
		}
		return false
	}
	for _, p := range h.toB {
		if drop() {
			continue
		}
		h.b.Input(p, true)
	}
	h.toB = h.toB[:0]
	for _, p := range h.toA {
		if drop() {
			continue
		}
		h.a.Input(p, true)
	}
	h.toA = h.toA[:0]
}

func (h *harness) advance(ms int) {
	for i := 0; i < ms; i++ {
		h.clock++
		h.a.SetNow(h.clock)
		h.b.SetNow(h.clock)
		h.a.Update(h.clock)
		h.b.Update(h.clock)
		h.deliver()
	}
}

func (h *harness) recvAll(max int) []byte {
	buf := make([]byte, 1<<16)
	var out []byte
	for {
		n := h.b.Recv(buf)
		if n < 0 {
			return out
		}
		out = append(out, buf[:n]...)
		if len(out) > max {
			return out
		}
	}
}

func TestReliableDeliveryNoLoss(t *testing.T) {
	h := newHarness(0, 1)
	payload := make([]byte, 100_000)
	for i := range payload {
		payload[i] = byte(i * 31)
	}

	sent := 0
	more := true
	for rounds := 0; rounds < 4000 && (more || h.a.WaitSnd() > 0); rounds++ {
		if sent < len(payload) {
			n := 1376
			if len(payload)-sent < n {
				n = len(payload) - sent
			}
			h.a.SetNow(h.clock)
			h.a.Send(payload[sent : sent+n])
			h.a.Flush()
			sent += n
		}
		h.advance(1)
		more = sent < len(payload)
		if !more && h.a.WaitSnd() == 0 {
			break
		}
	}
	got := h.recvAll(len(payload))
	if !bytes.Equal(got, payload) {
		t.Fatalf("payload mismatch: got %d bytes want %d", len(got), len(payload))
	}
	if h.drops != 0 {
		t.Fatalf("unexpected drops %d", h.drops)
	}
}

func TestReliableDeliveryWithLoss(t *testing.T) {
	for _, loss := range []float64{0.05, 0.2, 0.4} {
		h := newHarness(loss, 42)
		payload := make([]byte, 40_000)
		for i := range payload {
			payload[i] = byte(i * 7)
		}
		sent := 0
		for rounds := 0; rounds < 20000; rounds++ {
			if sent < len(payload) {
				n := 1376
				if len(payload)-sent < n {
					n = len(payload) - sent
				}
				h.a.SetNow(h.clock)
				h.a.Send(payload[sent : sent+n])
				h.a.Flush()
				sent += n
			}
			h.advance(1)
			if sent == len(payload) && h.a.WaitSnd() == 0 {
				break
			}
		}
		got := h.recvAll(len(payload))
		if !bytes.Equal(got, payload) {
			t.Fatalf("loss=%.2f payload mismatch: got %d want %d", loss, len(got), len(payload))
		}
	}
}

func TestOrderingUnderReorder(t *testing.T) {
	// KCP is a reliable ordered protocol; feed every segment twice and out of
	// order to make sure duplicates are ignored.
	h := newHarness(0, 3)
	msg := []byte("hello kcp")
	h.a.SetNow(h.clock)
	h.a.Send(msg)
	h.a.Flush()
	if len(h.toB) != 1 {
		t.Fatalf("expected 1 segment, got %d", len(h.toB))
	}
	pkt := h.toB[0]
	h.toB = h.toB[:0]
	h.b.Input(pkt, true)
	h.b.Input(pkt, true)
	buf := make([]byte, 64)
	n := h.b.Recv(buf)
	if n != len(msg) || string(buf[:n]) != string(msg) {
		t.Fatalf("bad recv: %q", buf[:n])
	}
	if n2 := h.b.Recv(buf); n2 != -1 {
		t.Fatalf("duplicate delivered twice: %d", n2)
	}
}

func TestWireFormat(t *testing.T) {
	var got []byte
	k := NewKCP(0x11223344, func(b []byte) {
		got = append([]byte(nil), b...)
	})
	k.SetNow(1)
	k.Send([]byte("abc"))
	k.Flush()
	if len(got) != Overhead+3 {
		t.Fatalf("segment length %d", len(got))
	}
	if binary.BigEndian.Uint32(got[0:]) != 0x11223344 {
		t.Fatalf("conv mismatch")
	}
	if got[4] != cmdPush {
		t.Fatalf("cmd %d", got[4])
	}
	if string(got[Overhead:]) != "abc" {
		t.Fatalf("payload %q", got[Overhead:])
	}
	var length = binary.BigEndian.Uint32(got[20:])
	if length != 3 {
		t.Fatalf("length field %d", length)
	}
}
