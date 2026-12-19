package tsbridge

import (
	"bufio"
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/tsnet"
)

// rtpRelay bridges bidirectional UDP RTP/RTCP packets (audio or video, including SRTP/ZRTP/DTLS)
// between local liblinphone (127.0.0.1) and a remote peer inside Tailscale's userspace network (tsnet)
// or via a TURN allocation (turnPacketConn).
type rtpRelay struct {
	mu           sync.Mutex
	localConn    *net.UDPConn
	tailConn     net.PacketConn
	localPort    int
	tailPort     int
	relayedIP    string
	pumpGen      uint64
	localTarget  *net.UDPAddr
	remoteTarget net.Addr
	lastActive   time.Time
	closed       bool
	// kind labels pump diagnostics (e.g. "audio-rtp"); loggedRx/loggedTx
	// make first-packet and first-drop logs one-shot per relay (#377).
	kind     string
	loggedRx bool
	loggedTx bool
	// SDP-bound target flags (loopback hardening, #475): once SDP processing
	// sets a target, pumps only accept packets from that exact source
	// and drop+log (one-shot) mismatches instead of blindly (re)learning
	// return addresses from packet sources.
	localBound    bool
	remoteBound   bool
	loggedSpoofTx bool
	loggedSpoofRx bool
}

// peerIsLoopback reports whether addr is a loopback peer. Loopback
// listeners only ever serve the in-process engine leg, so every
// accepted connection and every local-leg packet source must be
// loopback; anything else is rejected before handling.
func peerIsLoopback(addr net.Addr) bool {
	if addr == nil {
		return false
	}
	switch a := addr.(type) {
	case *net.TCPAddr:
		return a != nil && a.IP != nil && a.IP.IsLoopback()
	case *net.UDPAddr:
		return a != nil && a.IP != nil && a.IP.IsLoopback()
	}
	host, _, err := net.SplitHostPort(addr.String())
	if err != nil {
		return false
	}
	ip := net.ParseIP(stripAddrZone(host))
	return ip != nil && ip.IsLoopback()
}

func stripAddrZone(host string) string {
	if i := strings.Index(host, "%"); i > 0 {
		return host[:i]
	}
	return host
}

// addrToUDPAddr normalizes any host:port address (TCP/UDP concrete
// types or a generic net.Addr) to a *net.UDPAddr for value equality
// checks; nil when unparseable. Typed-nil addrs normalize to nil.
func addrToUDPAddr(addr net.Addr) *net.UDPAddr {
	if addr == nil {
		return nil
	}
	switch a := addr.(type) {
	case *net.UDPAddr:
		if a == nil {
			return nil
		}
		return a
	case *net.TCPAddr:
		if a == nil {
			return nil
		}
		return &net.UDPAddr{IP: a.IP, Port: a.Port, Zone: a.Zone}
	}
	host, portStr, err := net.SplitHostPort(addr.String())
	if err != nil {
		return nil
	}
	ip := net.ParseIP(stripAddrZone(host))
	if ip == nil {
		return nil
	}
	port, err := strconv.Atoi(portStr)
	if err != nil {
		return nil
	}
	return &net.UDPAddr{IP: ip, Port: port}
}

func udpAddrEqual(a *net.UDPAddr, b *net.UDPAddr) bool {
	if a == nil || b == nil {
		return false
	}
	return a.Port == b.Port && a.IP.Equal(b.IP)
}

func tailnetUdpBindAddr(tailIP string) (string, error) {
	trimmed := strings.TrimSpace(tailIP)
	ip := net.ParseIP(trimmed)
	if ip == nil || ip.To4() == nil {
		return "", fmt.Errorf("tailnet IPv4 address not ready (%q)", trimmed)
	}
	return net.JoinHostPort(ip.To4().String(), "0"), nil
}

func listenTailnetUdp(srv *tsnet.Server, getIP func() string) (net.PacketConn, error) {
	ip := ""
	if getIP != nil {
		ip = strings.TrimSpace(getIP())
	}
	if ip == "" && srv != nil {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		ip = fetchTailscaleIPv4(ctx, srv)
		cancel()
	}
	bindAddr, err := tailnetUdpBindAddr(ip)
	if err != nil {
		return nil, err
	}
	return srv.ListenPacket("udp4", bindAddr)
}

func newRtpRelay(srv *tsnet.Server, getIP func() string, kind string) (*rtpRelay, error) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return nil, fmt.Errorf("listen local rtp: %w", err)
	}
	// Larger socket buffers prevent packet drops under high-bitrate video RTP bursts
	_ = localConn.SetReadBuffer(256 * 1024)
	_ = localConn.SetWriteBuffer(256 * 1024)

	tailConn, err := listenTailnetUdp(srv, getIP)
	if err != nil {
		_ = localConn.Close()
		return nil, fmt.Errorf("listen tailnet rtp: %w", err)
	}

	localPort := localConn.LocalAddr().(*net.UDPAddr).Port
	_, tailPortStr, err := net.SplitHostPort(tailConn.LocalAddr().String())
	if err != nil {
		_ = localConn.Close()
		_ = tailConn.Close()
		return nil, fmt.Errorf("parse tailnet rtp port: %w", err)
	}
	tailPort, _ := strconv.Atoi(tailPortStr)

	r := &rtpRelay{
		localConn:  localConn,
		tailConn:   tailConn,
		localPort:  localPort,
		tailPort:   tailPort,
		lastActive: time.Now(),
		kind:       kind,
	}

	go r.pumpLocalToTailnet()
	go r.pumpTailnetToLocal(tailConn, 0)
	return r, nil
}

func newTurnRtpRelay(turnAlloc *turnAllocation, kind string) (*rtpRelay, error) {
	relayed := turnAlloc.RelayedAddr()
	if relayed == nil || relayed.IP == nil || relayed.Port <= 0 {
		return nil, errors.New("turn allocation missing relayed address")
	}
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return nil, fmt.Errorf("listen local turn rtp: %w", err)
	}
	_ = localConn.SetReadBuffer(256 * 1024)
	_ = localConn.SetWriteBuffer(256 * 1024)

	tc := &turnPacketConn{alloc: turnAlloc}
	r := &rtpRelay{
		localConn:  localConn,
		tailConn:   tc,
		localPort:  localConn.LocalAddr().(*net.UDPAddr).Port,
		tailPort:   relayed.Port,
		relayedIP:  relayed.IP.String(),
		lastActive: time.Now(),
		kind:       kind,
	}
	go r.pumpLocalToTailnet()
	go r.pumpTailnetToLocal(tc, 0)
	return r, nil
}

func (r *rtpRelay) replaceTailConn(newConn net.PacketConn, newIP string, newPort int) error {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		_ = newConn.Close()
		return net.ErrClosed
	}
	oldConn := r.tailConn
	r.tailConn = newConn
	r.relayedIP = newIP
	r.tailPort = newPort
	r.pumpGen++
	gen := r.pumpGen
	r.lastActive = time.Now()
	r.mu.Unlock()

	if oldConn != nil {
		_ = oldConn.Close()
	}
	go r.pumpTailnetToLocal(newConn, gen)
	return nil
}

func (r *rtpRelay) getRemoteTarget() *net.UDPAddr {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.remoteTarget == nil {
		return nil
	}
	u := addrToUDPAddr(r.remoteTarget)
	if u == nil {
		return nil
	}
	return &net.UDPAddr{IP: append(net.IP(nil), u.IP...), Port: u.Port}
}

func (r *rtpRelay) setLocalTarget(port int) {
	if port <= 0 {
		return
	}
	r.mu.Lock()
	r.localTarget = &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}
	r.localBound = true
	r.lastActive = time.Now()
	r.mu.Unlock()
}

func (r *rtpRelay) setRemoteTarget(ip string, port int) {
	parsed := net.ParseIP(ip)
	if parsed == nil || port <= 0 {
		return
	}
	r.mu.Lock()
	r.remoteTarget = &net.UDPAddr{IP: parsed, Port: port}
	r.remoteBound = true
	r.lastActive = time.Now()
	r.mu.Unlock()
}

func (r *rtpRelay) pumpLocalToTailnet() {
	defer func() { _ = recover() }()
	buf := make([]byte, 8192)
	for {
		n, src, err := r.localConn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		r.mu.Lock()
		// Loopback hardening (#475): the local leg only ever carries the
		// in-process engine. Non-loopback sources drop; once SDP bound
		// the local target, only that exact source is accepted (no
		// blind re-learning from packet sources).
		if !peerIsLoopback(src) ||
			(r.localBound && !udpAddrEqual(src, r.localTarget)) {
			logLine := ""
			if !r.loggedSpoofTx {
				r.loggedSpoofTx = true
				logLine = fmt.Sprintf("SIP relay TX drop kind=%s spoofed-source src=%s", r.kind, src)
			}
			r.mu.Unlock()
			if logLine != "" {
				emitLog(logLine)
			}
			continue
		}
		if !r.localBound {
			r.localTarget = src
		}
		dst := r.remoteTarget
		tc := r.tailConn
		r.lastActive = time.Now()
		logLine := ""
		if n > 0 && !r.loggedTx {
			r.loggedTx = true
			if dst == nil {
				logLine = "SIP relay TX drop kind=" + r.kind + " remoteTarget=nil"
			} else {
				logLine = fmt.Sprintf("SIP relay TX first kind=%s dst=%s src=%s", r.kind, dst, src)
			}
		}
		r.mu.Unlock()
		if logLine != "" {
			emitLog(logLine)
		}
		if dst != nil && tc != nil && n > 0 {
			_, _ = tc.WriteTo(buf[:n], dst)
		}
	}
}

