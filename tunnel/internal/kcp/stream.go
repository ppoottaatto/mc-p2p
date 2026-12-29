package kcp

import (
	"errors"
	"sync"
	"time"
)

// ErrClosed is returned by operations on a closed stream.
var ErrClosed = errors.New("kcp: stream closed")

// maxBuffered caps the bytes buffered for the consumer. When the application
// cannot keep up, data simply stays queued inside KCP and back pressure
// propagates through the KCP receive window.
const maxBuffered = 1 << 20

// sndHighWater is the number of unacknowledged segments after which Write
// blocks; writeChunk bounds how much is handed to KCP per flush.
const (
	sndHighWater = 128
	writeChunk   = 32 * 1024
)

// Stream adapts a KCP channel to a byte stream (io.Reader/io.Writer).
//
// KCP is message oriented, but message boundaries are irrelevant for a tunnel
// that carries an opaque byte stream, so received messages are simply
// concatenated. That yields exactly the semantics of a TCP connection without
// needing KCP's optional stream mode.
type Stream struct {
	mu   sync.Mutex
	cond *sync.Cond
	kcp  *KCP

	write func([]byte) error
	err   error

	recvBuf []byte
	scratch []byte
	closed  bool

	lastRecv time.Time
}

// NewStream creates a stream; write must synchronously transmit a datagram.
func NewStream(conv uint32, write func([]byte) error) *Stream {
	s := &Stream{
		write:    write,
		scratch:  make([]byte, 1<<16),
		lastRecv: time.Now(),
	}
	s.cond = sync.NewCond(&s.mu)
	s.kcp = NewKCP(conv, func(b []byte) {
		// Invoked from inside KCP while s.mu is held by the caller, so the
		// error is recorded without taking the lock again.
		if s.err != nil {
			return
		}
		if err := s.write(b); err != nil {
			s.err = err
		}
	})
	s.kcp.NoDelay(1, 5, 2, 1)
	s.kcp.WndSize(512, 512)
	s.kcp.SetMtu(mtuDefault)
	s.kcp.SetMinRTO(25)
	return s
}

// Conv returns the channel id.
func (s *Stream) Conv() uint32 { return s.kcp.conv }

func (s *Stream) failLocked(err error) {
	if s.err == nil {
		s.err = err
	}
	s.cond.Broadcast()
}

// HandlePacket feeds one KCP datagram into the stream.
func (s *Stream) HandlePacket(datagram []byte) {
	now := nowMS()
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return
	}
	s.kcp.SetNow(now)
	if s.kcp.Input(datagram, true) < 0 {
		return
	}
	s.lastRecv = time.Now()
	s.drainLocked()
	s.kcp.Flush()
	s.cond.Broadcast()
}

// Tick advances the KCP timers.
func (s *Stream) Tick() {
	now := nowMS()
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return
	}
	s.kcp.Update(now)
	s.drainLocked()
	if s.kcp.Dead() {
		s.failLocked(errors.New("kcp: peer unreachable"))
	}
}

func (s *Stream) drainLocked() {
	added := false
	for len(s.recvBuf) < maxBuffered {
		n := s.kcp.Recv(s.scratch)
		if n < 0 {
			break
		}
		s.recvBuf = append(s.recvBuf, s.scratch[:n]...)
		added = true
	}
	if added {
		s.cond.Broadcast()
	}
}

// Write sends p as KCP messages, flushing every chunk so that data leaves the
// socket immediately. When too many segments are unacknowledged the writer
// blocks, which propagates back pressure to the TCP socket instead of dumping
// a multi hundred kilobyte burst into the network.
func (s *Stream) Write(p []byte) (int, error) {
	if len(p) == 0 {
		return 0, nil
	}
	total := 0
	for len(p) > 0 {
		s.mu.Lock()
		for s.kcp.WaitSnd() >= sndHighWater && s.err == nil && !s.closed {
			s.cond.Wait()
		}
		if s.closed || s.err != nil {
			s.mu.Unlock()
			return total, ErrClosed
		}
		n := len(p)
		if n > writeChunk {
			n = writeChunk
		}
		s.kcp.SetNow(nowMS())
		sent := 0
		for sent < n {
			k := n - sent
			if k > s.kcp.mss {
				k = s.kcp.mss
			}
			if ret := s.kcp.Send(p[sent : sent+k]); ret < 0 {
				s.failLocked(ErrClosed)
				s.mu.Unlock()
				return total, ErrClosed
			}
			sent += k
		}
		s.kcp.Flush()
		s.mu.Unlock()
		p = p[sent:]
		total += sent
	}
	return total, nil
}

// Read returns buffered stream bytes, blocking until some are available.
func (s *Stream) Read(p []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for len(s.recvBuf) == 0 {
		if s.err != nil {
			return 0, s.err
		}
		if s.closed {
			return 0, ErrClosed
		}
		s.cond.Wait()
	}
	n := copy(p, s.recvBuf)
	s.recvBuf = s.recvBuf[n:]
	if len(s.recvBuf) == 0 {
		s.recvBuf = nil
	}
	return n, nil
}

// Close tears the stream down.
func (s *Stream) Close() error {
	s.mu.Lock()
	if !s.closed {
		s.closed = true
		s.cond.Broadcast()
	}
	s.mu.Unlock()
	return nil
}

// Closed reports whether the stream was closed.
func (s *Stream) Closed() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.closed || s.err != nil
}

// IdleFor reports how long nothing was received from the peer.
func (s *Stream) IdleFor() time.Duration {
	s.mu.Lock()
	defer s.mu.Unlock()
	return time.Since(s.lastRecv)
}

// Dead reports whether the channel gave up waiting for the peer.\nfunc (s *Stream) Dead() bool {\n\ts.mu.Lock()\n\tdefer s.mu.Unlock()\n\treturn s.kcp.Dead()\n}\n\n// Dead reports whether the channel gave up waiting for the peer.
func (s *Stream) Dead() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.kcp.Dead()
}

// Pending reports unacknowledged segments, for diagnostics.
func (s *Stream) Pending() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.kcp.WaitSnd()
}

func nowMS() uint32 { return uint32(time.Now().UnixMilli()) }

// Debug renders the stream state, for tests only.
func (s *Stream) Debug() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.kcp.Debug()
}
