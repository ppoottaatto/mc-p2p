// Package kcp is an independent, dependency free implementation of the KCP
// reliable transport protocol (https://github.com/skywind3000/kcp).
//
// Only the pieces the tuberl tunnel needs are implemented:
//
//   - the exact 24 byte KCP wire header, so this implementation interoperates
//     with any other plain (non FEC) KCP peer,
//   - reliable, ordered, message oriented delivery,
//   - no congestion control (the link is a single, already paced path),
//   - immediate flushing: a packet handed to Write() leaves the socket in the
//     same call instead of waiting for the next 10 ms tick.
//
// The Java counterpart (transport/src/main/java/tuberld/kcp/Kcp.java) mirrors
// this file; both are covered by an interop test.
package kcp

import (
	"encoding/binary"
	"fmt"
)

const (
	cmdPush uint8 = 81
	cmdAck  uint8 = 82
	cmdWask uint8 = 83
	cmdWins uint8 = 84
	cmdAsk  uint8 = 85

	// Overhead is the size of the KCP segment header.
	Overhead = 24

	rtoDef = 200
	rtoMax = 60000

	// deadAfter is how long a channel may make no progress at all before it is
	// declared dead. A real path can lose a burst and stall acknowledgements
	// for a while; killing the session (which drops the player) is worse than
	// waiting, so this is measured in seconds, not in retransmissions.
	deadAfter = 20_000

	// mtuDefault leaves room for the 16 byte outer header and the 16 byte GCM
	// tag inside the 1280 byte minimum IPv6 MTU, so a packet can never be
	// silently dropped for being too large. That costs a few percent more
	// packets and keeps connections alive on paths with a reduced MTU (PPPoE,
	// UDP tunnels, mobile links), where the symptom is exactly "handshake works,
	// then everything stalls the moment real data flows".
	mtuDefault = 1200
)

// Segment is a single KCP segment. Segments are stored by value; data is
// always owned by the queue (it is copied on the way in).
type Segment struct {
	conv uint32
	cmd  uint8
	frg  uint8
	wnd  uint16
	ts   uint32
	sn   uint32
	una  uint32
	data []byte

	resendts uint32
	rto      uint32
	fastack  uint32
	xmit     uint32
}

type ackItem struct{ sn, ts uint32 }

// KCP is one reliable channel identified by conv. It is not safe for
// concurrent use.
type KCP struct {
	conv uint32
	mtu  int
	mss  int

	dead bool

	sndUna uint32
	sndNxt uint32
	rcvNxt uint32

	sndQueue []Segment
	rcvQueue []Segment
	sndBuf   []Segment
	rcvBuf   []Segment

	sndWnd int
	rcvWnd int
	rmtWnd int
	cwnd   int

	interval int32
	tsFlush  uint32
	tsNow    uint32

	nodelay    int
	fastResend int
	nocwnd     bool
	minrto     uint32
	rto        uint32
	// lastProgress is when sndUna last moved; only a channel that makes no
	// progress for deadAfter is declared dead.
	lastProgress uint32

	rxSmRtt  int32
	rxRttVar int32
	rxSrtt   int32

	acklist   []ackItem
	tsProbe   uint32
	probeWait uint32

	output func([]byte)
	buf    []byte
}

// NewKCP creates a channel. output is invoked with an encoded segment and must
// transmit it synchronously; the slice is only valid during the call.
func NewKCP(conv uint32, output func([]byte)) *KCP {
	k := &KCP{
		conv:       conv,
		sndWnd:     512,
		rcvWnd:     512,
		rmtWnd:     128,
		cwnd:       0x7fffffff,
		nodelay:    1,
		fastResend: 2,
		interval:   5,
		rto:        rtoDef,
		minrto:     25,
		probeWait:  rtoDef,
		output:     output,
	}
	k.SetMtu(mtuDefault)
	k.acklist = make([]ackItem, 0, 64)
	return k
}