func (r *rtpRelay) pumpTailnetToLocal(tc net.PacketConn, gen uint64) {
	defer func() { _ = recover() }()
	buf := make([]byte, 8192)
	for {
		n, src, err := tc.ReadFrom(buf)
		if err != nil {
			return
		}
		r.mu.Lock()
		if r.closed || r.pumpGen != gen {
			r.mu.Unlock()
			return
		}
		// Loopback hardening (#475): once SDP bound the remote target, only
		// packets from that exact source are forwarded; mismatches
		// drop+log (one-shot) and never overwrite the bound target.
		// Unbound relays keep first-packet learning (needed where SDP
		// processing sets no remote target, e.g. outbound calls).
		if r.remoteBound && r.remoteTarget != nil &&
			!udpAddrEqual(addrToUDPAddr(src), addrToUDPAddr(r.remoteTarget)) {
			logLine := ""
			if !r.loggedSpoofRx {
				r.loggedSpoofRx = true
				logLine = fmt.Sprintf("SIP relay RX drop kind=%s spoofed-source src=%s bound=%s", r.kind, src, r.remoteTarget)
			}
			r.mu.Unlock()
			if logLine != "" {
				emitLog(logLine)
			}
			continue
		}
		if r.remoteTarget == nil {
			r.remoteTarget = src
		}
		dst := r.localTarget
		r.lastActive = time.Now()
		logLine := ""
		if n > 0 && !r.loggedRx {
			r.loggedRx = true
			if dst == nil {
				logLine = fmt.Sprintf("SIP relay RX drop kind=%s localTarget=nil src=%s", r.kind, src)
			} else {
				logLine = fmt.Sprintf("SIP relay RX first kind=%s src=%s dst=%s", r.kind, src, dst)
			}
		}
		r.mu.Unlock()
		if logLine != "" {
			emitLog(logLine)
		}
		if dst != nil && n > 0 {
			_, _ = r.localConn.WriteToUDP(buf[:n], dst)
		}
	}
}

func (r *rtpRelay) isIdle(maxIdle time.Duration) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return time.Since(r.lastActive) > maxIdle
}

func (r *rtpRelay) isClosed() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.closed
}

func (r *rtpRelay) close() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.closed = true
	tc := r.tailConn
	r.tailConn = nil
	r.mu.Unlock()
	_ = r.localConn.Close()
	if tc != nil {
		_ = tc.Close()
	}
}

// mediaRelayPair groups an RTP relay and its companion RTCP relay for one media stream (audio or video).
type mediaRelayPair struct {
	mu       sync.Mutex
	callID   string
	isVideo  bool
	rtp      *rtpRelay
	rtcp     *rtpRelay
	rtpTurn  *turnAllocation
	rtcpTurn *turnAllocation
	closed   bool
	// established is set once a 2xx INVITE response confirms the
	// dialog (#500 ccpump review): failed re-INVITE/CANCEL must not
	// release established media. Guarded by mu.
	established bool
	// failed is set by the allocation failure callback even before
	// the pair is registered, so getOrCreateTurnMediaRelay never
	// registers a pair whose allocation already died (#500 review).
	failed atomic.Bool
}

func newMediaRelayPair(srv *tsnet.Server, getIP func() string, isVideo bool) (*mediaRelayPair, error) {
	base := "audio"
	if isVideo {
		base = "video"
	}
	rtp, err := newRtpRelay(srv, getIP, base+"-rtp")
	if err != nil {
		return nil, err
	}
	rtcp, err := newRtpRelay(srv, getIP, base+"-rtcp")
	if err != nil {
		rtp.close()
		return nil, err
	}
	return &mediaRelayPair{isVideo: isVideo, rtp: rtp, rtcp: rtcp}, nil
}

func newTurnMediaRelayPair(ctx context.Context, cfg turnConfig, callID string, isVideo bool, onFailure func(pair *mediaRelayPair, reason string)) (*mediaRelayPair, error) {
	base := "audio"
	if isVideo {
		base = "video"
	}
	pair := &mediaRelayPair{callID: callID, isVideo: isVideo}
	failCb := func(reason string) {
		if onFailure != nil {
			onFailure(pair, reason)
		}
	}
	rtpAlloc, err := newTurnAllocation(ctx, cfg, failCb)
	if err != nil {
		return nil, err
	}
	rtcpAlloc, err := newTurnAllocation(ctx, cfg, failCb)
	if err != nil {
		_ = rtpAlloc.Close()
		return nil, err
	}
	rtp, err := newTurnRtpRelay(rtpAlloc, base+"-rtp")
	if err != nil {
		_ = rtpAlloc.Close()
		_ = rtcpAlloc.Close()
		return nil, err
	}
	rtcp, err := newTurnRtpRelay(rtcpAlloc, base+"-rtcp")
	if err != nil {
		rtp.close()
		_ = rtcpAlloc.Close()
		return nil, err
	}
	pair.mu.Lock()
	pair.rtp = rtp
	pair.rtcp = rtcp
	pair.rtpTurn = rtpAlloc
	pair.rtcpTurn = rtcpAlloc
	pair.mu.Unlock()
	return pair, nil
}

func (p *mediaRelayPair) turnAllocs() (*turnAllocation, *turnAllocation) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.rtpTurn, p.rtcpTurn
}

func (p *mediaRelayPair) replaceTurnAllocs(newRtp, newRtcp *turnAllocation) error {
	rtpAddr := newRtp.RelayedAddr()
	rtcpAddr := newRtcp.RelayedAddr()
	if rtpAddr == nil || rtcpAddr == nil {
		_ = newRtp.Close()
		_ = newRtcp.Close()
		return errors.New("turn rebind missing relayed address")
	}
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		_ = newRtp.Close()
		_ = newRtcp.Close()
		return net.ErrClosed
	}
	p.rtpTurn = newRtp
	p.rtcpTurn = newRtcp
	rtpRelay := p.rtp
	rtcpRelay := p.rtcp
	p.mu.Unlock()

	if err := rtpRelay.replaceTailConn(&turnPacketConn{alloc: newRtp}, rtpAddr.IP.String(), rtpAddr.Port); err != nil {
		_ = newRtcp.Close()
		return err
	}
	if err := rtcpRelay.replaceTailConn(&turnPacketConn{alloc: newRtcp}, rtcpAddr.IP.String(), rtcpAddr.Port); err != nil {
		return err
	}
	return nil
}

func (p *mediaRelayPair) isIdle(maxIdle time.Duration) bool {
	return p.rtp.isIdle(maxIdle) && (p.rtcp == nil || p.rtcp.isIdle(maxIdle))
}

func (p *mediaRelayPair) isClosed() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.closed
}

func (p *mediaRelayPair) markEstablished() {
	p.mu.Lock()
	p.established = true
	p.mu.Unlock()
}

func (p *mediaRelayPair) isEstablished() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.established
}

func (p *mediaRelayPair) close() {
	p.mu.Lock()
	if p.closed {
		p.mu.Unlock()
		return
	}
	p.closed = true
	rtp := p.rtp
	rtcp := p.rtcp
	rtpTurn := p.rtpTurn
	rtcpTurn := p.rtcpTurn
	p.mu.Unlock()

	if rtp != nil {
		rtp.close()
	}
	if rtcp != nil {
		rtcp.close()
	}
	if rtpTurn != nil {
		_ = rtpTurn.Close()
	}
	if rtcpTurn != nil {
		_ = rtcpTurn.Close()
	}
}

// sipRelayInstance manages a loopback SIP relay (UDP, TCP, or TLS tunnel) plus dynamic audio/video RTP+RTCP relays.
type sipRelayInstance struct {
	key        string
	transport  string
	remoteHost string
	remotePort int
	localPort  int

	srv    *tsnet.Server
	getIP  func() string
	ctx    context.Context
	cancel context.CancelFunc

	// tlsRootCAs verifies the remote TLS leg for TLS relays (issue #377).
	// Nil means system roots. Never insecure: a configured-but-unreadable
	// CA file fails relay creation in EnsureSipRelay instead of falling back.
	tlsRootCAs *x509.CertPool

	// dialTCP establishes the plain connection to the remote (tsnet leg).
	// Nil means srv.Dial; tests inject loopback dials to exercise the full
	// TLS-terminating handler without a tsnet server.
	dialTCP func(ctx context.Context, remoteTarget string) (net.Conn, error)

	// resolveTailIP memoizes fetch results briefly so an empty cache does
	// not turn every outbound frame into a blocking status lookup
	// (checker concern on #420). Guarded by resolveMu.
	resolveMu        sync.Mutex
	lastResolvedIP   string
	lastResolveAt    time.Time
	lastResolveEmpty bool

	// SOCKS mode (issue #52 Slice A): signaling leg dials the remote via
	// an authenticated SOCKS5 proxy (optionally over verified TLS when
	// socksProxyTls is true) + verified SIP-over-TLS instead of tsnet.
	// When turnMode is false, headers/SDP pass through byte-identically.
	// When turnMode is true, media is strictly relayed via TURN allocations
	// (fail-closed: no unrewritten SDP ever leaves the bridge).
	socksMode      bool
	socksProxyTls  bool
	socksProxyHost string
	socksProxy     string
	socksUser      string
	socksPassword  string
	// Hash of creds+options+CA path (#52): reuse is allowed only on an
	// exact fingerprint match, so credential rotation rebuilds the relay.
	socksCredHash string

	turnMode bool
	turnCfg  *turnConfig

	mu              sync.Mutex
	udpLocal        *net.UDPConn
	udpTail         net.PacketConn
	udpTailPort     string
	tcpListen       net.Listener
	lastClient      *net.UDPAddr
	audioRelays     []*mediaRelayPair
	videoRelays     []*mediaRelayPair
	sessions        []*framedSession
	cachedRemoteIP  net.IP
	cachedResolveAt time.Time
}

type framedSession struct {
	mu           sync.Mutex
	dialMu       sync.Mutex
	clientWrMu   sync.Mutex
	clientConn   net.Conn
	remoteConn   net.Conn
	remoteGen    uint64
	changedCh    chan struct{}
	closed       bool
	origViaAddr  string
	origViaProto string
	headerAddr   string
}

