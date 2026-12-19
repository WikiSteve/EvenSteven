package tsbridge

import (
	"bufio"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"fmt"
	"io"
	"math/big"
	"net"
	"strings"
	"testing"
	"time"
)

// testCAAndLeaf generates a CA and a leaf certificate with IP SAN 127.0.0.1
// signed by it, returning the leaf keypair config and the CA PEM pool.
func testCAAndLeaf(t *testing.T) (tls.Certificate, *x509.CertPool) {
	t.Helper()
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caTpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "test-ca"},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
		KeyUsage:              x509.KeyUsageCertSign,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTpl, caTpl, &caKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	caCert, err := x509.ParseCertificate(caDER)
	if err != nil {
		t.Fatal(err)
	}
	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leafTpl := &x509.Certificate{
		SerialNumber: big.NewInt(2),
		Subject:      pkix.Name{CommonName: "127.0.0.1"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
	}
	leafDER, err := x509.CreateCertificate(rand.Reader, leafTpl, caCert, &leafKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	leafKeyDER, err := x509.MarshalECPrivateKey(leafKey)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := tls.X509KeyPair(
		pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: leafDER}),
		pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: leafKeyDER}),
	)
	if err != nil {
		t.Fatal(err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})) {
		t.Fatal("CA PEM not appended")
	}
	return cert, pool
}

func startTestTlsServer(t *testing.T, cert tls.Certificate) (addr string, accept func() (net.Conn, error), closeFn func()) {
	t.Helper()
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{Certificates: []tls.Certificate{cert}})
	if err != nil {
		t.Fatal(err)
	}
	return ln.Addr().String(), ln.Accept, func() { _ = ln.Close() }
}

func TestDialRemoteTLSVerifiesServerNameAndCA(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
	go func() {
		if conn, err := accept(); err == nil {
			defer func() { _ = conn.Close() }()
			buf := make([]byte, 16)
			_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
			_, _ = conn.Read(buf)
		}
	}()

	plain, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := dialRemoteTLS(ctx, plain, "127.0.0.1", pool)
	if err != nil {
		t.Fatalf("dialRemoteTLS with CA pool + IP SAN: %v", err)
	}
	defer func() { _ = conn.Close() }()
	if _, ok := conn.(*tls.Conn); !ok {
		t.Fatalf("expected *tls.Conn, got %T", conn)
	}
}

func TestDialRemoteTLSRejectsUntrustedCA(t *testing.T) {
	cert, _ := testCAAndLeaf(t)
	_, otherPool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
	go func() {
		if conn, err := accept(); err == nil {
			defer func() { _ = conn.Close() }()
			buf := make([]byte, 16)
			_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
			_, _ = conn.Read(buf)
		}
	}()

	plain, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	conn, err := dialRemoteTLS(ctx, plain, "127.0.0.1", otherPool)
	if err == nil {
		_ = conn.Close()
		t.Fatal("expected handshake failure with untrusted CA, got success")
	}
	// Fail-closed: underlying plain connection must be closed by the helper.
	buf := make([]byte, 1)
	_ = plain.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, rerr := plain.Read(buf); rerr == nil {
		t.Fatal("plain connection still readable after failed handshake; helper must close it")
	}
}