// SetMtu configures the maximum segment size, header included.
func (k *KCP) SetMtu(mtu int) int {
	if mtu < Overhead+32 {
		mtu = Overhead + 32
	}
	k.mtu = mtu
	k.mss = mtu - Overhead
	k.buf = make([]byte, mtu)
	return 0
}

// NoDelay mirrors ikcp_nodelay.
func (k *KCP) NoDelay(nodelay, interval, resend, nc int) {
	if nodelay >= 0 {
		k.nodelay = nodelay
		if nodelay != 0 {
			k.minrto = 25
		}
	}
	if interval >= 0 {
		k.interval = int32(interval)
	}
	if resend >= 0 {
		k.fastResend = resend
	}
	if nc >= 0 {
		k.nocwnd = nc != 0
	}
}

// WndSize configures the windows, in segments.
func (k *KCP) WndSize(sndwnd, rcvwnd int) {
	if sndwnd > 0 {
		k.sndWnd = sndwnd
	}
	if rcvwnd > 0 {
		k.rcvWnd = rcvwnd
	}
}

// SetMinRTO raises (never lowers) the retransmission floor.
func (k *KCP) SetMinRTO(ms uint32) {
	if ms < 10 {
		ms = 10
	}
	k.minrto = ms
	k.rto = ms
}

// WaitSnd returns the number of unacknowledged segments.
func (k *KCP) WaitSnd() int { return len(k.sndBuf) + len(k.sndQueue) }

// Dead reports whether the channel gave up retransmitting.
func (k *KCP) Dead() bool { return k.dead }

// SetNow updates the millisecond clock; call before Send/Flush.
func (k *KCP) SetNow(now uint32) { k.tsNow = now }

func (k *KCP) outputSegment(s *Segment) {
	n := Overhead + len(s.data)
	if n > len(k.buf) {
		k.buf = make([]byte, n)
	}
	binary.BigEndian.PutUint32(k.buf[0:], s.conv)
	k.buf[4] = s.cmd
	k.buf[5] = s.frg
	binary.BigEndian.PutUint16(k.buf[6:], s.wnd)
	binary.BigEndian.PutUint32(k.buf[8:], s.ts)
	binary.BigEndian.PutUint32(k.buf[12:], s.sn)
	binary.BigEndian.PutUint32(k.buf[16:], s.una)
	binary.BigEndian.PutUint32(k.buf[20:], uint32(len(s.data)))
	copy(k.buf[Overhead:], s.data)
	k.output(k.buf[:n])
}

// PeekSize returns the size of the next complete message, or -1.
func (k *KCP) PeekSize() int {
	if len(k.rcvQueue) == 0 {
		return -1
	}
	seg := &k.rcvQueue[0]
	if seg.frg == 0 {
		return len(seg.data)
	}
	if len(k.rcvQueue) < int(seg.frg)+1 {
		return -1
	}
	length := 0
	for i := 0; i <= int(seg.frg); i++ {
		length += len(k.rcvQueue[i].data)
	}
	return length
}

// Recv copies one complete message into buffer and returns its length, or -1
// when no complete message is queued.
func (k *KCP) Recv(buffer []byte) int {
	if len(k.rcvQueue) == 0 {
		return -1
	}
	peeksize := k.PeekSize()
	if peeksize < 0 || peeksize > len(buffer) {
		return -1
	}
	offset := 0
	for len(k.rcvQueue) > 0 {
		seg := k.rcvQueue[0]
		copy(buffer[offset:], seg.data)
		offset += len(seg.data)
		k.rcvQueue = k.rcvQueue[1:]
		if seg.frg == 0 {
			break
		}
	}
	// rcvNxt already points past this message: moveRcvBuf advanced it when the
	// message entered rcvQueue.
	k.moveRcvBuf()
	return offset
}

func (k *KCP) moveRcvBuf() {
	for len(k.rcvBuf) > 0 && k.rcvNxt == k.rcvBuf[0].sn {
		k.rcvQueue = append(k.rcvQueue, k.rcvBuf[0])
		k.rcvBuf = k.rcvBuf[1:]
		k.rcvNxt++
	}
}