func newFramedSession(clientConn, remoteConn net.Conn) *framedSession {
	return &framedSession{
		clientConn: clientConn,
		remoteConn: remoteConn,
		changedCh:  make(chan struct{}),
	}
}

func (fs *framedSession) snapshotRemote() (net.Conn, uint64, <-chan struct{}, bool) {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.remoteConn, fs.remoteGen, fs.changedCh, fs.closed
}

func (fs *framedSession) swapRemote(newConn net.Conn) net.Conn {
	fs.mu.Lock()
	old := fs.remoteConn
	if fs.closed {
		fs.mu.Unlock()
		if newConn != nil {
			_ = newConn.Close()
		}
		return old
	}
	fs.remoteConn = newConn
	fs.remoteGen++
	oldCh := fs.changedCh
	fs.changedCh = make(chan struct{})
	fs.mu.Unlock()
	close(oldCh)
	return old
}

func (fs *framedSession) close() {
	fs.mu.Lock()
	if fs.closed {
		fs.mu.Unlock()
		return
	}
	fs.closed = true
	old := fs.remoteConn
	fs.remoteConn = nil
	oldCh := fs.changedCh
	fs.changedCh = make(chan struct{})
	fs.mu.Unlock()
	close(oldCh)
	if old != nil {
		_ = old.Close()
	}
	_ = fs.clientConn.Close()
}

func (fs *framedSession) writeClient(b []byte) error {
	fs.clientWrMu.Lock()
	defer fs.clientWrMu.Unlock()
	_, err := fs.clientConn.Write(b)
	return err
}

func (fs *framedSession) rememberVia(origAddr, origProto, headerAddr string) {
	fs.mu.Lock()
	if origAddr != "" {
		fs.origViaAddr = origAddr
	}
	if origProto != "" {
		fs.origViaProto = origProto
	}
	if headerAddr != "" {
		fs.headerAddr = headerAddr
	}
	fs.mu.Unlock()
}

func (fs *framedSession) viaState() (origAddr, origProto, headerAddr string) {
	fs.mu.Lock()
	defer fs.mu.Unlock()
	return fs.origViaAddr, fs.origViaProto, fs.headerAddr
}

func startSipRelay(
	parentCtx context.Context,
	srv *tsnet.Server,
	getIP func() string,
	remoteHost string,
	remotePort int,
	transport string,
	tlsRootCAs *x509.CertPool,
) (*sipRelayInstance, error) {
	ctx, cancel := context.WithCancel(parentCtx)
	t := strings.ToUpper(strings.TrimSpace(transport))
	if t != "TCP" && t != "TLS" {
		t = "UDP"
	}

	inst := &sipRelayInstance{
		key:        fmt.Sprintf("%s:%d:%s", strings.ToLower(remoteHost), remotePort, t),
		transport:  t,
		remoteHost: remoteHost,
		remotePort: remotePort,
		srv:        srv,
		getIP:      getIP,
		ctx:        ctx,
		cancel:     cancel,
		tlsRootCAs: tlsRootCAs,
	}

	switch t {
	case "UDP":
		if err := inst.startUdp(ctx); err != nil {
			cancel()
			return nil, err
		}
	case "TCP":
		if err := inst.startTcp(ctx); err != nil {
			cancel()
			return nil, err
		}
	case "TLS":
		if err := inst.startTlsTunnel(ctx); err != nil {
			cancel()
			return nil, err
		}
	}

	go inst.cleanupLoop(ctx)
	return inst, nil
}

func (s *sipRelayInstance) startUdp(ctx context.Context) error {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return fmt.Errorf("listen local sip udp: %w", err)
	}
	tailConn, tailPortStr, err := s.openTailUdp()
	if err != nil {
		_ = localConn.Close()
		return err
	}

	s.mu.Lock()
	s.udpLocal = localConn
	s.udpTail = tailConn
	s.udpTailPort = tailPortStr
	s.localPort = localConn.LocalAddr().(*net.UDPAddr).Port
	s.mu.Unlock()

	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	// Local liblinphone -> Tailnet PBX
	go func() {
		defer func() { _ = recover() }()
		buf := make([]byte, 65535)
		for {
			n, src, err := localConn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			if !peerIsLoopback(src) {
				emitLog("SIP relay rejected non-loopback UDP peer: " + src.String())
				continue
			}
			s.mu.Lock()
			s.lastClient = src
			tc := s.udpTail
			tp := s.udpTailPort
			s.mu.Unlock()

			if tc == nil {
				continue
			}

			remoteAddr, err := s.resolveRemoteUdp(ctx)
			if err != nil {
				continue
			}

			tailIP := s.resolveTailIP(ctx)
			tailAddr := ""
			if tailIP != "" && tp != "" {
				tailAddr = net.JoinHostPort(tailIP, tp)
			}

			outPacket := s.processOutboundSip(buf[:n], src.String(), localProxyAddr, tailAddr, tailIP)
			if _, werr := tc.WriteTo(outPacket, remoteAddr); werr != nil && ctx.Err() == nil {
				// Socket went stale after network change or Doze — trigger self-healing rebind
				s.rebindTailUdp()
			}
		}
	}()

	// Tailnet PBX -> Local liblinphone (self-healing: never dies on transient ReadFrom errors)
	go func() {
		defer func() { _ = recover() }()
		buf := make([]byte, 65535)
		for {
			if ctx.Err() != nil {
				return
			}
			s.mu.Lock()
			tc := s.udpTail
			s.mu.Unlock()

			if tc == nil {
				newConn, newPort, err := s.openTailUdp()
				if err != nil {
					select {
					case <-ctx.Done():
						return
					case <-time.After(1 * time.Second):
						continue
					}
				}
				s.mu.Lock()
				s.udpTail = newConn
				s.udpTailPort = newPort
				tc = newConn
				s.mu.Unlock()
			}

			n, _, err := tc.ReadFrom(buf)
			if err != nil {
				if ctx.Err() != nil {
					return
				}
				// Reopen tailnet UDP socket while keeping local 127.0.0.1 port alive
				_ = tc.Close()
				s.mu.Lock()
				if s.udpTail == tc {
					s.udpTail = nil
					s.udpTailPort = ""
				}
				s.mu.Unlock()
				select {
				case <-ctx.Done():
					return
				case <-time.After(400 * time.Millisecond):
				}
				continue
			}
			s.mu.Lock()
			client := s.lastClient
			s.mu.Unlock()
			if client == nil {
				continue
			}
			inPacket := s.processInboundSip(buf[:n])
			_, _ = localConn.WriteToUDP(inPacket, client)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = localConn.Close()
		s.mu.Lock()
		tc := s.udpTail
		s.udpTail = nil
		s.mu.Unlock()
		if tc != nil {
			_ = tc.Close()
		}
	}()

	return nil
}

func (s *sipRelayInstance) openTailUdp() (net.PacketConn, string, error) {
	tailConn, err := listenTailnetUdp(s.srv, s.getIP)
	if err != nil {
		return nil, "", fmt.Errorf("listen tailnet sip udp: %w", err)
	}
	_, tailPortStr, _ := net.SplitHostPort(tailConn.LocalAddr().String())
	return tailConn, tailPortStr, nil
}

// rebindTailUdp closes the current tailnet UDP socket so the inbound pump reopens a fresh one
// bound to the active WireGuard/MagicSock stack without disrupting liblinphone's loopback port.
func (s *sipRelayInstance) rebindTailUdp() {
	s.mu.Lock()
	tc := s.udpTail
	s.udpTail = nil
	s.udpTailPort = ""
	s.cachedResolveAt = time.Time{}
	s.mu.Unlock()
	if tc != nil {
		_ = tc.Close()
	}
}

