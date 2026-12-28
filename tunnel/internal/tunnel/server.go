package tunnel

import (
	"crypto/hmac"
	"errors"
	"fmt"
	"log"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/ppoottaatto/mc-p2p/tunnel/internal/kcp"
	"github.com/ppoottaatto/mc-p2p/tunnel/internal/netutil"
	"github.com/ppoottaatto/mc-p2p/tunnel/internal/proto"
	"github.com/ppoottaatto/mc-p2p/tunnel/internal/rendezvous"
	"github.com/ppoottaatto/mc-p2p/tunnel/internal/stun"
)

// Config configures the server side tunnel that runs next to the Minecraft
// server.
type Config struct {
	// Listen is the UDP address KCP listens on, usually ":26000".
	Listen string
	// Target is the TCP address of the Minecraft server, usually
	// "127.0.0.1:26000".
	Target string
	// PSK is the shared secret used by rendezvous clients. It may be empty, in
	// which case only anonymous direct connections are served.
	PSK string
	// PSKOnly rejects anonymous direct connections, so only clients that know
	// the secret can use the tunnel.
	PSKOnly bool
	// STUN servers used to learn the public UDP endpoint.
	STUN []string
	// Rendezvous is the ntfy compatible base URL, empty disables it.
	Rendezvous string
	// Peer is a static peer endpoint that is punched without rendezvous.
	Peer string
	// Verbose enables per connection logging.
	Verbose bool
	// IdleTimeout closes sessions that saw no traffic for this long.
	IdleTimeout time.Duration
	// RefreshInterval re-checks the public endpoint this often, which both
	// keeps the NAT binding alive and notices a changed address or port
	// (dynamic public IP, PPPoE redial, CGNAT remapping).
	RefreshInterval time.Duration
	// ProbeTimeout bounds one STUN probe issued by the refresh loop.
	ProbeTimeout time.Duration
}

// Server accepts KCP channels and bridges each of them to a TCP connection to
// the local Minecraft server. Every byte is forwarded verbatim: the tunnel has
// no idea what protocol runs inside, so any mod that changes packets keeps
// working.
type Server struct {
	cfg  Config
	conn *net.UDPConn
	log  *log.Logger

	wmu sync.Mutex // serialises UDP writes

	mu       sync.Mutex
	sessions map[uint32]*session

	tmu     sync.Mutex
	targets map[string]time.Time

	public   atomic.Value // string, the STUN discovered IPv4 endpoint
	publicV6 atomic.Value // string, the advertised IPv6 endpoint (may be empty)

	transports []rendezvous.Transport

	probeMu  sync.Mutex
	probe    *pendingProbe
	probeIdx int

	stop  chan struct{}
	ready chan struct{}
	once  sync.Once
}

// pendingProbe is a STUN request whose answer is consumed by the read loop.
type pendingProbe struct {
	req    *stun.Request
	result chan *net.UDPAddr
}

type session struct {
	srv  *Server
	conv uint32
	addr atomic.Pointer[net.UDPAddr]

	stream *kcp.Stream
	tcp    net.Conn
	keys   *proto.Keys
	nonceC []byte
	nonceS []byte

	// anonymous channels carry plaintext KCP segments: there is no secret to
	// derive a key from, and pretending otherwise would only be obfuscation.
	anonymous bool

	ctrS atomic.Uint64
	seen atomic.Int64

	created time.Time
	closed  atomic.Bool
}

// NewServer prepares a server; call Run to start it.
func NewServer(cfg Config, logger *log.Logger) *Server {
	if cfg.IdleTimeout <= 0 {
		cfg.IdleTimeout = 90 * time.Second
	}
	if cfg.RefreshInterval <= 0 {
		cfg.RefreshInterval = 45 * time.Second
	}
	if cfg.ProbeTimeout <= 0 {
		cfg.ProbeTimeout = 2 * time.Second
	}
	return &Server{
		cfg:      cfg,
		log:      logger,
		sessions: make(map[uint32]*session),
		targets:  make(map[string]time.Time),
		stop:     make(chan struct{}),
		ready:    make(chan struct{}),
	}
}

// Ready is closed once the UDP socket is bound.
func (s *Server) Ready() <-chan struct{} { return s.ready }

// LocalAddr returns the bound UDP address.
func (s *Server) LocalAddr() *net.UDPAddr {
	if s.conn == nil {
		return nil
	}
	return s.conn.LocalAddr().(*net.UDPAddr)
}

// PublicEndpoint returns the endpoint discovered via STUN, if any.
func (s *Server) PublicEndpoint() string {
	if v, ok := s.public.Load().(string); ok {
		return v
	}
	return ""
}