func TestServeFramedOverTLSForwardsSipFrames(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	// Fake SIP server behind TLS: reads one frame, replies 200.
	serverErr := make(chan error, 1)
	received := make(chan string, 1)
	go func() {
		conn, err := accept()
		if err != nil {
			serverErr <- err
			return
		}
		defer func() { _ = conn.Close() }()
		reader := bufio.NewReader(conn)
		frame, err := readSipTcpFrame(reader)
		if err != nil {
			serverErr <- err
			return
		}
		received <- string(frame)
		resp := "SIP/2.0 200 OK\r\n" +
			"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1\r\n" +
			"From: <sip:101@127.0.0.1>;tag=1\r\n" +
			"To: <sip:101@127.0.0.1>\r\n" +
			"Call-ID: t1\r\n" +
			"CSeq: 1 REGISTER\r\n" +
			"Content-Length: 0\r\n\r\n"
		_, werr := conn.Write([]byte(resp))
		serverErr <- werr
	}()

	plain, err := net.DialTimeout("tcp", addr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	tlsConn, err := dialRemoteTLS(ctx, plain, "127.0.0.1", pool)
	if err != nil {
		t.Fatalf("dialRemoteTLS: %v", err)
	}
	defer func() { _ = tlsConn.Close() }()

	inst := &sipRelayInstance{transport: "TLS", localPort: 5060}
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	defer func() { _ = relaySide.Close() }()
	go inst.serveFramedConnection(ctx, relaySide, tlsConn, "127.0.0.1:5060")

	register := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1;rport\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\n" +
		"To: <sip:101@127.0.0.1>\r\n" +
		"Call-ID: t1\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:101@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Length: 0\r\n\r\n"

	done := make(chan error, 1)
	go func() {
		if _, err := clientSide.Write([]byte(register)); err != nil {
			done <- err
			return
		}
		_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
		buf := make([]byte, 4096)
		n, err := clientSide.Read(buf)
		if err != nil {
			done <- err
			return
		}
		if !strings.Contains(string(buf[:n]), "200 OK") {
			done <- errUnexpectedResponse(string(buf[:n]))
			return
		}
		done <- nil
	}()

	select {
	case got := <-received:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("server did not receive REGISTER frame over TLS relay:\n%s", got)
		}
	case err := <-serverErr:
		t.Fatalf("server error: %v", err)
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting for server to receive frame")
	}

	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("client round-trip: %v", err)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting for client response")
	}
	if err := <-serverErr; err != nil {
		t.Fatalf("server write error: %v", err)
	}
}

// TestHandleTlsConnectionEndToEnd is the regression test for the review
// finding where handleTlsConnection cancelled dialCtx after Dial and then
// reused it for the TLS handshake, failing every production connection
// with context.Canceled. It drives the real handler (injected loopback
// dialer standing in for tsnet) so the ctx lifecycle is covered.
func TestHandleTlsConnectionEndToEnd(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	addr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	received := make(chan string, 1)
	go func() {
		conn, err := accept()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		frame, err := readSipTcpFrame(bufio.NewReader(conn))
		if err != nil {
			return
		}
		received <- string(frame)
		resp := "SIP/2.0 200 OK\r\n" +
			"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1\r\n" +
			"From: <sip:101@127.0.0.1>;tag=1\r\n" +
			"To: <sip:101@127.0.0.1>\r\n" +
			"Call-ID: t1\r\n" +
			"CSeq: 1 REGISTER\r\n" +
			"Content-Length: 0\r\n\r\n"
		_, _ = conn.Write([]byte(resp))
	}()

	inst := &sipRelayInstance{
		transport:  "TLS",
		remoteHost: "127.0.0.1",
		remotePort: 5061,
		localPort:  5060,
		tlsRootCAs: pool,
		dialTCP: func(ctx context.Context, _ string) (net.Conn, error) {
			var d net.Dialer
			return d.DialContext(ctx, "tcp", addr)
		},
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.handleTlsConnection(ctx, relaySide, "127.0.0.1:5060")
	}()

	register := "REGISTER sip:127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1;rport\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\n" +
		"To: <sip:101@127.0.0.1>\r\n" +
		"Call-ID: t1\r\n" +
		"CSeq: 1 REGISTER\r\n" +
		"Contact: <sip:101@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Length: 0\r\n\r\n"

	go func() { _, _ = clientSide.Write([]byte(register)) }()

	select {
	case got := <-received:
		if !strings.Contains(got, "REGISTER") {
			t.Fatalf("server did not receive REGISTER over TLS-terminating handler:\n%s", got)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout: handler did not forward REGISTER (handshake ctx bug?)")
	}

	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	buf := make([]byte, 4096)
	n, err := clientSide.Read(buf)
	if err != nil {
		t.Fatalf("client read response: %v", err)
	}
	if !strings.Contains(string(buf[:n]), "200 OK") {
		t.Fatalf("unexpected response: %q", string(buf[:n]))
	}
	_ = clientSide.Close()
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("handler did not exit after client close")
	}
}