func (s *sipRelayInstance) startTcp(ctx context.Context) error {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return fmt.Errorf("listen local sip tcp: %w", err)
	}
	s.tcpListen = ln
	s.localPort = ln.Addr().(*net.TCPAddr).Port
	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	go func() {
		for {
			clientConn, err := ln.Accept()
			if err != nil {
				return
			}
			if !peerIsLoopback(clientConn.RemoteAddr()) {
				emitLog("SIP relay rejected non-loopback peer: " + clientConn.RemoteAddr().String())
				_ = clientConn.Close()
				continue
			}
			go s.handleTcpConnection(ctx, clientConn, localProxyAddr)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()
	return nil
}

// startTlsTunnel accepts the plaintext loopback leg from liblinphone and
// terminates TLS at the bridge (issue #377): the bridge dials the remote
// over tsnet and wraps that leg in TLS (ServerName = remote host, verified
// against tlsRootCAs or system roots — never insecure), then runs the same
// framed SIP/SDP processing and RTP relaying as the TCP path. The old
// blind io.Copy tunnel left SDP advertising c=127.0.0.1 with no media
// relay, so return RTP went to the far end's own loopback (RX=0).
// Plaintext exists only on the in-process loopback leg; the tsnet leg is
// TLS end-to-end between bridge and remote.
func (s *sipRelayInstance) startTlsTunnel(ctx context.Context) error {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return fmt.Errorf("listen local sip tls: %w", err)
	}
	s.tcpListen = ln
	s.localPort = ln.Addr().(*net.TCPAddr).Port
	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	go func() {
		for {
			clientConn, err := ln.Accept()
			if err != nil {
				return
			}
			if !peerIsLoopback(clientConn.RemoteAddr()) {
				emitLog("SIP relay rejected non-loopback peer: " + clientConn.RemoteAddr().String())
				_ = clientConn.Close()
				continue
			}
			go s.handleTlsConnection(ctx, clientConn, localProxyAddr)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()
	return nil
}

// dialTCPImpl dials the remote plain leg via tsnet, or via the injected
// dialTCP seam when set (tests).
func (s *sipRelayInstance) dialTCPImpl(ctx context.Context, remoteTarget string) (net.Conn, error) {
	if s.dialTCP != nil {
		return s.dialTCP(ctx, remoteTarget)
	}
	return s.srv.Dial(ctx, "tcp", remoteTarget)
}

func (s *sipRelayInstance) handleTlsConnection(ctx context.Context, clientConn net.Conn, localProxyAddr string) {
	defer func() { _ = recover() }()
	defer clientConn.Close()

	remoteTarget := net.JoinHostPort(s.remoteHost, strconv.Itoa(s.remotePort))
	// dialCtx must outlive the TLS handshake below (dialRemoteTLS derives
	// its handshake context from it): cancelling after Dial but before the
	// handshake fails every connection with context.Canceled (review find).
	dialCtx, dialCancel := context.WithTimeout(ctx, 12*time.Second)
	defer dialCancel()
	plainConn, err := s.dialTCPImpl(dialCtx, remoteTarget)
	if err != nil {
		return
	}
	tlsConn, err := dialRemoteTLS(dialCtx, plainConn, s.remoteHost, s.tlsRootCAs)
	if err != nil {
		if ctx.Err() == nil {
			emitLog("SIP relay TLS handshake failed: " + s.key + ": " + err.Error())
		}
		return
	}
	defer tlsConn.Close()

	s.serveFramedConnection(ctx, clientConn, tlsConn, localProxyAddr)
}

// startSocksTunnel accepts the plaintext loopback leg and dials the
// remote through the configured SOCKS5 proxy (optionally over verified
// TLS when socksProxyTls is true), then verified SIP-over-TLS.
func (s *sipRelayInstance) startSocksTunnel(ctx context.Context) error {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return fmt.Errorf("listen local sip socks: %w", err)
	}
	s.tcpListen = ln
	s.localPort = ln.Addr().(*net.TCPAddr).Port
	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	go func() {
		for {
			clientConn, err := ln.Accept()
			if err != nil {
				return
			}
			if !peerIsLoopback(clientConn.RemoteAddr()) {
				emitLog("SIP relay rejected non-loopback peer: " + clientConn.RemoteAddr().String())
				_ = clientConn.Close()
				continue
			}
			go s.handleSocksConnection(ctx, clientConn, localProxyAddr)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()
	return nil
}

func (s *sipRelayInstance) dialSocksRemote(ctx context.Context) (net.Conn, error) {
	dialCtx, dialCancel := context.WithTimeout(ctx, 12*time.Second)
	defer dialCancel()
	var d net.Dialer
	rawConn, err := d.DialContext(dialCtx, "tcp", s.socksProxy)
	if err != nil {
		emitLog("SIP relay SOCKS dial failed: " + s.key + ": " + err.Error())
		return nil, err
	}
	var proxyConn net.Conn = rawConn
	if s.socksProxyTls {
		// Verify TLS to the SOCKS5 proxy BEFORE running RFC 1928/1929 handshake.
		proxyConn, err = dialRemoteTLS(dialCtx, rawConn, s.socksProxyHost, s.tlsRootCAs)
		if err != nil {
			emitLog("SIP relay SOCKS TLS handshake failed: " + s.key + ": " + err.Error())
			return nil, err
		}
	}
	if err := socks5Connect(dialCtx, proxyConn, s.remoteHost, s.remotePort, s.socksUser, s.socksPassword); err != nil {
		emitLog("SIP relay SOCKS handshake failed: " + s.key + ": " + err.Error())
		_ = proxyConn.Close()
		return nil, err
	}
	tlsConn, err := dialRemoteTLS(dialCtx, proxyConn, s.remoteHost, s.tlsRootCAs)
	if err != nil {
		emitLog("SIP relay TLS handshake failed: " + s.key + ": " + err.Error())
		return nil, err
	}
	return tlsConn, nil
}

func (s *sipRelayInstance) handleSocksConnection(ctx context.Context, clientConn net.Conn, localProxyAddr string) {
	defer func() { _ = recover() }()
	defer clientConn.Close()

	tlsConn, err := s.dialSocksRemote(ctx)
	if err != nil {
		return
	}
	if !s.turnMode {
		defer tlsConn.Close()
	}

	s.serveFramedConnection(ctx, clientConn, tlsConn, localProxyAddr)
}

// socks5Connect drives an RFC 1928/1929 client handshake on an established
// connection (plain TCP or already wrapped in verified TLS): greeting
// (NO_AUTH, plus USERPASS when credentials are present), optional
// username/password auth, then CONNECT to host:port. Errors are
// category-only (never credentials).
func socks5Connect(ctx context.Context, conn net.Conn, host string, port int, user, pass string) error {
	if deadline, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(deadline)
		defer func() { _ = conn.SetDeadline(time.Time{}) }()
	}
	writeAll := func(b []byte) error {
		for len(b) > 0 {
			n, err := conn.Write(b)
			if err != nil {
				return err
			}
			b = b[n:]
		}
		return nil
	}
	readN := func(n int) ([]byte, error) {
		buf := make([]byte, n)
		if _, err := io.ReadFull(conn, buf); err != nil {
			return nil, err
		}
		return buf, nil
	}

	greeting := []byte{0x05, 0x02, 0x00, 0x02}
	if user == "" && pass == "" {
		greeting = []byte{0x05, 0x01, 0x00}
	}
	if err := writeAll(greeting); err != nil {
		return fmt.Errorf("socks greeting write: %w", err)
	}
	sel, err := readN(2)
	if err != nil {
		return fmt.Errorf("socks greeting read: %w", err)
	}
	if sel[0] != 0x05 {
		return errors.New("socks malformed method selection")
	}
	switch sel[1] {
	case 0x00: // NO_AUTH accepted
	case 0x02: // USERPASS
		if user == "" || pass == "" {
			return errors.New("socks auth required but no credentials configured")
		}
		if len(user) > 255 || len(pass) > 255 {
			return errors.New("socks credentials too long")
		}
		req := make([]byte, 0, 3+len(user)+len(pass))
		req = append(req, 0x01, byte(len(user)))
		req = append(req, user...)
		req = append(req, byte(len(pass)))
		req = append(req, pass...)
		if err := writeAll(req); err != nil {
			return fmt.Errorf("socks auth write: %w", err)
		}
		st, err := readN(2)
		if err != nil {
			return fmt.Errorf("socks auth read: %w", err)
		}
		if st[0] != 0x01 || st[1] != 0x00 {
			return errors.New("socks authentication refused")
		}
	case 0xFF:
		return errors.New("socks no acceptable methods")
	default:
		return errors.New("socks malformed method selection")
	}

	addr, err := socks5Address(host, port)
	if err != nil {
		return err
	}
	connectReq := append([]byte{0x05, 0x01, 0x00}, addr...)
	if err := writeAll(connectReq); err != nil {
		return fmt.Errorf("socks connect write: %w", err)
	}
	head, err := readN(4)
	if err != nil {
		return fmt.Errorf("socks connect read: %w", err)
	}
	if head[0] != 0x05 || head[2] != 0x00 {
		return errors.New("socks malformed connect reply")
	}
	rep := head[1]
	var addrLen int
	switch head[3] {
	case 0x01:
		addrLen = 4
	case 0x04:
		addrLen = 16
	case 0x03:
		lb, err := readN(1)
		if err != nil {
			return fmt.Errorf("socks connect read: %w", err)
		}
		if lb[0] == 0 {
			return errors.New("socks malformed connect reply")
		}
		addrLen = 1 + int(lb[0])
	default:
		return errors.New("socks malformed connect reply")
	}
	if _, err := readN(addrLen + 2); err != nil {
		return fmt.Errorf("socks connect read: %w", err)
	}
	if rep != 0x00 {
		return fmt.Errorf("socks connect refused rep=0x%02x", rep)
	}
	return nil
}

func socks5Address(host string, port int) ([]byte, error) {
	if port < 1 || port > 65535 {
		return nil, errors.New("socks invalid port")
	}
	portBytes := []byte{byte(port >> 8), byte(port)}
	if ip := net.ParseIP(host); ip != nil {
		if v4 := ip.To4(); v4 != nil {
			return append(append([]byte{0x01}, v4...), portBytes...), nil
		}
		v6 := ip.To16()
		if v6 == nil {
			return nil, errors.New("socks invalid IP host")
		}
		return append(append([]byte{0x04}, v6...), portBytes...), nil
	}
	octets := []byte(host)
	if len(octets) < 1 || len(octets) > 255 {
		return nil, errors.New("socks invalid domain host")
	}
	out := []byte{0x03, byte(len(octets))}
	out = append(out, octets...)
	return append(out, portBytes...), nil
}

// dialRemoteTLS wraps plainConn in a client TLS session to serverName with
// certificate verification (RootCAs may be nil for system roots). On any
// handshake failure it closes plainConn and returns the error — callers
// must never fall back to plaintext or insecure verification.
func dialRemoteTLS(ctx context.Context, plainConn net.Conn, serverName string, roots *x509.CertPool) (net.Conn, error) {
	hsCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	tlsConn := tls.Client(plainConn, &tls.Config{
		RootCAs:    roots,
		ServerName: serverName,
		MinVersion: tls.VersionTLS12,
		// Some public SIP providers (e.g. voip.ms toronto3) offer ONLY
		// TLS 1.2 RSA key-exchange suites, which Go >= 1.22 no longer
		// sends by default (handshake dies with alert 40). Offer them
		// explicitly alongside the ECDHE defaults; AEAD suites only for
		// RSA kex (no RC4/3DES/CBC-RSA legacy).
		CipherSuites: []uint16{
			tls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
			tls.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
			tls.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384,
			tls.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
			tls.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305,
			tls.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305,
			tls.TLS_RSA_WITH_AES_256_GCM_SHA384,
			tls.TLS_RSA_WITH_AES_128_GCM_SHA256,
		},
	})
	if err := tlsConn.HandshakeContext(hsCtx); err != nil {
		_ = plainConn.Close()
		return nil, err
	}
	return tlsConn, nil
}

func (s *sipRelayInstance) handleTcpConnection(ctx context.Context, clientConn net.Conn, localProxyAddr string) {
	defer func() { _ = recover() }()
	defer clientConn.Close()
	remoteTarget := net.JoinHostPort(s.remoteHost, strconv.Itoa(s.remotePort))
	dialCtx, dialCancel := context.WithTimeout(ctx, 12*time.Second)
	remoteConn, err := s.srv.Dial(dialCtx, "tcp", remoteTarget)
	dialCancel()
	if err != nil {
		return
	}
	defer remoteConn.Close()

	s.serveFramedConnection(ctx, clientConn, remoteConn, localProxyAddr)
}

// resolveTailIP returns the cached tailnet IPv4, fetching it via the
// tsnet status path when the cache is empty (mirrors listenTailnetUdp).
// Outbound SDP rewrite is skipped entirely on empty IP, so a transient
// cache miss at INVITE time silently black-holes return media (#377) —
// the fetch fallback closes that window. Diagnostics are emitLog()ed by
// callers on skip.
func (s *sipRelayInstance) resolveTailIP(ctx context.Context) string {
	if s.getIP != nil {
		if ip := strings.TrimSpace(s.getIP()); ip != "" {
			return ip
		}
	}
	if s.srv == nil {
		return ""
	}
	// Negative-cache the fetch: while the cache is empty, at most one
	// status lookup per 2s window (checker concern: per-frame blocking
	// fetches would stall outbound SIP/RTP forwarding). Positive results
	// are reused for 30s (curIP updates via getIP above take precedence
	// as soon as the status callback repopulates the cache).
	s.resolveMu.Lock()
	now := time.Now()
	if s.lastResolvedIP != "" && now.Sub(s.lastResolveAt) < 30*time.Second {
		ip := s.lastResolvedIP
		s.resolveMu.Unlock()
		return ip
	}
	if s.lastResolveEmpty && now.Sub(s.lastResolveAt) < 2*time.Second {
		s.resolveMu.Unlock()
		return ""
	}
	s.resolveMu.Unlock()

	fetchCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	ip := fetchTailscaleIPv4(fetchCtx, s.srv)

	s.resolveMu.Lock()
	s.lastResolveAt = time.Now()
	s.lastResolvedIP = ip
	s.lastResolveEmpty = ip == ""
	s.resolveMu.Unlock()
	return ip
}

// serveFramedConnection pumps framed SIP in both directions with outbound/
// inbound processing (SDP endpoint rewrite + RTP relay creation). Shared by
// plaintext TCP, tsnet TLS-terminating, SOCKS passthrough, and SOCKS+TURN paths.
func (s *sipRelayInstance) serveFramedConnection(ctx context.Context, clientConn, remoteConn net.Conn, localProxyAddr string) {
	if s.socksMode && s.turnMode {
		s.serveSocksTurnFramedConnection(ctx, clientConn, remoteConn, localProxyAddr)
		return
	}

	var wg sync.WaitGroup
	wg.Add(2)

	// Outbound SIP frames (local liblinphone -> remote)
	go func() {
		defer wg.Done()
		reader := bufio.NewReader(clientConn)
		tailAddr := remoteConn.LocalAddr().String()
		for {
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				return
			}
			if s.socksMode {
				// SOCKS slice A: true signaling-only passthrough.
				// Headers/SDP stay byte-identical to what the engine
				// emitted (media direct) when turnMode is false.
				if _, err := remoteConn.Write(frame); err != nil {
					return
				}
				continue
			}
			tailIP := s.resolveTailIP(ctx)
			rewritten := s.processOutboundSip(frame, clientConn.RemoteAddr().String(), localProxyAddr, tailAddr, tailIP)
			if _, err := remoteConn.Write(rewritten); err != nil {
				return
			}
		}
	}()

	// Inbound SIP frames (remote -> local liblinphone)
	go func() {
		defer wg.Done()
		reader := bufio.NewReader(remoteConn)
		for {
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				return
			}
			rewritten := frame
			if !s.socksMode {
				rewritten = s.processInboundSip(frame)
			}
			if _, err := clientConn.Write(rewritten); err != nil {
				return
			}
		}
	}()

	wg.Wait()
}