// PublicEndpoint6 returns the advertised IPv6 endpoint, or "" when this host
// has no reachable public IPv6.
func (s *Server) PublicEndpoint6() string {
	if v, ok := s.publicV6.Load().(string); ok {
		return v
	}
	return ""
}

// ipv6Endpoint formats this host's global IPv6 with the tunnel's listening
// port. It is only advertised when the socket is bound to the wildcard, which
// is what makes it reachable over IPv6 as well as IPv4.
func (s *Server) ipv6Endpoint() string {
	local := s.LocalAddr()
	if local == nil || !local.IP.IsUnspecified() {
		return ""
	}
	ip := netutil.GlobalIPv6()
	if ip == nil {
		return ""
	}
	return netutil.EndpointOf(ip, local.Port)
}

// refreshIPv6 recomputes the advertised IPv6 endpoint: the prefix or the
// privacy extension can rotate at any time, just like the IPv4 address.
func (s *Server) refreshIPv6() {
	endpoint := s.ipv6Endpoint()
	old := s.PublicEndpoint6()
	if endpoint == old {
		return
	}
	s.publicV6.Store(endpoint)
	switch {
	case old == "":
		s.log.Printf("public ipv6 endpoint: %s", redact(endpoint))
	case endpoint == "":
		s.log.Printf("public ipv6 endpoint withdrawn (was %s)", redact(old))
	default:
		s.log.Printf("public ipv6 endpoint changed: %s -> %s", redact(old), redact(endpoint))
	}
	s.republish()
}

// Run blocks until the server is closed.
func (s *Server) Run() error {
	conn, err := net.ListenUDP("udp", mustAddr(s.cfg.Listen))
	if err != nil {
		return err
	}
	s.conn = conn
	defer conn.Close()
	close(s.ready)

	s.discover()
	s.startRendezvous()
	s.refreshIPv6()
	if s.cfg.Peer != "" {
		s.AddPunchTarget(s.cfg.Peer)
	}
	go s.punchLoop()
	go s.tickLoop()
	go s.refreshLoop()

	buf := make([]byte, proto.MaxDatagram)
	for {
		n, from, err := conn.ReadFromUDP(buf)
		if err != nil {
			select {
			case <-s.stop:
				return nil
			default:
			}
			if errors.Is(err, net.ErrClosed) {
				return nil
			}
			continue
		}
		s.handleDatagram(buf[:n], from)
	}
}

// Close stops the server.
func (s *Server) Close() {
	s.once.Do(func() {
		close(s.stop)
		if s.conn != nil {
			s.conn.Close()
		}
		s.mu.Lock()
		for _, sess := range s.sessions {
			sess.close()
		}
		s.sessions = map[uint32]*session{}
		s.mu.Unlock()
	})
}

// AddPunchTarget keeps punching endpoint for a while, which opens the NAT
// binding on this side so the peer's packets are allowed in.
func (s *Server) AddPunchTarget(endpoint string) {
	addr, err := proto.ParseEndpoint(endpoint)
	if err != nil {
		s.logf("ignore invalid peer %q: %v", endpoint, err)
		return
	}
	key := proto.EndpointOf(addr)
	s.tmu.Lock()
	s.targets[key] = time.Now().Add(45 * time.Second)
	s.tmu.Unlock()
	s.logf("punching %s", redact(key))
}

func (s *Server) discover() {
	for _, server := range s.cfg.STUN {
		if server == "off" {
			return
		}
		addr, err := stun.Discover(s.conn, server, 1500*time.Millisecond)
		if err != nil {
			s.logf("stun %s failed: %v", server, err)
			continue
		}
		s.setPublic(addr, server)
		return
	}
	s.log.Printf("warning: no STUN server answered; punch targets cannot be advertised")
}

// refreshLoop re-checks the public endpoint so that a dynamic address, a
// re-dialled PPPoE session or a re-allocated CGNAT port is picked up without
// restarting the tunnel. The probe runs through the read loop, so it never
// steals a packet from an active session.
func (s *Server) refreshLoop() {
	ticker := time.NewTicker(s.cfg.RefreshInterval)
	defer ticker.Stop()
	for {
		select {
		case <-s.stop:
			return
		case <-ticker.C:
			if len(s.cfg.STUN) > 0 {
				s.refresh()
			}
			s.refreshIPv6()
		}
	}
}