func TestResolveTailIP(t *testing.T) {
	ctx := context.Background()
	// Cached IP wins.
	inst := &sipRelayInstance{getIP: func() string { return "100.64.0.9" }}
	if got := inst.resolveTailIP(ctx); got != "100.64.0.9" {
		t.Fatalf("cached: got %q, want 100.64.0.9", got)
	}
	// Empty cache + no server -> "" (skip path, no panic).
	inst = &sipRelayInstance{getIP: func() string { return "" }}
	if got := inst.resolveTailIP(ctx); got != "" {
		t.Fatalf("empty+nil srv: got %q, want empty", got)
	}
	// Nil getIP + nil server -> "" (no panic).
	inst = &sipRelayInstance{}
	if got := inst.resolveTailIP(ctx); got != "" {
		t.Fatalf("nil getIP/srv: got %q, want empty", got)
	}
}

// TestPumpsDropUntilTargetsLearned pins the cross-learning pump contract
// behind the #377 RX=0 symptom: packets arriving before the opposite
// target is known are dropped; once set (or learned from the reverse
// direction's first packet), forwarding works.
func TestPumpsDropUntilTargetsLearned(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	tailConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tailConn.Close() }()

	relay := &rtpRelay{
		localConn:  localConn,
		tailConn:   tailConn,
		localPort:  localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive: time.Now(),
		kind:       "audio-rtp",
	}
	go relay.pumpLocalToTailnet()
	go relay.pumpTailnetToLocal(tailConn, 0)

	phoneSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneSock.Close() }()
	phoneAddr := phoneSock.LocalAddr().(*net.UDPAddr)
	remoteSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = remoteSock.Close() }()
	remoteAddr := remoteSock.LocalAddr().(*net.UDPAddr)

	buf := make([]byte, 64)
	expectNone := func(name string) {
		t.Helper()
		_ = phoneSock.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		_ = remoteSock.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		if name == "phone" {
			if n, _, err := phoneSock.ReadFromUDP(buf); err == nil {
				t.Fatalf("phone unexpectedly received %d bytes before target learned", n)
			}
		} else {
			if n, _, err := remoteSock.ReadFromUDP(buf); err == nil {
				t.Fatalf("remote unexpectedly received %d bytes before target learned", n)
			}
		}
	}

	// Phone -> tailnet as the very first packet: remoteTarget is nil
	// (outbound SDP processing never sets it), so the packet is dropped
	// at the relay — but the pump learns localTarget from its source.
	if _, err := phoneSock.WriteToUDP([]byte("up0"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	expectNone("remote")

	// Remote -> tailnet next: remoteTarget is learned from this packet's
	// source, and localTarget is already learned from up0, so the packet
	// is forwarded to the phone (cross-learning contract).
	if _, err := remoteSock.WriteToUDP([]byte("down1"), tailConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = phoneSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err := phoneSock.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("phone did not receive cross-learned packet: %v", err)
	}
	if string(buf[:n]) != "down1" {
		t.Fatalf("phone got %q, want down1", string(buf[:n]))
	}

	// Now remoteTarget is learned too: phone -> tailnet forwards.
	if _, err := phoneSock.WriteToUDP([]byte("up1"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = remoteSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err = remoteSock.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("remote did not receive forwarded packet after cross-learning: %v", err)
	}
	if string(buf[:n]) != "up1" {
		t.Fatalf("remote got %q, want up1", string(buf[:n]))
	}

	// Explicit SDP-style target setting also forwards (fresh relay state
	// via setLocalTarget/setRemoteTarget is exercised above implicitly
	// through learning; assert explicit setters accept the same addrs).
	relay.setLocalTarget(phoneAddr.Port)
	relay.setRemoteTarget("127.0.0.1", remoteAddr.Port)
}

type testAddr string

func (a testAddr) Network() string { return "test" }
func (a testAddr) String() string  { return string(a) }

func TestAddrToUDPAddrEquality(t *testing.T) {
	// Value equality must not depend on textual Addr formats: a generic
	// Addr and a concrete UDPAddr naming the same endpoint are equal,
	// a different port is not, unparseable/typed-nil normalize to nil.
	if !udpAddrEqual(addrToUDPAddr(testAddr("10.203.63.1:40000")),
		&net.UDPAddr{IP: net.ParseIP("10.203.63.1"), Port: 40000}) {
		t.Fatal("generic and concrete addrs for same endpoint not equal")
	}
	if udpAddrEqual(addrToUDPAddr(testAddr("10.203.63.1:40001")),
		&net.UDPAddr{IP: net.ParseIP("10.203.63.1"), Port: 40000}) {
		t.Fatal("different ports compared equal")
	}
	if addrToUDPAddr(testAddr("garbage")) != nil {
		t.Fatal("unparseable addr normalized non-nil")
	}
	if addrToUDPAddr((*net.UDPAddr)(nil)) != nil {
		t.Fatal("typed-nil addr normalized non-nil")
	}
}

func TestPeerIsLoopback(t *testing.T) {
	cases := []struct {
		addr net.Addr
		want bool
	}{
		{&net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 5060}, true},
		{&net.TCPAddr{IP: net.ParseIP("::1"), Port: 5060}, true},
		{&net.TCPAddr{IP: net.IPv4(10, 0, 0, 5), Port: 5060}, false},
		{&net.TCPAddr{IP: net.IPv4(192, 168, 1, 2), Port: 5060}, false},
		{&net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 5004}, true},
		{&net.UDPAddr{IP: net.IPv4(203, 0, 113, 7), Port: 5004}, false},
		{nil, false},
		{(*net.TCPAddr)(nil), false},
		{(*net.UDPAddr)(nil), false},
		{testAddr("127.0.0.1:9999"), true},
		{testAddr("[::1%lo]:9999"), true},
		{testAddr("203.0.113.9:9999"), false},
		{testAddr("garbage"), false},
	}
	for _, tc := range cases {
		if got := peerIsLoopback(tc.addr); got != tc.want {
			t.Errorf("peerIsLoopback(%v) = %v, want %v", tc.addr, got, tc.want)
		}
	}
}