func (s *sipRelayInstance) serveSocksTurnFramedConnection(ctx context.Context, clientConn, remoteConn net.Conn, localProxyAddr string) {
	sess := newFramedSession(clientConn, remoteConn)
	s.registerSession(sess)
	defer func() {
		s.unregisterSession(sess)
		sess.close()
	}()

	writeRemote := func(data []byte) error {
		for attempt := 0; attempt < 2; attempt++ {
			rc, gen, _, closed := sess.snapshotRemote()
			if closed || ctx.Err() != nil {
				return net.ErrClosed
			}
			if rc == nil {
				sess.dialMu.Lock()
				rc, gen, _, closed = sess.snapshotRemote()
				if closed || ctx.Err() != nil {
					sess.dialMu.Unlock()
					return net.ErrClosed
				}
				if rc == nil {
					newRC, err := s.dialSocksRemote(ctx)
					if err != nil {
						sess.dialMu.Unlock()
						return err
					}
					old := sess.swapRemote(newRC)
					if old != nil {
						_ = old.Close()
					}
					rc, gen, _, closed = sess.snapshotRemote()
					if closed || rc == nil {
						// Session closed concurrently (swapRemote left
						// remote nil): never dereference a nil conn
						// (#500 review).
						sess.dialMu.Unlock()
						return net.ErrClosed
					}
				}
				sess.dialMu.Unlock()
			}
			if _, err := rc.Write(data); err == nil {
				return nil
			}
			_, curGen, _, closed := sess.snapshotRemote()
			if closed || ctx.Err() != nil {
				return net.ErrClosed
			}
			if curGen != gen && attempt == 0 {
				continue
			}
			return errors.New("remote write failed")
		}
		return errors.New("remote write failed")
	}

	var wg sync.WaitGroup
	wg.Add(2)

	// Outbound SIP frames (local engine -> remote via SOCKS+TLS with TURN SDP rewrite)
	go func() {
		defer wg.Done()
		reader := bufio.NewReader(clientConn)
		for {
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				sess.close()
				return
			}
			localClientAddr := ""
			if clientConn.RemoteAddr() != nil {
				localClientAddr = clientConn.RemoteAddr().String()
			}
			rewritten, failResp, failReason := s.processOutboundSocksTurnSip(ctx, sess, frame, localClientAddr, localProxyAddr)
			if failReason != "" {
				// Fail closed: never send unrewritten SDP to the remote SIP server.
				if len(failResp) > 0 {
					_ = sess.writeClient(failResp)
				}
				emitRelayMediaFailed(s.key, failReason)
				continue
			}
			if len(rewritten) > 0 {
				if err := writeRemote(rewritten); err != nil {
					sess.close()
					return
				}
			}
		}
	}()

	// Inbound SIP frames (remote -> local engine with TURN permission/channel bind + SDP rewrite to 127.0.0.1)
	go func() {
		defer wg.Done()
		var lastRC net.Conn
		var lastGen uint64
		var reader *bufio.Reader
		for {
			rc, gen, changedCh, closed := sess.snapshotRemote()
			if closed || ctx.Err() != nil {
				return
			}
			if rc == nil {
				select {
				case <-changedCh:
				case <-ctx.Done():
					return
				}
				continue
			}
			if rc != lastRC || gen != lastGen || reader == nil {
				lastRC = rc
				lastGen = gen
				reader = bufio.NewReader(rc)
			}
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				_, curGen, _, closed := sess.snapshotRemote()
				if closed || ctx.Err() != nil {
					return
				}
				if curGen != gen {
					// Remote socket intentionally replaced by RebindSocksTurnRelays.
					reader = nil
					continue
				}
				sess.close()
				return
			}
			rewritten, failResp, failReason := s.processInboundSocksTurnSip(ctx, sess, frame)
			if failReason != "" {
				// Fail closed: never leak raw remote peer media address to local engine.
				if len(failResp) > 0 {
					_ = writeRemote(failResp)
				}
				emitRelayMediaFailed(s.key, failReason)
				continue
			}
			if len(rewritten) > 0 {
				if err := sess.writeClient(rewritten); err != nil {
					sess.close()
					return
				}
			}
		}
	}()

	wg.Wait()
}

func (s *sipRelayInstance) registerSession(sess *framedSession) {
	s.mu.Lock()
	s.sessions = append(s.sessions, sess)
	s.mu.Unlock()
}

func (s *sipRelayInstance) unregisterSession(sess *framedSession) {
	s.mu.Lock()
	kept := s.sessions[:0]
	for _, cur := range s.sessions {
		if cur != sess {
			kept = append(kept, cur)
		}
	}
	s.sessions = kept
	s.mu.Unlock()
}

// socksTurnHeaderAddr chooses a non-loopback address to place in outbound Via/Contact
// headers on the remote SIP-over-TLS leg. When socksProxyHost is a non-loopback host/IP
// (normal production), it is used because that is the egress endpoint the registrar sees;
// otherwise (e.g. loopback proxy in tests) it falls back to an active TURN relayed IP or
// "relay.invalid" (RFC 7118 style) so raw 127.0.0.1 is never leaked.
func (s *sipRelayInstance) socksTurnHeaderAddr(relayedIP string) string {
	port := s.localPort
	if port <= 0 {
		port = 5061
	}
	if s.socksProxyHost != "" {
		ip := net.ParseIP(s.socksProxyHost)
		if ip == nil || !ip.IsLoopback() {
			return net.JoinHostPort(s.socksProxyHost, strconv.Itoa(port))
		}
	}
	if relayedIP != "" {
		if ip := net.ParseIP(relayedIP); ip == nil || !ip.IsLoopback() {
			return net.JoinHostPort(relayedIP, strconv.Itoa(port))
		}
	}
	return fmt.Sprintf("relay.invalid:%d", port)
}

