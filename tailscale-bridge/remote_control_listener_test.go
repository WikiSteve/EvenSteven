package tsbridge

import (
	"context"
	"errors"
	"io"
	"net"
	"testing"
	"time"

	"tailscale.com/tsnet"
)

func TestPeerHasRequiredTag(t *testing.T) {
	tests := []struct {
		name     string
		tags     []string
		required string
		want     bool
	}{
		{"empty required always true", []string{"tag:prod"}, "", true},
		{"nil tags empty required", nil, "", true},
		{"exact tag with prefix on tag", []string{"tag:prod", "tag:lab-1"}, "prod", true},
		{"exact tag without prefix on required", []string{"tag:prod"}, "tag:prod", true},
		{"missing tag", []string{"tag:lab-1"}, "prod", false},
		{"nil tags with required", nil, "prod", false},
		{"case sensitive", []string{"tag:Prod"}, "prod", false},
		{"whitespace trimmed in tag", []string{" tag:prod "}, "prod", true},
		{"whitespace trimmed in required", []string{"tag:prod"}, "  prod  ", true},
		{"required tag: prefix stripped", []string{"prod"}, "tag:prod", true},
	}
	for _, tt := range tests {
		if got := peerHasRequiredTag(tt.tags, tt.required); got != tt.want {
			t.Errorf("%s: peerHasRequiredTag(%v, %q) = %v, want %v", tt.name, tt.tags, tt.required, got, tt.want)
		}
	}
}

func TestEnsureRemoteControlRelayValidation(t *testing.T) {
	cases := []struct {
		localPort   int
		tailnetPort int
	}{
		{0, 8477},
		{-1, 8477},
		{65536, 8477},
		{5000, 80},
		{5000, 1023},
		{5000, 0},
		{5000, 65536},
	}
	for _, c := range cases {
		if got := EnsureRemoteControlRelay(c.localPort, c.tailnetPort, ""); got != -1 {
			t.Errorf("EnsureRemoteControlRelay(%d,%d) = %d, want -1", c.localPort, c.tailnetPort, got)
		}
	}
	// No tsnet server running: -1 as well.
	if got := EnsureRemoteControlRelay(5000, 8477, ""); got != -1 {
		t.Errorf("EnsureRemoteControlRelay without a running server = %d, want -1", got)
	}
}

func TestRemoteControlPeerAllowed(t *testing.T) {
	boom := func(ctx context.Context, remoteAddr string) ([]string, error) {
		t.Error("whois must not be called when requiredTag is empty")
		return nil, errors.New("boom")
	}
	if !remoteControlPeerAllowed(context.Background(), nil, "100.64.0.1", "", boom) {
		t.Error("expected true when requiredTag is empty")
	}

	whoisErr := func(ctx context.Context, remoteAddr string) ([]string, error) {
		return nil, errors.New("whois unavailable")
	}
	if remoteControlPeerAllowed(context.Background(), nil, "100.64.0.1", "prod", whoisErr) {
		t.Error("expected false when whois errors and tag is required")
	}

	missing := func(ctx context.Context, remoteAddr string) ([]string, error) {
		return []string{"tag:lab-1"}, nil
	}
	if remoteControlPeerAllowed(context.Background(), nil, "100.64.0.1", "prod", missing) {
		t.Error("expected false when the required tag is missing")
	}

	present := func(ctx context.Context, remoteAddr string) ([]string, error) {
		return []string{"tag:prod", "tag:lab-1"}, nil
	}
	if !remoteControlPeerAllowed(context.Background(), nil, "100.64.0.1", "prod", present) {
		t.Error("expected true when the required tag is present")
	}

	// srv nil and whois nil: fail closed.
	if remoteControlPeerAllowed(context.Background(), nil, "100.64.0.1", "prod", nil) {
		t.Error("expected false when srv is nil and no whois is injected")
	}

	// The whois receives the peer address.
	var gotAddr string
	captured := func(ctx context.Context, remoteAddr string) ([]string, error) {
		gotAddr = remoteAddr
		return []string{"tag:prod"}, nil
	}
	if !remoteControlPeerAllowed(context.Background(), nil, "100.64.0.1", "prod", captured) {
		t.Fatal("expected true with captured whois")
	}
	if gotAddr != "100.64.0.1" {
		t.Errorf("whois remoteAddr = %q, want 100.64.0.1", gotAddr)
	}
}

func TestProxyRemoteControlConnsBidirectional(t *testing.T) {
	c1, c2 := net.Pipe()
	done := make(chan struct{})
	go func() {
		proxyRemoteControlConns(c1, c2)
		close(done)
	}()

	if _, err := c1.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 4)
	c2.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, err := c2.Read(buf)
	if err != nil {
		t.Fatalf("c2.Read: %v", err)
	}
	if string(buf[:n]) != "ping" {
		t.Fatalf("c2 received %q, want %q", buf[:n], "ping")
	}

	if _, err := c2.Write([]byte("pong")); err != nil {
		t.Fatal(err)
	}
	c1.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, err = c1.Read(buf)
	if err != nil {
		t.Fatalf("c1.Read: %v", err)
	}
	if string(buf[:n]) != "pong" {
		t.Fatalf("c1 received %q, want %q", buf[:n], "pong")
	}

	// Close one side; both copies must finish within 2s (no hang).
	if err := c1.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("proxy did not finish after one side closed")
	}
}