func (s *Server) refresh() {
	server := s.cfg.STUN[s.probeIdx%len(s.cfg.STUN)]
	s.probeIdx++

	req, err := stun.NewRequest(server)
	if err != nil {
		return
	}
	pending := &pendingProbe{req: req, result: make(chan *net.UDPAddr, 1)}

	s.probeMu.Lock()
	s.probe = pending
	s.probeMu.Unlock()

	defer func() {
		s.probeMu.Lock()
		if s.probe == pending {
			s.probe = nil
		}
		s.probeMu.Unlock()
	}()

	if err := req.Send(s.conn); err != nil {
		return
	}
	select {
	case addr := <-pending.result:
		s.logf("stun refresh via %s: %s", server, redact(proto.EndpointOf(addr)))
		s.setPublic(addr, server)
	case <-time.After(s.cfg.ProbeTimeout):
		s.logf("stun refresh via %s timed out", server)
	case <-s.stop:
	}
}

// checkStun gives the read loop a chance to answer an outstanding probe.
func (s *Server) checkStun(b []byte, from *net.UDPAddr) {
	s.probeMu.Lock()
	pending := s.probe
	s.probeMu.Unlock()
	if pending == nil {
		return
	}
	if addr, ok := pending.req.Match(b, from); ok {
		select {
		case pending.result <- addr:
		default:
		}
	}
}

func (s *Server) setPublic(addr *net.UDPAddr, via string) {
	ep := proto.EndpointOf(addr)
	old := s.PublicEndpoint()
	if old == ep {
		return
	}
	s.public.Store(ep)
	if old == "" {
		s.log.Printf("public endpoint: %s (via %s)", redact(ep), via)
	} else {
		s.log.Printf("public endpoint changed: %s -> %s (via %s)", redact(old), redact(ep), via)
	}
	s.republish()
}

// republish refreshes the announcement on every transport, so the retained
// message a new client sees immediately is not stale.
func (s *Server) republish() {
	ep := s.PublicEndpoint()
	if ep == "" {
		return
	}
	ep6 := s.PublicEndpoint6()
	for _, transport := range s.transports {
		if err := transport.Publish("srv", ep, ep6); err != nil {
			s.logf("republish on %s failed: %v", transport.Name(), err)
		}
	}
}

func (s *Server) startRendezvous() {
	specs := splitSpecs(s.cfg.Rendezvous)
	for _, spec := range specs {
		transport, err := rendezvous.Open(spec, s.cfg.PSK)
		if err != nil {
			s.logf("rendezvous %q: %v", spec, err)
			continue
		}
		if transport == nil {
			continue
		}
		s.log.Printf("rendezvous: %s", transport.Name())
		transport.Start()
		s.transports = append(s.transports, transport)
		go s.serveRendezvous(transport)
	}
	if len(specs) == 0 {
		s.log.Printf("rendezvous disabled: only static peers can connect")
		return
	}
	go s.republish()
}

// serveRendezvous answers connect attempts that arrive on one transport, on
// that same transport, so a peer that can reach only one of them still works.
func (s *Server) serveRendezvous(transport rendezvous.Transport) {
	for msg := range transport.Messages() {
		if msg.Role == "srv" {
			continue
		}
		s.logf("connect request from %s via %s", redact(msg.Endpoint), transport.Name())
		s.AddPunchTarget(msg.Endpoint)
		if msg.Endpoint6 != "" {
			s.AddPunchTarget(msg.Endpoint6)
		}
		if ep := s.PublicEndpoint(); ep != "" {
			if err := transport.Publish("srv", ep, s.PublicEndpoint6()); err != nil {
				s.logf("rendezvous publish failed: %v", err)
			}
		}
	}
}

func splitSpecs(list string) []string {
	out := make([]string, 0, 4)
	for _, part := range strings.Split(list, ",") {
		part = strings.TrimSpace(part)
		if part != "" && part != "off" {
			out = append(out, part)
		}
	}
	return out
}

func (s *Server) punchLoop() {
	t := time.NewTicker(250 * time.Millisecond)
	defer t.Stop()
	for {
		select {
		case <-s.stop:
			return
		case <-t.C:
		}
		now := time.Now()
		var send []*net.UDPAddr

		s.tmu.Lock()
		for ep, until := range s.targets {
			if now.After(until) {
				delete(s.targets, ep)
				continue
			}
			if addr, err := proto.ParseEndpoint(ep); err == nil {
				send = append(send, addr)
			}
		}
		s.tmu.Unlock()

		for _, addr := range send {
			if s.hasSessionFrom(addr) {
				s.tmu.Lock()
				delete(s.targets, proto.EndpointOf(addr))
				s.tmu.Unlock()
				continue
			}
			body := proto.Rand(8)
			buf := proto.AppendHeader(nil, proto.TypePunch, 0, 0)
			buf = append(buf, body...)
			s.writeTo(addr, buf)
		}
	}
}