func (s *sipRelayInstance) activeRelayedIP() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i := len(s.audioRelays) - 1; i >= 0; i-- {
		p := s.audioRelays[i]
		if !p.isClosed() && p.rtp != nil {
			p.rtp.mu.Lock()
			ip := p.rtp.relayedIP
			p.rtp.mu.Unlock()
			if ip != "" {
				return ip
			}
		}
	}
	return ""
}

func (s *sipRelayInstance) processOutboundSocksTurnSip(ctx context.Context, sess *framedSession, raw []byte, localClientAddr, localProxyAddr string) (rewritten []byte, failResp []byte, failReason string) {
	if isSipKeepaliveFrame(raw) {
		// RFC 5626 keepalive: forward verbatim, never a media failure.
		return raw, nil, ""
	}
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		// TURN mode invariant (#500 review): unparseable frames never
		// pass through untouched - drop fail-closed.
		return nil, nil, "turn-unparsed-message"
	}
	meta := parseSipMeta(headers)
	origViaAddr, origViaProto := extractTopVia(headers)

	newHeaders := headers
	newBody := body
	relayedIPForHeaders := s.activeRelayedIP()

	if isSdpMessage(headers) && len(body) > 0 {
		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{
			StripCandidates:  true,
			ForceRtcpAddress: true,
		}
		var created []*mediaRelayPair
		failSetup := func(reason string) ([]byte, []byte, string) {
			for _, p := range created {
				s.removeAndClosePair(p)
			}
			var resp []byte
			if !meta.isResponse {
				resp = synthesizeSip503(headers, reason)
			}
			return nil, resp, reason
		}

		changed := false
		if ep.Audio != nil && ep.Audio.Port > 0 {
			pair, createdNow, err := s.getOrCreateTurnMediaRelay(ctx, meta.callID, false)
			if err != nil {
				emitLog("SOCKS+TURN audio allocate FAILED for " + s.key + ": " + err.Error())
				return failSetup("turn-allocate-failed")
			}
			if createdNow {
				created = append(created, pair)
			}
			rtpAlloc, rtcpAlloc := pair.turnAllocs()
			if rtpAlloc == nil || rtcpAlloc == nil {
				return failSetup("turn-allocation-unavailable")
			}
			rtpAddr := rtpAlloc.RelayedAddr()
			rtcpAddr := rtcpAlloc.RelayedAddr()
			if rtpAddr == nil || rtcpAddr == nil {
				return failSetup("turn-relayed-addr-missing")
			}
			pair.rtp.setLocalTarget(ep.Audio.Port)
			rtcpPort := ep.Audio.RtcpPort
			if rtcpPort <= 0 {
				rtcpPort = ep.Audio.Port + 1
			}
			pair.rtcp.setLocalTarget(rtcpPort)
			spec.IP = rtpAddr.IP.String()
			spec.Audio = &sdpMediaRewrite{
				IP:       rtpAddr.IP.String(),
				Port:     rtpAddr.Port,
				RtcpIP:   rtcpAddr.IP.String(),
				RtcpPort: rtcpAddr.Port,
			}
			relayedIPForHeaders = rtpAddr.IP.String()
			changed = true
		}

		if ep.Video != nil && ep.Video.Port > 0 {
			pair, createdNow, err := s.getOrCreateTurnMediaRelay(ctx, meta.callID, true)
			if err != nil {
				emitLog("SOCKS+TURN video allocate FAILED for " + s.key + ": " + err.Error())
				return failSetup("turn-allocate-failed")
			}
			if createdNow {
				created = append(created, pair)
			}
			rtpAlloc, rtcpAlloc := pair.turnAllocs()
			if rtpAlloc == nil || rtcpAlloc == nil {
				return failSetup("turn-allocation-unavailable")
			}
			rtpAddr := rtpAlloc.RelayedAddr()
			rtcpAddr := rtcpAlloc.RelayedAddr()
			if rtpAddr == nil || rtcpAddr == nil {
				return failSetup("turn-relayed-addr-missing")
			}
			pair.rtp.setLocalTarget(ep.Video.Port)
			rtcpPort := ep.Video.RtcpPort
			if rtcpPort <= 0 {
				rtcpPort = ep.Video.Port + 1
			}
			pair.rtcp.setLocalTarget(rtcpPort)
			if spec.IP == "" {
				spec.IP = rtpAddr.IP.String()
				relayedIPForHeaders = rtpAddr.IP.String()
			}
			spec.Video = &sdpMediaRewrite{
				IP:       rtpAddr.IP.String(),
				Port:     rtpAddr.Port,
				RtcpIP:   rtcpAddr.IP.String(),
				RtcpPort: rtcpAddr.Port,
			}
			changed = true
		}

		if changed {
			newBody = rewriteSdpEndpoints(body, spec)
			newHeaders = updateContentLength(newHeaders, len(newBody))
		} else if sdpHasActiveMedia(body) {
			// TURN mode invariant (#500 review): an SDP offer with
			// active media this bridge cannot relay (no qualifying
			// audio/video endpoint) must never leave unrewritten -
			// its candidates/addresses would be forwarded verbatim.
			// Fail closed. All-disabled SDP (hold: every m= port 0)
			// has no receivable endpoint and forwards as-is.
			return failSetup("turn-sdp-no-relayed-endpoint")
		}
	}

	headerAddr := s.socksTurnHeaderAddr(relayedIPForHeaders)
	if !meta.isResponse {
		sess.rememberVia(origViaAddr, origViaProto, headerAddr)
	}
	newHeaders = rewriteSocksTurnOutboundHeaders(newHeaders, localClientAddr, localProxyAddr, headerAddr)

	s.releaseCallMediaIfDialogEnded(meta)

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out, nil, ""
}

func (s *sipRelayInstance) processInboundSocksTurnSip(ctx context.Context, sess *framedSession, raw []byte) (rewritten []byte, failResp []byte, failReason string) {
	if isSipKeepaliveFrame(raw) {
		// RFC 5626 keepalive: forward verbatim, never a media failure.
		return raw, nil, ""
	}
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		// TURN mode invariant (#500 review): never forward unparseable
		// frames untouched toward the engine - drop fail-closed.
		return nil, nil, "turn-unparsed-message"
	}
	meta := parseSipMeta(headers)
	newHeaders := headers
	newBody := body

	if meta.isResponse {
		origAddr, origProto, headerAddr := sess.viaState()
		newHeaders = rewriteSocksTurnInboundVia(newHeaders, origAddr, origProto, headerAddr)
	}

	if isSdpMessage(headers) && len(body) > 0 {
		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{
			IP:               "127.0.0.1",
			StripCandidates:  true,
			ForceRtcpAddress: true,
		}
		var created []*mediaRelayPair
		failSetup := func(reason string) ([]byte, []byte, string) {
			for _, p := range created {
				s.removeAndClosePair(p)
			}
			var resp []byte
			if !meta.isResponse {
				resp = synthesizeSip503(headers, reason)
			}
			return nil, resp, reason
		}

		changed := false
		if ep.Audio != nil && ep.Audio.Port > 0 && ep.Audio.IP != "" {
			pair, createdNow, err := s.getOrCreateTurnMediaRelay(ctx, meta.callID, false)
			if err != nil {
				emitLog("SOCKS+TURN inbound audio allocate FAILED for " + s.key + ": " + err.Error())
				return failSetup("turn-allocate-failed")
			}
			if createdNow {
				created = append(created, pair)
			}
			if err := s.bindTurnPairRemote(ctx, pair, ep.Audio.IP, ep.Audio.Port, ep.Audio.RtcpPort); err != nil {
				emitLog("SOCKS+TURN audio bindPeer FAILED for " + s.key + ": " + err.Error())
				return failSetup("turn-bind-failed")
			}
			spec.Audio = &sdpMediaRewrite{
				IP:       "127.0.0.1",
				Port:     pair.rtp.localPort,
				RtcpIP:   "127.0.0.1",
				RtcpPort: pair.rtcp.localPort,
			}
			changed = true
		}

		if ep.Video != nil && ep.Video.Port > 0 && ep.Video.IP != "" {
			pair, createdNow, err := s.getOrCreateTurnMediaRelay(ctx, meta.callID, true)
			if err != nil {
				emitLog("SOCKS+TURN inbound video allocate FAILED for " + s.key + ": " + err.Error())
				return failSetup("turn-allocate-failed")
			}
			if createdNow {
				created = append(created, pair)
			}
			if err := s.bindTurnPairRemote(ctx, pair, ep.Video.IP, ep.Video.Port, ep.Video.RtcpPort); err != nil {
				emitLog("SOCKS+TURN video bindPeer FAILED for " + s.key + ": " + err.Error())
				return failSetup("turn-bind-failed")
			}
			spec.Video = &sdpMediaRewrite{
				IP:       "127.0.0.1",
				Port:     pair.rtp.localPort,
				RtcpIP:   "127.0.0.1",
				RtcpPort: pair.rtcp.localPort,
			}
			changed = true
		}

		if changed {
			newBody = rewriteSdpEndpoints(body, spec)
			newHeaders = updateContentLength(newHeaders, len(newBody))
		} else if sdpHasActiveMedia(body) {
			// TURN mode invariant (#500 review): remote SDP with
			// active media this bridge cannot relay/bind must never
			// reach the engine unrewritten (raw peer addresses /
			// candidates). Fail closed. All-disabled SDP (hold)
			// forwards as-is - no receivable endpoint exists.
			return failSetup("turn-sdp-no-relayed-endpoint")
		}
	}

	// A 2xx INVITE response establishes the dialog: later failed
	// re-INVITEs must not release its media (#500 ccpump review).
	if meta.isResponse && meta.cseqMethod == "INVITE" && meta.statusCode >= 200 && meta.statusCode < 300 {
		s.markCallEstablished(meta.callID)
	}
	s.releaseCallMediaIfDialogEnded(meta)

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out, nil, ""
}