// TestPumpsRejectSpoofedSourcesAfterSdpBind pins the loopback hardening:
// once SDP processing binds the local/remote targets, packets from any
// other source are dropped (never forwarded, never overwrite the bound
// target), while packets from the bound sources still forward.
func TestPumpsRejectSpoofedSourcesAfterSdpBind(t *testing.T) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = localConn.Close() }()
	tailConn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tailConn.Close() }()

	relay := &rtpRelay{
		localConn:  localConn,
		tailConn:   tailConn,
		localPort:  localConn.LocalAddr().(*net.UDPAddr).Port,
		lastActive: time.Now(),
		kind:       "audio-rtp",
	}
	go relay.pumpLocalToTailnet()
	go relay.pumpTailnetToLocal(tailConn, 0)

	phoneSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = phoneSock.Close() }()
	phoneAddr := phoneSock.LocalAddr().(*net.UDPAddr)
	remoteSock, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = remoteSock.Close() }()
	remoteAddr := remoteSock.LocalAddr().(*net.UDPAddr)
	foreignLocal, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = foreignLocal.Close() }()
	foreignRemote, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = foreignRemote.Close() }()

	// SDP-style binding of both targets.
	relay.setLocalTarget(phoneAddr.Port)
	relay.setRemoteTarget("127.0.0.1", remoteAddr.Port)

	buf := make([]byte, 64)
	expectNone := func(name string, sock *net.UDPConn) {
		t.Helper()
		_ = sock.SetReadDeadline(time.Now().Add(300 * time.Millisecond))
		if n, _, err := sock.ReadFromUDP(buf); err == nil {
			t.Fatalf("%s unexpectedly received %d bytes", name, n)
		}
	}

	// Foreign local source -> relay: dropped, remote receives nothing.
	if _, err := foreignLocal.WriteToUDP([]byte("evil-up"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	expectNone("remote", remoteSock)

	// Foreign remote source -> relay: dropped, phone receives nothing.
	if _, err := foreignRemote.WriteToUDP([]byte("evil-down"), tailConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	expectNone("phone", phoneSock)

	// Bound sources still forward both ways.
	if _, err := phoneSock.WriteToUDP([]byte("up-ok"), localConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = remoteSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err := remoteSock.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("remote did not receive bound-source packet: %v", err)
	}
	if string(buf[:n]) != "up-ok" {
		t.Fatalf("remote got %q, want up-ok", string(buf[:n]))
	}

	if _, err := remoteSock.WriteToUDP([]byte("down-ok"), tailConn.LocalAddr().(*net.UDPAddr)); err != nil {
		t.Fatal(err)
	}
	_ = phoneSock.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, _, err = phoneSock.ReadFromUDP(buf)
	if err != nil {
		t.Fatalf("phone did not receive bound-source packet: %v", err)
	}
	if string(buf[:n]) != "down-ok" {
		t.Fatalf("phone got %q, want down-ok", string(buf[:n]))
	}
}

// fakeSocksServer is a minimal RFC1928/1929 server for tests: it records
// the CONNECT target, optionally verifies credentials, then relays bytes
// to a fixed loopback upstream. Mode decides auth/connect outcomes.
type fakeSocksServer struct {
	ln        net.Listener
	upstream  string
	mode      string // "accept", "deny-auth", "refuse-connect"
	gotTarget chan string
}

func startFakeSocksServer(t *testing.T, upstream, mode string) (*fakeSocksServer, string) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	return serveFakeSocksListener(t, ln, upstream, mode)
}

func startFakeSocksTlsServer(t *testing.T, cert tls.Certificate, upstream, mode string) (*fakeSocksServer, string) {
	t.Helper()
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{cert},
		MinVersion:   tls.VersionTLS12,
	})
	if err != nil {
		t.Fatal(err)
	}
	return serveFakeSocksListener(t, ln, upstream, mode)
}