// Send queues a message, splitting it into mss sized fragments.
func (k *KCP) Send(buffer []byte) int {
	if k.dead {
		return -1
	}
	size := len(buffer)
	count := (size + k.mss - 1) / k.mss
	if count == 0 {
		count = 1
	}
	if count > 255 {
		return -2
	}
	for i := 0; i < count; i++ {
		n := size
		if n > k.mss {
			n = k.mss
		}
		chunk := make([]byte, n)
		copy(chunk, buffer[:n])
		buffer = buffer[n:]
		size -= n
		k.sndQueue = append(k.sndQueue, Segment{
			frg:  uint8(count - i - 1),
			data: chunk,
		})
	}
	return 0
}

func (k *KCP) updateAck(rtt int32) {
	if rtt <= 0 {
		rtt = 1
	}
	if k.rxSrtt == 0 {
		k.rxSrtt = rtt
		k.rxRttVar = rtt / 2
	} else {
		delta := k.rxSrtt - rtt
		if delta < 0 {
			delta = -delta
		}
		k.rxRttVar = (3*k.rxRttVar + delta) / 4
		k.rxSrtt = (7*k.rxSrtt + rtt) / 8
		if k.rxSrtt < 1 {
			k.rxSrtt = 1
		}
	}
	rto := k.rxSrtt + 4*k.rxRttVar
	if rto < int32(k.minrto) {
		rto = int32(k.minrto)
	}
	if rto > rtoMax {
		rto = rtoMax
	}
	k.rto = uint32(rto)
}

func (k *KCP) shrinkBuf() {
	if len(k.sndBuf) > 0 {
		k.sndUna = k.sndBuf[0].sn
	} else {
		k.sndUna = k.sndNxt
	}
}

func (k *KCP) parseAck(sn uint32) {
	if int32(sn-k.sndUna) < 0 || int32(sn-k.sndNxt) >= 0 {
		return
	}
	// Only the exact segment is acknowledged here; cumulative removal is done
	// by parseUna() from the una field of every incoming segment.
	for i := 0; i < len(k.sndBuf); i++ {
		seg := k.sndBuf[i]
		if seg.sn == sn {
			if int32(k.tsNow-seg.ts) >= 0 {
				k.updateAck(int32(k.tsNow - seg.ts))
			}
			k.sndBuf = append(k.sndBuf[:i], k.sndBuf[i+1:]...)
			break
		}
		if int32(sn-seg.sn) < 0 {
			break
		}
	}
	k.shrinkBuf()
}

func (k *KCP) parseUna(una uint32) {
	for len(k.sndBuf) > 0 && int32(una-k.sndBuf[0].sn) > 0 {
		k.sndBuf = k.sndBuf[1:]
	}
}

func (k *KCP) parseFastack(sn uint32) {
	if int32(sn-k.sndUna) < 0 {
		return
	}
	for i := range k.sndBuf {
		if int32(sn-k.sndBuf[i].sn) < 0 {
			break
		}
		if sn != k.sndBuf[i].sn {
			k.sndBuf[i].fastack++
		}
	}
}

func (k *KCP) parseData(seg Segment) bool {
	sn := seg.sn
	if int32(sn-k.rcvNxt+uint32(k.rcvWnd)) < 0 {
		return false
	}
	insertIdx := len(k.rcvBuf)
	for i := len(k.rcvBuf) - 1; i >= 0; i-- {
		cur := k.rcvBuf[i]
		if cur.sn == sn {
			return false
		}
		if int32(sn-cur.sn) > 0 {
			insertIdx = i + 1
			break
		}
		insertIdx = i
	}
	if insertIdx >= len(k.rcvBuf) {
		k.rcvBuf = append(k.rcvBuf, seg)
	} else {
		k.rcvBuf = append(k.rcvBuf, Segment{})
		copy(k.rcvBuf[insertIdx+1:], k.rcvBuf[insertIdx:])
		k.rcvBuf[insertIdx] = seg
	}
	if seg.sn == k.rcvNxt {
		k.moveRcvBuf()
	}
	return true
}