func (s *sipRelayInstance) bindTurnPairRemote(ctx context.Context, pair *mediaRelayPair, remoteIP string, rtpPort, rtcpPort int) error {
	ip := net.ParseIP(remoteIP)
	if ip == nil {
		return errors.New("invalid remote media IP")
	}
	if rtcpPort <= 0 {
		rtcpPort = rtpPort + 1
	}
	rtpAlloc, rtcpAlloc := pair.turnAllocs()
	if rtpAlloc == nil || rtcpAlloc == nil {
		return errors.New("turn allocation unavailable")
	}
	bindCtx, cancel := context.WithTimeout(ctx, turnTxTimeout*2)
	defer cancel()
	if _, err := rtpAlloc.bindPeer(bindCtx, ip, rtpPort); err != nil {
		return err
	}
	if _, err := rtcpAlloc.bindPeer(bindCtx, ip, rtcpPort); err != nil {
		return err
	}
	// Bind targets on rtpRelay so #475 spoofed-source drop enforces exact peer endpoints.
	pair.rtp.setRemoteTarget(remoteIP, rtpPort)
	pair.rtcp.setRemoteTarget(remoteIP, rtcpPort)
	return nil
}

func (s *sipRelayInstance) getOrCreateTurnMediaRelay(ctx context.Context, callID string, isVideo bool) (*mediaRelayPair, bool, error) {
	s.mu.Lock()
	list := &s.audioRelays
	if isVideo {
		list = &s.videoRelays
	}
	for i := len(*list) - 1; i >= 0; i-- {
		p := (*list)[i]
		if p.isClosed() {
			continue
		}
		if callID != "" && p.callID == callID && !p.isIdle(90*time.Second) {
			s.mu.Unlock()
			return p, false, nil
		}
		if callID == "" && !p.isIdle(90*time.Second) {
			s.mu.Unlock()
			return p, false, nil
		}
	}
	cfg := *s.turnCfg
	s.mu.Unlock()

	pair, err := newTurnMediaRelayPair(ctx, cfg, callID, isVideo, s.onTurnAllocationFailed)
	if err != nil {
		return nil, false, err
	}
	if pair.failed.Load() {
		pair.close()
		return nil, false, errors.New("turn allocation failed during setup")
	}
	s.mu.Lock()
	if s.ctx != nil && s.ctx.Err() != nil {
		s.mu.Unlock()
		pair.close()
		return nil, false, net.ErrClosed
	}
	if isVideo {
		s.videoRelays = append(s.videoRelays, pair)
	} else {
		s.audioRelays = append(s.audioRelays, pair)
	}
	s.mu.Unlock()

	kind := "audio"
	if isVideo {
		kind = "video"
	}
	emitLog(fmt.Sprintf("SOCKS+TURN media pair ready kind=%s rtpLocal=%d rtcpLocal=%d",
		kind, pair.rtp.localPort, pair.rtcp.localPort))
	return pair, true, nil
}

func (s *sipRelayInstance) onTurnAllocationFailed(pair *mediaRelayPair, reason string) {
	// Mark failed even when the pair is not registered yet (#500
	// ccpump review): getOrCreateTurnMediaRelay checks the flag after
	// construction so a pre-registration allocation death can never
	// register a dead pair advertising a stale relayed endpoint.
	pair.failed.Store(true)
	if s.removePairIfPresent(pair) {
		pair.close()
		emitLog("SOCKS+TURN media allocation failed for " + s.key + ": " + reason)
		emitRelayMediaFailed(s.key, reason)
	}
}

func (s *sipRelayInstance) removePairIfPresent(target *mediaRelayPair) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	found := false
	filter := func(list []*mediaRelayPair) []*mediaRelayPair {
		kept := list[:0]
		for _, p := range list {
			if p == target {
				found = true
				continue
			}
			kept = append(kept, p)
		}
		return kept
	}
	s.audioRelays = filter(s.audioRelays)
	s.videoRelays = filter(s.videoRelays)
	return found
}

func (s *sipRelayInstance) removeAndClosePair(target *mediaRelayPair) {
	s.removePairIfPresent(target)
	target.close()
}

func (s *sipRelayInstance) releaseCallMediaRelays(callID string) {
	var toClose []*mediaRelayPair
	s.mu.Lock()
	drain := func(list []*mediaRelayPair) []*mediaRelayPair {
		kept := list[:0]
		for _, p := range list {
			if callID == "" || p.callID == callID {
				toClose = append(toClose, p)
				continue
			}
			kept = append(kept, p)
		}
		return kept
	}
	s.audioRelays = drain(s.audioRelays)
	s.videoRelays = drain(s.videoRelays)
	s.mu.Unlock()
	for _, p := range toClose {
		p.close()
	}
}

// releaseCallMediaIfDialogEnded releases a call's TURN media on dialog
// end (#500 ccpump review): BYE always releases; a CANCEL or INVITE
// error response releases only when the dialog was never established
// (initial INVITE failed). A failed re-INVITE glare/706/CANCEL on an
// established dialog leaves the negotiated media untouched.
func (s *sipRelayInstance) releaseCallMediaIfDialogEnded(meta sipMeta) {
	if !isDialogEndMessage(meta) {
		return
	}
	if !meta.isResponse && meta.method == "BYE" {
		s.releaseCallMediaRelays(meta.callID)
		return
	}
	if s.callEstablished(meta.callID) {
		return
	}
	s.releaseCallMediaRelays(meta.callID)
}

func (s *sipRelayInstance) markCallEstablished(callID string) {
	s.mu.Lock()
	pairs := append([]*mediaRelayPair(nil), s.audioRelays...)
	pairs = append(pairs, s.videoRelays...)
	s.mu.Unlock()
	for _, p := range pairs {
		if p.callID == callID {
			p.markEstablished()
		}
	}
}

func (s *sipRelayInstance) callEstablished(callID string) bool {
	s.mu.Lock()
	pairs := append([]*mediaRelayPair(nil), s.audioRelays...)
	pairs = append(pairs, s.videoRelays...)
	s.mu.Unlock()
	for _, p := range pairs {
		if p.callID == callID && p.isEstablished() {
			return true
		}
	}
	return false
}

// rebindSocksTurn tears down stale remote SOCKS/TLS sockets and TURN allocations on
// network handoff, allocates fresh TURN allocations for active calls (preserving local
// loopback ports), rebinds existing remote peer targets, and emits OnRelayRebound(key).
func (s *sipRelayInstance) rebindSocksTurn() {
	if s.ctx != nil && s.ctx.Err() != nil {
		return
	}
	s.mu.Lock()
	pairs := make([]*mediaRelayPair, 0, len(s.audioRelays)+len(s.videoRelays))
	for _, p := range s.audioRelays {
		if !p.isClosed() {
			pairs = append(pairs, p)
		}
	}
	for _, p := range s.videoRelays {
		if !p.isClosed() {
			pairs = append(pairs, p)
		}
	}
	sessions := append([]*framedSession(nil), s.sessions...)
	cfg := *s.turnCfg
	s.mu.Unlock()

	failed := false
	for _, p := range pairs {
		if s.ctx != nil && s.ctx.Err() != nil {
			return
		}
		failCb := func(reason string) {
			s.onTurnAllocationFailed(p, reason)
		}
		newRtp, err := newTurnAllocation(s.ctx, cfg, failCb)
		if err != nil {
			failed = true
			s.removeAndClosePair(p)
			continue
		}
		newRtcp, err := newTurnAllocation(s.ctx, cfg, failCb)
		if err != nil {
			_ = newRtp.Close()
			failed = true
			s.removeAndClosePair(p)
			continue
		}
		if rtpTarget := p.rtp.getRemoteTarget(); rtpTarget != nil {
			bctx, bcancel := context.WithTimeout(s.ctx, turnTxTimeout)
			_, berr := newRtp.bindPeer(bctx, rtpTarget.IP, rtpTarget.Port)
			bcancel()
			if berr != nil {
				_ = newRtp.Close()
				_ = newRtcp.Close()
				failed = true
				s.removeAndClosePair(p)
				continue
			}
		}
		if rtcpTarget := p.rtcp.getRemoteTarget(); rtcpTarget != nil {
			bctx, bcancel := context.WithTimeout(s.ctx, turnTxTimeout)
			_, berr := newRtcp.bindPeer(bctx, rtcpTarget.IP, rtcpTarget.Port)
			bcancel()
			if berr != nil {
				_ = newRtp.Close()
				_ = newRtcp.Close()
				failed = true
				s.removeAndClosePair(p)
				continue
			}
		}
		if err := p.replaceTurnAllocs(newRtp, newRtcp); err != nil {
			failed = true
			s.removeAndClosePair(p)
			continue
		}
	}

	for _, sess := range sessions {
		old := sess.swapRemote(nil)
		if old != nil {
			_ = old.Close()
		}
		if s.ctx != nil && s.ctx.Err() != nil {
			return
		}
		sess.dialMu.Lock()
		newRC, err := s.dialSocksRemote(s.ctx)
		if err == nil {
			if prev := sess.swapRemote(newRC); prev != nil {
				_ = prev.Close()
			}
		} else {
			// Redial failure is a rebind failure (#500 ccpump review):
			// mark failed so OnRelayRebound is NOT emitted for a
			// session whose SIP leg was never re-established.
			failed = true
			emitLog("SOCKS+TURN rebind redial failed for " + s.key + ": " + err.Error())
		}
		sess.dialMu.Unlock()
	}

	if s.ctx != nil && s.ctx.Err() != nil {
		return
	}
	if failed {
		emitRelayMediaFailed(s.key, "turn-rebind-failed")
		return
	}
	emitRelayRebound(s.key)
}