func serveFakeSocksListener(t *testing.T, ln net.Listener, upstream, mode string) (*fakeSocksServer, string) {
	t.Helper()
	s := &fakeSocksServer{ln: ln, upstream: upstream, mode: mode, gotTarget: make(chan string, 16)}
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			go s.serve(conn)
		}
	}()
	t.Cleanup(func() { _ = ln.Close() })
	return s, ln.Addr().String()
}

func (s *fakeSocksServer) serve(conn net.Conn) {
	defer func() { _ = conn.Close() }()
	// Greeting: VER NMETHODS METHODS
	hdr := make([]byte, 2)
	if _, err := io.ReadFull(conn, hdr); err != nil {
		return
	}
	methods := make([]byte, int(hdr[1]))
	if _, err := io.ReadFull(conn, methods); err != nil {
		return
	}
	if s.mode == "deny-auth" {
		_, _ = conn.Write([]byte{0x05, 0x02})
		authHead := make([]byte, 2)
		if _, err := io.ReadFull(conn, authHead); err != nil {
			return
		}
		ulen := int(authHead[1])
		uname := make([]byte, ulen)
		if _, err := io.ReadFull(conn, uname); err != nil {
			return
		}
		plenB := make([]byte, 1)
		if _, err := io.ReadFull(conn, plenB); err != nil {
			return
		}
		pass := make([]byte, int(plenB[0]))
		if _, err := io.ReadFull(conn, pass); err != nil {
			return
		}
		_, _ = conn.Write([]byte{0x01, 0x01}) // auth failure
		return
	}
	_, _ = conn.Write([]byte{0x05, 0x02})
	authHead := make([]byte, 2)
	if _, err := io.ReadFull(conn, authHead); err != nil {
		return
	}
	ulen := int(authHead[1])
	uname := make([]byte, ulen)
	if _, err := io.ReadFull(conn, uname); err != nil {
		return
	}
	plenB := make([]byte, 1)
	if _, err := io.ReadFull(conn, plenB); err != nil {
		return
	}
	pass := make([]byte, int(plenB[0]))
	if _, err := io.ReadFull(conn, pass); err != nil {
		return
	}
	if string(uname) != "socks-user" || string(pass) != "socks-pass" {
		_, _ = conn.Write([]byte{0x01, 0x01})
		return
	}
	_, _ = conn.Write([]byte{0x01, 0x00})
	// CONNECT request: VER CMD RSV ATYP ...
	req := make([]byte, 4)
	if _, err := io.ReadFull(conn, req); err != nil {
		return
	}
	var target string
	switch req[3] {
	case 0x01:
		b := make([]byte, 4)
		if _, err := io.ReadFull(conn, b); err != nil {
			return
		}
		target = net.IP(b).String()
	case 0x03:
		lb := make([]byte, 1)
		if _, err := io.ReadFull(conn, lb); err != nil {
			return
		}
		b := make([]byte, int(lb[0]))
		if _, err := io.ReadFull(conn, b); err != nil {
			return
		}
		target = string(b)
	default:
		return
	}
	pb := make([]byte, 2)
	if _, err := io.ReadFull(conn, pb); err != nil {
		return
	}
	port := int(pb[0])<<8 | int(pb[1])
	s.gotTarget <- target + ":" + itoa(port)
	if s.mode == "refuse-connect" {
		_, _ = conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	up, err := net.DialTimeout("tcp", s.upstream, 3*time.Second)
	if err != nil {
		_, _ = conn.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	defer func() { _ = up.Close() }()
	_, _ = conn.Write([]byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
	go func() { _, _ = io.Copy(up, conn) }()
	_, _ = io.Copy(conn, up)
}

func itoa(v int) string {
	if v == 0 {
		return "0"
	}
	digits := ""
	for v > 0 {
		digits = string(rune('0'+v%10)) + digits
		v /= 10
	}
	return digits
}

func TestServeFramedOverSocksForwardsSipFrames(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()

	// Fake TLS SIP registrar: read one frame, reply 200.
	received := make(chan string, 1)
	go func() {
		conn, err := accept()
		if err != nil {
			return
		}
		defer func() { _ = conn.Close() }()
		frame, err := readSipTcpFrame(bufio.NewReader(conn))
		if err != nil {
			return
		}
		received <- string(frame)
		resp := "SIP/2.0 200 OK\r\n" +
			"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1\r\n" +
			"From: <sip:101@127.0.0.1>;tag=1\r\n" +
			"To: <sip:101@127.0.0.1>\r\n" +
			"Call-ID: t1\r\n" +
			"CSeq: 1 REGISTER\r\n" +
			"Content-Length: 0\r\n\r\n"
		_, _ = conn.Write([]byte(resp))
	}()

	socks, socksAddr := startFakeSocksServer(t, tlsAddr, "accept")

	inst := &sipRelayInstance{
		transport:     "SOCKS5TLS",
		remoteHost:    "127.0.0.1",
		remotePort:    5061,
		localPort:     5060,
		tlsRootCAs:    pool,
		socksMode:     true,
		socksProxy:    socksAddr,
		socksUser:     "socks-user",
		socksPassword: "socks-pass",
		key:           "socks-test",
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	defer func() { _ = relaySide.Close() }()
	go inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")

	// INVITE with an SDP body: Slice A is byte-identical passthrough -
	// the registrar must receive exactly what the engine emitted (no
	// header/SDP rewrite in SOCKS mode, unlike the tsnet path).
	sdp := "v=0\r\n" +
		"o=- 1 1 IN IP4 127.0.0.1\r\n" +
		"s=-\r\n" +
		"c=IN IP4 127.0.0.1\r\n" +
		"t=0 0\r\n" +
		"m=audio 40000 RTP/AVP 0\r\n"
	invite := "INVITE sip:102@127.0.0.1 SIP/2.0\r\n" +
		"Via: SIP/2.0/TCP 127.0.0.1:5060;branch=z9hG4bK1;rport\r\n" +
		"From: <sip:101@127.0.0.1>;tag=1\r\n" +
		"To: <sip:102@127.0.0.1>\r\n" +
		"Call-ID: t1\r\n" +
		"CSeq: 1 INVITE\r\n" +
		"Contact: <sip:101@127.0.0.1:5060;transport=tcp>\r\n" +
		"Content-Type: application/sdp\r\n" +
		"Content-Length: " + itoa(len(sdp)) + "\r\n\r\n" + sdp

	go func() { _, _ = clientSide.Write([]byte(invite)) }()

	select {
	case got := <-received:
		if got != invite {
			t.Fatalf("SOCKS passthrough not byte-identical:\ngot:  %q\nwant: %q", got, invite)
		}
	case <-time.After(6 * time.Second):
		t.Fatal("timeout waiting for registrar frame via SOCKS")
	}

	select {
	case target := <-socks.gotTarget:
		if target != "127.0.0.1:5061" {
			t.Fatalf("SOCKS CONNECT target = %s, want 127.0.0.1:5061", target)
		}
	default:
		t.Fatal("SOCKS server never recorded CONNECT")
	}

	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	buf := make([]byte, 4096)
	n, err := clientSide.Read(buf)
	if err != nil {
		t.Fatalf("client read response via SOCKS relay: %v", err)
	}
	if !strings.Contains(string(buf[:n]), "200 OK") {
		t.Fatalf("unexpected response: %q", string(buf[:n]))
	}
}

func TestSocksAuthDeniedFailsClosed(t *testing.T) {
	cert, pool := testCAAndLeaf(t)
	tlsAddr, accept, closeFn := startTestTlsServer(t, cert)
	defer closeFn()
	accepted := make(chan struct{}, 1)
	go func() {
		if conn, err := accept(); err == nil {
			accepted <- struct{}{}
			_ = conn.Close()
		}
	}()

	_, socksAddr := startFakeSocksServer(t, tlsAddr, "deny-auth")
	inst := &sipRelayInstance{
		transport:     "SOCKS5TLS",
		remoteHost:    "127.0.0.1",
		remotePort:    5061,
		localPort:     5060,
		tlsRootCAs:    pool,
		socksMode:     true,
		socksProxy:    socksAddr,
		socksUser:     "socks-user",
		socksPassword: "wrong-pass",
		key:           "socks-test-deny",
	}

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	clientSide, relaySide := net.Pipe()
	defer func() { _ = clientSide.Close() }()
	done := make(chan struct{})
	go func() {
		defer close(done)
		inst.handleSocksConnection(ctx, relaySide, "127.0.0.1:5060")
	}()

	// Handler must fail closed (close client) without reaching the registrar.
	_ = clientSide.SetReadDeadline(time.Now().Add(5 * time.Second))
	buf := make([]byte, 16)
	if _, err := clientSide.Read(buf); err == nil {
		t.Fatal("expected handler to close client connection on auth denial")
	}
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("handler did not exit after auth denial")
	}
	select {
	case <-accepted:
		t.Fatal("registrar received a connection despite SOCKS auth denial")
	default:
	}
}

// TestEnsureSocksRelayConcurrentAndRotation: concurrent ensures for the
// same key converge on one relay/port; a password change replaces the
// relay (new instance carries the new credentials) instead of reusing
// the stale one.
func TestEnsureSocksRelayConcurrentAndRotation(t *testing.T) {
	const proxyPort = 19080
	args := func(pass string) (string, int, string, string, string, int, string) {
		return "127.0.0.1", proxyPort, "socks-user", pass, "127.0.0.1", 5061, ""
	}
	ports := make(chan int, 8)
	for i := 0; i < 8; i++ {
		go func() {
			ph, pp, pu, pw, rh, rp, ca := args("pass-a")
			ports <- EnsureSocksRelay(ph, pp, pu, pw, rh, rp, ca)
		}()
	}
	first := <-ports
	if first <= 0 {
		t.Fatalf("EnsureSocksRelay returned %d", first)
	}
	for i := 1; i < 8; i++ {
		if p := <-ports; p != first {
			t.Fatalf("concurrent ensure returned %d, want shared %d", p, first)
		}
	}

	ph, pp, pu, _, rh, rp, ca := args("pass-b")
	rotated := EnsureSocksRelay(ph, pp, pu, "pass-b", rh, rp, ca)
	if rotated <= 0 {
		t.Fatalf("rotated EnsureSocksRelay returned %d", rotated)
	}
	key := fmt.Sprintf("socks:%s:%d:%s->%s:%d", ph, pp, pu, rh, rp)
	mu.Lock()
	inst, ok := relays[key]
	mu.Unlock()
	if !ok {
		t.Fatalf("relay %q missing after rotation", key)
	}
	if inst.socksPassword != "pass-b" {
		t.Fatalf("relay still carries old credentials after rotation")
	}
	if inst.localPort != rotated {
		t.Fatalf("map relay port %d != returned %d", inst.localPort, rotated)
	}

	StopAllRelays()
	// After stop, the shared port must refuse new loopback connections.
	// Listener close happens on the instance ctx goroutine, so poll
	// briefly instead of asserting on the first dial.
	refused := false
	for i := 0; i < 50 && !refused; i++ {
		conn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", rotated), 100*time.Millisecond)
		if err != nil {
			refused = true
			break
		}
		_ = conn.Close()
		time.Sleep(40 * time.Millisecond)
	}
	if !refused {
		t.Fatal("loopback listener still accepting after StopAllRelays")
	}
}

// Probe/regression: server offers ONLY TLS_RSA_WITH_AES_256_GCM_SHA384
// (toronto3.voip.ms profile). Production dialRemoteTLS must complete.
func TestDialRemoteTLSRsaKeyExchangeServer(t *testing.T) {
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "127.0.0.1"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses:  []net.IP{net.IPv4(127, 0, 0, 1)},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "RSA PRIVATE KEY", Bytes: x509.MarshalPKCS1PrivateKey(key)})
	pair, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		t.Fatal(err)
	}
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{pair},
		CipherSuites: []uint16{tls.TLS_RSA_WITH_AES_256_GCM_SHA384},
		MinVersion:   tls.VersionTLS12,
		MaxVersion:   tls.VersionTLS12,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = ln.Close() }()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			defer func() { _ = c.Close() }()
			_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
			buf := make([]byte, 8)
			_, _ = c.Read(buf)
		}
	}()

	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(certPEM) {
		t.Fatal("pool append failed")
	}
	raw, err := net.DialTimeout("tcp", ln.Addr().String(), 5*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := dialRemoteTLS(context.Background(), raw, "127.0.0.1", pool)
	if err != nil {
		t.Fatalf("dialRemoteTLS against RSA-kex-only server: %v", err)
	}
	defer func() { _ = conn.Close() }()
	cs := conn.(*tls.Conn).ConnectionState()
	if cs.CipherSuite != tls.TLS_RSA_WITH_AES_256_GCM_SHA384 {
		t.Fatalf("negotiated suite = %#x, want TLS_RSA_WITH_AES_256_GCM_SHA384", cs.CipherSuite)
	}
	t.Logf("negotiated RSA suite OK: %#x", cs.CipherSuite)
}

type unexpectedResponseError string

func (e unexpectedResponseError) Error() string { return "unexpected response: " + string(e) }
func errUnexpectedResponse(s string) error      { return unexpectedResponseError(s) }