// Input feeds one datagram received from the network back into KCP.
func (k *KCP) Input(data []byte, ackNoDelay bool) int {
	if k.dead || len(data) < Overhead {
		return -1
	}
	prevUna := k.sndUna
	segs := 0

	for off := 0; off+Overhead <= len(data); {
		conv := binary.BigEndian.Uint32(data[off:])
		if conv != k.conv {
			return -1
		}
		cmd := data[off+4]
		frg := data[off+5]
		wnd := binary.BigEndian.Uint16(data[off+6:])
		ts := binary.BigEndian.Uint32(data[off+8:])
		sn := binary.BigEndian.Uint32(data[off+12:])
		una := binary.BigEndian.Uint32(data[off+16:])
		length := int(binary.BigEndian.Uint32(data[off+20:]))
		if off+Overhead+length > len(data) {
			return -1
		}
		payload := data[off+Overhead : off+Overhead+length]
		off += Overhead + length
		segs++

		if int32(una-k.sndUna) > 0 && int32(una-k.sndNxt) <= 0 {
			k.sndUna = una
		}
		// The peer's advertised window may legitimately be zero, which means
		// "stop sending until I drain". Ignoring that overruns the receiver and
		// makes it drop segments.
		k.rmtWnd = int(wnd)

		switch cmd {
		case cmdPush:
			// Only acknowledge what actually fits in the receive window: a
			// segment we drop must NOT be acknowledged, or the sender removes
			// it from its buffer and the stream keeps a hole forever.
			if int32(sn-(k.rcvNxt+uint32(k.rcvWnd))) < 0 {
				k.ackPush(sn, ts)
				if int32(sn-k.rcvNxt) >= 0 {
					buf := make([]byte, len(payload))
					copy(buf, payload)
					k.parseData(Segment{conv: conv, cmd: cmd, frg: frg, wnd: wnd, ts: ts, sn: sn, una: una, data: buf})
				}
			}
		case cmdAck:
			k.parseAck(sn)
			k.parseFastack(sn)
		case cmdWask:
			k.ackPush(sn, ts)
		case cmdWins, cmdAsk:
			// unused
		}
	}

	if int32(k.sndUna-prevUna) > 0 {
		k.parseUna(k.sndUna)
		k.lastProgress = k.tsNow
	}
	k.moveRcvBuf()

	if ackNoDelay && len(k.acklist) > 0 {
		k.flushAcks()
	}
	return segs
}

func (k *KCP) ackPush(sn, ts uint32) {
	k.acklist = append(k.acklist, ackItem{sn, ts})
}

func (k *KCP) flushAcks() {
	var seg Segment
	seg.conv = k.conv
	seg.cmd = cmdAck
	seg.wnd = uint16(k.wndUnused())
	seg.una = k.rcvNxt
	for _, a := range k.acklist {
		s := seg
		s.sn = a.sn
		s.ts = a.ts
		k.outputSegment(&s)
	}
	k.acklist = k.acklist[:0]
}

// Flush transmits everything pending immediately.
func (k *KCP) Flush() {
	if k.dead {
		return
	}
	k.flush()
}