func (s *Server) hasSessionFrom(addr *net.UDPAddr) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, sess := range s.sessions {
		if a := sess.addr.Load(); a != nil && a.Port == addr.Port && a.IP.Equal(addr.IP) {
			return true
		}
	}
	return false
}

func (s *Server) tickLoop() {
	t := time.NewTicker(5 * time.Millisecond)
	defer t.Stop()
	for {
		select {
		case <-s.stop:
			return
		case <-t.C:
		}
		s.mu.Lock()
		sessions := make([]*session, 0, len(s.sessions))
		for _, sess := range s.sessions {
			sessions = append(sessions, sess)
		}
		s.mu.Unlock()
		for _, sess := range sessions {
			sess.stream.Tick()
			if sess.closed.Load() {
				s.drop(sess)
				continue
			}
			if time.Since(time.UnixMilli(sess.seen.Load())) > s.cfg.IdleTimeout {
				s.logf("session %08x idle timeout", sess.conv)
				sess.close()
				s.drop(sess)
			}
		}
	}
}

func (s *Server) handleDatagram(b []byte, from *net.UDPAddr) {
	pkt, err := proto.Parse(b)
	if err != nil {
		s.checkStun(b, from)
		return
	}
	switch pkt.Type {
	case proto.TypePunch:
		if len(pkt.Body) < 8 {
			return
		}
		reply := proto.AppendHeader(nil, proto.TypePunchAck, 0, 0)
		reply = append(reply, pkt.Body[:8]...)
		s.writeTo(from, reply)
	case proto.TypeHello:
		s.handleHello(pkt, from)
	case proto.TypeData:
		sess := s.get(pkt.Conv)
		if sess == nil {
			return
		}
		sess.seen.Store(time.Now().UnixMilli())
		if sess.anonymous {
			sess.stream.HandlePacket(pkt.Body)
			return
		}
		plain, err := sess.keys.Open(pkt.Body, pkt.Counter, true)
		if err != nil {
			return
		}
		sess.stream.HandlePacket(plain)
	case proto.TypeBye:
		if sess := s.get(pkt.Conv); sess != nil {
			sess.close()
			s.drop(sess)
		}
	}
}

func (s *Server) handleHello(pkt proto.Packet, from *net.UDPAddr) {
	if len(pkt.Body) < 48 {
		return
	}
	nonceC := append([]byte(nil), pkt.Body[:16]...)
	mac := pkt.Body[16:48]

	anonymous := proto.IsAnonymous(mac)
	if !anonymous {
		if !hmac.Equal(mac, proto.HelloMAC(s.cfg.PSK, pkt.Conv, nonceC)) {
			s.logf("reject hello for conv %08x from %s (bad psk)", pkt.Conv, redact(proto.EndpointOf(from)))
			return
		}
	} else if s.cfg.PSKOnly {
		s.logf("reject anonymous hello for conv %08x from %s (psk-only)", pkt.Conv, redact(proto.EndpointOf(from)))
		return
	}

	if sess := s.get(pkt.Conv); sess != nil {
		sess.sendAck()
		return
	}

	tcp, err := net.DialTimeout("tcp", s.cfg.Target, 3*time.Second)
	if err != nil {
		s.logf("cannot reach minecraft server at %s: %v", s.cfg.Target, err)
		bye := proto.AppendHeader(nil, proto.TypeBye, pkt.Conv, 0)
		s.writeTo(from, bye)
		return
	}
	if tc, ok := tcp.(*net.TCPConn); ok {
		tc.SetNoDelay(true)
	}

	nonceS := proto.Rand(16)
	sess := &session{
		srv:       s,
		conv:      pkt.Conv,
		tcp:       tcp,
		nonceC:    nonceC,
		nonceS:    nonceS,
		anonymous: anonymous,
		created:   time.Now(),
	}
	if !anonymous {
		sess.keys = proto.DeriveKeys(s.cfg.PSK, nonceC, nonceS)
	}
	sess.addr.Store(from)
	sess.seen.Store(time.Now().UnixMilli())
	sess.stream = kcp.NewStream(pkt.Conv, func(b []byte) error { return sess.writeData(b) })

	s.mu.Lock()
	s.sessions[pkt.Conv] = sess
	s.mu.Unlock()

	sess.sendAck()
	if anonymous {
		s.logf("new anonymous channel %08x from %s", pkt.Conv, redact(proto.EndpointOf(from)))
	} else {
		s.logf("new channel %08x from %s", pkt.Conv, redact(proto.EndpointOf(from)))
	}

	go sess.pumpToTCP()
	go sess.pumpFromTCP()

	s.tmu.Lock()
	delete(s.targets, proto.EndpointOf(from))
	s.tmu.Unlock()
}