// withFakeRemoteControlWhois replaces the remoteControlWhoisFor seam for
// the duration of the test.
func withFakeRemoteControlWhois(t *testing.T, whois remoteControlWhoisFunc) {
	t.Helper()
	old := remoteControlWhoisFor
	remoteControlWhoisFor = func(srv *tsnet.Server) remoteControlWhoisFunc {
		return whois
	}
	t.Cleanup(func() { remoteControlWhoisFor = old })
}

// localStubPort starts a TCP listener that is never accepted, so a broken
// ACL path would still dial successfully and the test could tell.
func localStubPort(t *testing.T) int {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ln.Close() })
	return ln.Addr().(*net.TCPAddr).Port
}

func TestHandleRemoteControlConnRejectsWhenWhoisUnavailable(t *testing.T) {
	withFakeRemoteControlWhois(t, func(ctx context.Context, remoteAddr string) ([]string, error) {
		return nil, errors.New("whois unavailable")
	})
	localPort := localStubPort(t)

	c1, c2 := net.Pipe()
	done := make(chan struct{})
	go func() {
		handleRemoteControlConn(context.Background(), c2, localPort, "prod", nil)
		close(done)
	}()

	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("handleRemoteControlConn did not return")
	}
	c1.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, err := c1.Read(make([]byte, 1))
	if !errors.Is(err, io.EOF) {
		t.Fatalf("expected EOF (tailnet conn closed) on ACL rejection, got err=%v", err)
	}
}

func TestHandleRemoteControlConnRejectsWhenTagMissing(t *testing.T) {
	withFakeRemoteControlWhois(t, func(ctx context.Context, remoteAddr string) ([]string, error) {
		return []string{"tag:lab-1"}, nil
	})
	localPort := localStubPort(t)

	c1, c2 := net.Pipe()
	done := make(chan struct{})
	go func() {
		handleRemoteControlConn(context.Background(), c2, localPort, "prod", nil)
		close(done)
	}()

	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("handleRemoteControlConn did not return")
	}
	c1.SetReadDeadline(time.Now().Add(2 * time.Second))
	_, err := c1.Read(make([]byte, 1))
	if !errors.Is(err, io.EOF) {
		t.Fatalf("expected EOF (tailnet conn closed) on tag rejection, got err=%v", err)
	}
}

func TestStopRemoteControlRelayIdempotent(t *testing.T) {
	StopRemoteControlRelay()
	StopRemoteControlRelay()
}

func TestRemoteControlPeerIP(t *testing.T) {
	if got := remoteControlPeerIP(&net.TCPAddr{IP: net.ParseIP("100.64.0.1")}); got != "100.64.0.1" {
		t.Errorf("remoteControlPeerIP = %q, want 100.64.0.1", got)
	}
	if got := remoteControlPeerIP(&net.TCPAddr{IP: net.ParseIP("fe80::1"), Zone: "tailnet0"}); got != "fe80::1" {
		t.Errorf("remoteControlPeerIP = %q, want fe80::1", got)
	}
	if got := remoteControlPeerIP(nil); got != "" {
		t.Errorf("remoteControlPeerIP(nil) = %q, want empty", got)
	}
}

func TestHandleRemoteControlConnForwardsToLocalServer(t *testing.T) {
	// Local stand-in for the Kotlin remote-control server (127.0.0.1:localPort).
	localLn, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer localLn.Close()
	localPort := localLn.Addr().(*net.TCPAddr).Port

	// Local server: accept one conn, read "ping", write "pong".
	go func() {
		conn, err := localLn.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		buf := make([]byte, 4)
		conn.SetReadDeadline(time.Now().Add(2 * time.Second))
		if _, err := conn.Read(buf); err != nil {
			return
		}
		if string(buf[:len(buf)]) != "ping" {
			return
		}
		_, _ = conn.Write([]byte("pong"))
	}()

	// c1 is the tailnet peer side; c2 is the conn passed to
	// handleRemoteControlConn (net.Pipe pairs them, so writes on c1 are
	// readable on c2).
	c1, c2 := net.Pipe()
	done := make(chan struct{})
	go func() {
		handleRemoteControlConn(context.Background(), c2, localPort, "", nil)
		close(done)
	}()

	if _, err := c1.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	buf := make([]byte, 4)
	c1.SetReadDeadline(time.Now().Add(2 * time.Second))
	n, err := c1.Read(buf)
	if err != nil {
		t.Fatalf("c1.Read: %v", err)
	}
	if string(buf[:n]) != "pong" {
		t.Fatalf("c1 received %q, want %q", buf[:n], "pong")
	}
}