func (k *KCP) flush() {
	now := k.tsNow
	if k.lastProgress == 0 {
		k.lastProgress = now
	}
	if len(k.sndBuf) > 0 && int32(now-k.lastProgress) > deadAfter {
		k.dead = true
	}
	var seg Segment
	seg.conv = k.conv
	seg.cmd = cmdAck
	seg.wnd = uint16(k.wndUnused())
	seg.una = k.rcvNxt

	k.flushAcks()

	// window probe
	if k.rmtWnd == 0 {
		if k.tsProbe == 0 {
			k.tsProbe = now
		}
		if int32(now-k.tsProbe) >= int32(k.probeWait) {
			k.tsProbe = now
			if k.probeWait < rtoMax/2 {
				k.probeWait *= 2
			} else {
				k.probeWait = rtoMax
			}
			s := seg
			s.cmd = cmdWask
			k.outputSegment(&s)
		}
	} else {
		k.probeWait = rtoDef
	}

	cwnd := k.sndWnd
	if k.rmtWnd < cwnd {
		cwnd = k.rmtWnd
	}
	if !k.nocwnd && k.cwnd < cwnd {
		cwnd = k.cwnd
	}
	if cwnd < 1 {
		cwnd = 1
	}

	newSegs := 0
	for k.sndNxt < k.sndUna+uint32(cwnd) && len(k.sndQueue) > 0 {
		s := k.sndQueue[0]
		k.sndQueue = k.sndQueue[1:]
		s.conv = k.conv
		s.cmd = cmdPush
		s.wnd = seg.wnd
		s.ts = now
		s.sn = k.sndNxt
		s.una = k.rcvNxt
		s.rto = k.rto
		s.resendts = now + s.rto
		k.sndNxt++
		k.sndBuf = append(k.sndBuf, s)
		newSegs++
	}

	resent := uint32(k.fastResend)
	for i := range k.sndBuf {
		s := &k.sndBuf[i]
		needsend := false

		if s.xmit == 0 {
			needsend = true
			s.xmit++
			s.rto = k.rto
			s.resendts = now + s.rto
		} else if int32(now-s.resendts) >= 0 {
			needsend = true
			s.xmit++
			if s.rto < rtoMax/2 {
				s.rto += s.rto / 2
			} else {
				s.rto = rtoMax
			}
			s.resendts = now + s.rto
		} else if s.fastack >= resent {
			needsend = true
			s.xmit++
			s.fastack = 0
			s.resendts = now + s.rto
		} else if s.fastack > 0 && newSegs > 0 {
			needsend = true
			s.xmit++
			s.fastack = 0
			s.resendts = now + s.rto
		}

		if needsend {
			s.ts = now
			s.wnd = seg.wnd
			s.una = k.rcvNxt
			k.outputSegment(s)
		}
	}
	k.tsFlush = now + uint32(k.interval)
}

func (k *KCP) wndUnused() int {
	if len(k.rcvQueue) < k.rcvWnd {
		return k.rcvWnd - len(k.rcvQueue)
	}
	return 0
}

// Update advances timers; call it at least once per interval.
func (k *KCP) Update(now uint32) {
	k.tsNow = now
	slap := int32(now - k.tsFlush)
	if slap >= 10000 || slap < -10000 {
		k.tsFlush = now
		slap = 0
	}
	if slap >= 0 {
		k.flush()
	}
}

// Check returns the next absolute time at which Update must be called.
func (k *KCP) Check(now uint32) uint32 {
	tsFlush := k.tsFlush
	if int32(now-tsFlush) >= 10000 || int32(now-tsFlush) < -10000 {
		tsFlush = now
	}
	minimal := now + uint32(k.interval)
	if int32(tsFlush-now) >= 0 && int32(tsFlush-now) < int32(minimal-now) {
		minimal = tsFlush
	}
	for i := range k.sndBuf {
		need := k.sndBuf[i].resendts
		if int32(need-now) >= 0 && int32(need-now) < int32(minimal-now) {
			minimal = need
		}
	}
	return minimal
}

// Debug renders the channel state, for tests only.
func (k *KCP) Debug() string {
	return fmt.Sprintf("dead=%v sndUna=%d sndNxt=%d rcvNxt=%d sndQueue=%d sndBuf=%d rcvBuf=%d rcvQueue=%d rto=%d minrto=%d now=%d flush=%d",
		k.dead, k.sndUna, k.sndNxt, k.rcvNxt, len(k.sndQueue), len(k.sndBuf), len(k.rcvBuf), len(k.rcvQueue),
		k.rto, k.minrto, k.tsNow, k.tsFlush) + fmt.Sprintf(" maxxmit=%d rmtWnd=%d cwnd=%d", k.maxXmitOf(), k.rmtWnd, k.cwnd)
}

func (k *KCP) maxXmitOf() uint32 {
	var m uint32
	for i := range k.sndBuf {
		if k.sndBuf[i].xmit > m {
			m = k.sndBuf[i].xmit
		}
	}
	return m
}