// DebugSessions renders session state, for tests only.
func (s *Server) DebugSessions() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := make([]string, 0, len(s.sessions))
	for _, sess := range s.sessions {
		out = append(out, fmt.Sprintf("%08x %s", sess.conv, sess.stream.Debug()))
	}
	return out
}

func (s *Server) get(conv uint32) *session {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.sessions[conv]
}

func (s *Server) drop(sess *session) {
	s.mu.Lock()
	if cur, ok := s.sessions[sess.conv]; ok && cur == sess {
		delete(s.sessions, sess.conv)
	}
	s.mu.Unlock()
}

func (s *Server) writeTo(addr *net.UDPAddr, b []byte) {
	s.wmu.Lock()
	s.conn.WriteToUDP(b, addr)
	s.wmu.Unlock()
}

func (s *Server) logf(format string, args ...any) {
	if s.cfg.Verbose {
		s.log.Printf(format, args...)
	}
}

func (sess *session) writeData(segment []byte) error {
	addr := sess.addr.Load()
	if addr == nil {
		return errors.New("no address")
	}
	if sess.anonymous {
		buf := make([]byte, 0, proto.HeaderLen+len(segment))
		buf = proto.AppendHeader(buf, proto.TypeData, sess.conv, 0)
		buf = append(buf, segment...)
		sess.srv.writeTo(addr, buf)
		return nil
	}
	ctr := sess.ctrS.Add(1) - 1
	sealed := sess.keys.Seal(segment, ctr, false)
	buf := make([]byte, 0, proto.HeaderLen+len(sealed))
	buf = proto.AppendHeader(buf, proto.TypeData, sess.conv, ctr)
	buf = append(buf, sealed...)
	sess.srv.writeTo(addr, buf)
	return nil
}

func (sess *session) sendAck() {
	mac := proto.AckMAC(sess.srv.cfg.PSK, sess.conv, sess.nonceC, sess.nonceS)
	buf := proto.AppendHeader(nil, proto.TypeHelloAck, sess.conv, 0)
	buf = append(buf, sess.nonceS...)
	buf = append(buf, mac...)
	addr := sess.addr.Load()
	if addr == nil {
		return
	}
	sess.srv.writeTo(addr, buf)
}

func (sess *session) pumpToTCP() {
	defer sess.finish()
	buf := make([]byte, 32*1024)
	for {
		n, err := sess.stream.Read(buf)
		if n > 0 {
			if _, werr := sess.tcp.Write(buf[:n]); werr != nil {
				return
			}
		}
		if err != nil {
			return
		}
	}
}

func (sess *session) pumpFromTCP() {
	defer sess.finish()
	buf := make([]byte, 32*1024)
	for {
		n, err := sess.tcp.Read(buf)
		if n > 0 {
			if _, werr := sess.stream.Write(buf[:n]); werr != nil {
				return
			}
		}
		if err != nil {
			return
		}
	}
}

func (sess *session) finish() {
	if sess.closed.Swap(true) {
		return
	}
	sess.tcp.Close()
	sess.stream.Close()
	bye := proto.AppendHeader(nil, proto.TypeBye, sess.conv, 0)
	if addr := sess.addr.Load(); addr != nil {
		sess.srv.writeTo(addr, bye)
	}
	sess.srv.logf("channel %08x closed", sess.conv)
	sess.srv.drop(sess)
}

func (sess *session) close() {
	if sess.closed.Swap(true) {
		return
	}
	sess.tcp.Close()
	sess.stream.Close()
}

func mustAddr(s string) *net.UDPAddr {
	a, err := net.ResolveUDPAddr("udp", s)
	if err != nil {
		panic(err)
	}
	return a
}

// redact masks the host part of an endpoint so that logs never contain a
// public IP address.
func redact(endpoint string) string {
	i := strings.LastIndex(endpoint, ":")
	if i < 0 {
		return "?"
	}
	host, port := endpoint[:i], endpoint[i+1:]
	host = strings.Trim(host, "[]")
	if ip := net.ParseIP(host); ip != nil {
		if ip4 := ip.To4(); ip4 != nil {
			return fmt.Sprintf("%d.%d.%d.x:%s", ip4[0], ip4[1], ip4[2], port)
		}
		return fmt.Sprintf("%s**:%s", host[:min(6, len(host))], port)
	}
	return fmt.Sprintf("host-%d:%s", len(host)%97, port)
}