func readSipTcpFrame(r *bufio.Reader) ([]byte, error) {
	var headerBuf strings.Builder
	for {
		line, err := r.ReadString('\n')
		if err != nil {
			return nil, err
		}
		// Keepalive CRLF ping
		if headerBuf.Len() == 0 && (line == "\r\n" || line == "\n") {
			return []byte(line), nil
		}
		headerBuf.WriteString(line)
		if line == "\r\n" || line == "\n" {
			break
		}
	}
	headers := headerBuf.String()
	contentLen := parseContentLength(headers)
	if contentLen <= 0 {
		return []byte(headers), nil
	}
	if contentLen > 256*1024 {
		return nil, errors.New("sip tcp body too large")
	}
	body := make([]byte, contentLen)
	if _, err := io.ReadFull(r, body); err != nil {
		return nil, err
	}
	out := make([]byte, 0, len(headers)+len(body))
	out = append(out, headers...)
	out = append(out, body...)
	return out, nil
}

func (s *sipRelayInstance) processOutboundSip(raw []byte, localClientAddr, localProxyAddr, tailAddr, tailIP string) []byte {
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw
	}
	newHeaders := rewriteSipHeadersForOutbound(headers, localClientAddr, localProxyAddr, tailAddr)
	newBody := body

	if isSdpMessage(newHeaders) && len(body) > 0 && tailIP == "" {
		// Diagnostics (#377): SDP left unrewritten advertises loopback and
		// black-holes return media; make the skip visible in device logs.
		emitLog("SIP relay SDP rewrite skipped: no tailIP")
	}
	if isSdpMessage(newHeaders) && len(body) > 0 && tailIP != "" {
		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{IP: tailIP}
		changed := false

		if ep.Audio != nil && ep.Audio.Port > 0 {
			if pair := s.getOrCreateActiveMediaRelay(false); pair != nil {
				pair.rtp.setLocalTarget(ep.Audio.Port)
				rtcpPort := ep.Audio.RtcpPort
				if rtcpPort <= 0 {
					rtcpPort = ep.Audio.Port + 1
				}
				pair.rtcp.setLocalTarget(rtcpPort)
				spec.Audio = &sdpMediaRewrite{
					Port:     pair.rtp.tailPort,
					RtcpPort: pair.rtcp.tailPort,
				}
				changed = true
			}
		}

		if ep.Video != nil && ep.Video.Port > 0 {
			if pair := s.getOrCreateActiveMediaRelay(true); pair != nil {
				pair.rtp.setLocalTarget(ep.Video.Port)
				rtcpPort := ep.Video.RtcpPort
				if rtcpPort <= 0 {
					rtcpPort = ep.Video.Port + 1
				}
				pair.rtcp.setLocalTarget(rtcpPort)
				spec.Video = &sdpMediaRewrite{
					Port:     pair.rtp.tailPort,
					RtcpPort: pair.rtcp.tailPort,
				}
				changed = true
			}
		}

		if changed {
			newBody = rewriteSdpEndpoints(body, spec)
			newHeaders = updateContentLength(newHeaders, len(newBody))
		}
	}

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out
}

func (s *sipRelayInstance) processInboundSip(raw []byte) []byte {
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw
	}
	newHeaders := headers
	newBody := body

	if isSdpMessage(headers) && len(body) > 0 {
		ep := extractSdpEndpoints(body)
		spec := sdpRewriteSpec{IP: "127.0.0.1"}
		changed := false

		if ep.Audio != nil && ep.Audio.Port > 0 && ep.Audio.IP != "" {
			if pair := s.getOrCreateActiveMediaRelay(false); pair != nil {
				pair.rtp.setRemoteTarget(ep.Audio.IP, ep.Audio.Port)
				rtcpPort := ep.Audio.RtcpPort
				if rtcpPort <= 0 {
					rtcpPort = ep.Audio.Port + 1
				}
				pair.rtcp.setRemoteTarget(ep.Audio.IP, rtcpPort)
				spec.Audio = &sdpMediaRewrite{
					Port:     pair.rtp.localPort,
					RtcpPort: pair.rtcp.localPort,
				}
				changed = true
			}
		}

		if ep.Video != nil && ep.Video.Port > 0 && ep.Video.IP != "" {
			if pair := s.getOrCreateActiveMediaRelay(true); pair != nil {
				pair.rtp.setRemoteTarget(ep.Video.IP, ep.Video.Port)
				rtcpPort := ep.Video.RtcpPort
				if rtcpPort <= 0 {
					rtcpPort = ep.Video.Port + 1
				}
				pair.rtcp.setRemoteTarget(ep.Video.IP, rtcpPort)
				spec.Video = &sdpMediaRewrite{
					Port:     pair.rtp.localPort,
					RtcpPort: pair.rtcp.localPort,
				}
				changed = true
			}
		}

		if changed {
			newBody = rewriteSdpEndpoints(body, spec)
			newHeaders = updateContentLength(headers, len(newBody))
		}
	}

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out
}

func (s *sipRelayInstance) getOrCreateActiveMediaRelay(isVideo bool) *mediaRelayPair {
	s.mu.Lock()
	defer s.mu.Unlock()

	list := &s.audioRelays
	if isVideo {
		list = &s.videoRelays
	}

	// Reuse latest active media relay if recent (handles INVITE + 200 OK + re-INVITE cleanly)
	if len(*list) > 0 {
		last := (*list)[len(*list)-1]
		if !last.isIdle(90 * time.Second) {
			return last
		}
	}
	pair, err := newMediaRelayPair(s.srv, s.getIP, isVideo)
	kind := "audio"
	if isVideo {
		kind = "video"
	}
	if err != nil {
		// Diagnostics (#377): pair creation previously failed silently,
		// leaving SDP unrewritten with no trace in device logs.
		emitLog("SIP relay media pair FAILED kind=" + kind + ": " + err.Error())
		return nil
	}
	emitLog(fmt.Sprintf("SIP relay media pair ready kind=%s rtpLocal=%d rtpTail=%d rtcpLocal=%d rtcpTail=%d",
		kind, pair.rtp.localPort, pair.rtp.tailPort, pair.rtcp.localPort, pair.rtcp.tailPort))
	*list = append(*list, pair)
	return pair
}

func (s *sipRelayInstance) resolveRemoteUdp(ctx context.Context) (*net.UDPAddr, error) {
	if ip := net.ParseIP(s.remoteHost); ip != nil {
		return &net.UDPAddr{IP: ip, Port: s.remotePort}, nil
	}

	s.mu.Lock()
	cached := s.cachedRemoteIP
	fresh := cached != nil && time.Since(s.cachedResolveAt) < 30*time.Second
	s.mu.Unlock()
	if fresh {
		return &net.UDPAddr{IP: cached, Port: s.remotePort}, nil
	}

	// Resolve MagicDNS (*.ts.net) via tsnet's own resolver with bounded timeout
	lookupCtx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()

	lc, err := s.srv.LocalClient()
	if err == nil {
		if status, err := lc.Status(lookupCtx); err == nil && status != nil {
			needle := strings.ToLower(strings.TrimSuffix(s.remoteHost, "."))
			for _, peer := range status.Peer {
				dnsName := strings.ToLower(strings.TrimSuffix(peer.DNSName, "."))
				hostName := strings.ToLower(peer.HostName)
				if dnsName == needle || hostName == needle {
					for _, addr := range peer.TailscaleIPs {
						if addr.Is4() {
							resolved := net.IP(addr.AsSlice())
							s.mu.Lock()
							s.cachedRemoteIP = resolved
							s.cachedResolveAt = time.Now()
							s.mu.Unlock()
							return &net.UDPAddr{IP: resolved, Port: s.remotePort}, nil
						}
					}
				}
			}
		}
	}
	ips, err := net.DefaultResolver.LookupIP(lookupCtx, "ip4", s.remoteHost)
	if err == nil && len(ips) > 0 {
		s.mu.Lock()
		s.cachedRemoteIP = ips[0]
		s.cachedResolveAt = time.Now()
		s.mu.Unlock()
		return &net.UDPAddr{IP: ips[0], Port: s.remotePort}, nil
	}
	// Fall back to last-known resolved IP during transient resolver hiccups
	if cached != nil {
		return &net.UDPAddr{IP: cached, Port: s.remotePort}, nil
	}
	return nil, fmt.Errorf("cannot resolve %s", s.remoteHost)
}

func (s *sipRelayInstance) cleanupLoop(ctx context.Context) {
	ticker := time.NewTicker(2 * time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			// Drain expired pairs under the lock, close them after
			// unlocking (#500 ccpump review): TURN Close does blocking
			// Refresh(0) network I/O and must not stall relay-wide
			// operations behind s.mu.
			s.mu.Lock()
			expired := pruneRelays(&s.audioRelays, 10*time.Minute)
			expired = append(expired, pruneRelays(&s.videoRelays, 10*time.Minute)...)
			s.mu.Unlock()
			for _, p := range expired {
				p.close()
			}
		}
	}
}

// pruneRelays removes idle pairs from the list and returns them for
// closing by the caller (outside any lock).
func pruneRelays(list *[]*mediaRelayPair, maxIdle time.Duration) []*mediaRelayPair {
	var expired []*mediaRelayPair
	kept := (*list)[:0]
	for _, p := range *list {
		if p.isIdle(maxIdle) {
			expired = append(expired, p)
		} else {
			kept = append(kept, p)
		}
	}
	*list = kept
	return expired
}

func (s *sipRelayInstance) close() {
	s.cancel()
	s.mu.Lock()
	audio := s.audioRelays
	s.audioRelays = nil
	video := s.videoRelays
	s.videoRelays = nil
	sessions := s.sessions
	s.sessions = nil
	ln := s.tcpListen
	s.mu.Unlock()
	if ln != nil {
		_ = ln.Close()
	}
	for _, sess := range sessions {
		sess.close()
	}
	for _, p := range audio {
		p.close()
	}
	for _, p := range video {
		p.close()
	}
}
