package tsbridge

import (
	"context"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"time"

	"tailscale.com/tsnet"
)

// defaultRemoteControlTailnetPort documents the tailnet (Tailscale-IP)
// port used by the remote-control listener. Callers pass an explicit port;
// this constant records the Kotlin-side default (Kotlin's remote-control
// server listens on 127.0.0.1:8477).
const defaultRemoteControlTailnetPort = 8477

// remoteControlWhoisFunc resolves the tailnet tags of a remote peer.
// It is the injectable seam used to test the tag ACL without a tsnet
// server.
type remoteControlWhoisFunc func(ctx context.Context, remoteAddr string) ([]string, error)

// remoteControlWhoisFor builds the whois func from a tsnet server. It is a
// package-level var so tests can inject a fake without a tsnet server.
// Production implementation: srv.LocalClient().WhoIs (tailscale v1.106.3:
// (*local.Client).WhoIs(ctx, remoteAddr) (*apitype.WhoIsResponse, error)),
// tags taken from whois.Node.Tags ([]string, stored as "tag:<value>").
var remoteControlWhoisFor = func(srv *tsnet.Server) remoteControlWhoisFunc {
	return func(ctx context.Context, remoteAddr string) ([]string, error) {
		if srv == nil {
			return nil, fmt.Errorf("remote-control whois: no tsnet server")
		}
		lc, err := srv.LocalClient()
		if err != nil {
			return nil, err
		}
		who, err := lc.WhoIs(ctx, remoteAddr)
		if err != nil {
			return nil, err
		}
		if who == nil || who.Node == nil {
			return nil, fmt.Errorf("remote-control whois: no node for %s", remoteAddr)
		}
		return who.Node.Tags, nil
	}
}

var (
	rcListener            net.Listener
	rcListenerPort        int
	rcListenerLocalPort   int
	rcListenerRequiredTag string
	rcListenerCancel      context.CancelFunc
)

// EnsureRemoteControlRelay opens (or reuses) a tailnet listener that accepts
// connections from tailnet peers and forwards them to the local
// remote-control server at 127.0.0.1:localPort.
//
// The tailnet listener is created via tsnet.Server.Listen, so it binds
// ONLY the node's Tailscale IPs (never LAN/Wi-Fi/0.0.0.0). This is the
// inverse of the outbound relays in sip_relay.go, which dial out and bind
// loopback listeners.
//
// requiredTag optionally requires the tailnet peer to carry that tag
// (tailcfg stores tags as "tag:<value>"; the bare value also matches).
// Ed25519 auth for the tailnet leg is still enforced by the Kotlin side.
// Returns the tailnet port, or -1 if validation, server state, or the
// listen failed.
func EnsureRemoteControlRelay(localPort int, tailnetPort int, requiredTag string) int {
	requiredTag = strings.TrimSpace(requiredTag)
	if localPort < 1 || localPort > 65535 || tailnetPort < 1024 || tailnetPort > 65535 {
		emitLog(fmt.Sprintf("remote-control relay invalid ports: localPort=%d tailnetPort=%d", localPort, tailnetPort))
		return -1
	}

	mu.Lock()
	if rcListener != nil && rcListenerPort == tailnetPort && rcListenerLocalPort == localPort && rcListenerRequiredTag == requiredTag {
		mu.Unlock()
		return tailnetPort
	}
	if rcListener != nil {
		// Different params: replace the existing listener.
		stopRemoteControlRelayLocked()
	}
	srv := server
	state := curState
	mu.Unlock()

	if srv == nil || state != "RUNNING" {
		emitLog("remote-control relay requires a running Tailscale server")
		return -1
	}

	ln, err := srv.Listen("tcp", fmt.Sprintf(":%d", tailnetPort))
	if err != nil {
		emitLog("remote-control tailnet listen failed: " + err.Error())
		return -1
	}

	ctx, cancel := context.WithCancel(context.Background())
	mu.Lock()
	rcListener = ln
	rcListenerPort = tailnetPort
	rcListenerLocalPort = localPort
	rcListenerRequiredTag = requiredTag
	rcListenerCancel = cancel
	mu.Unlock()

	go acceptLoop(ctx, ln, localPort, requiredTag, srv)
	emitLog(fmt.Sprintf("remote-control tailnet listener ready: tsnet:%d -> 127.0.0.1:%d tagRequired=%v", tailnetPort, localPort, requiredTag != ""))
	return tailnetPort
}

// StopRemoteControlRelay stops the tailnet remote-control listener, if any.
// It is idempotent.
func StopRemoteControlRelay() {
	mu.Lock()
	stopRemoteControlRelayLocked()
	mu.Unlock()
}

// stopRemoteControlRelayLocked closes the tailnet listener and cancels its
// context. The caller must hold mu.
func stopRemoteControlRelayLocked() {
	if rcListener != nil {
		_ = rcListener.Close()
		rcListener = nil
	}
	rcListenerPort = 0
	rcListenerLocalPort = 0
	rcListenerRequiredTag = ""
	if rcListenerCancel != nil {
		rcListenerCancel()
		rcListenerCancel = nil
	}
}

// acceptLoop accepts tailnet connections and hands each one to
// handleRemoteControlConn on its own goroutine.
func acceptLoop(ctx context.Context, ln net.Listener, localPort int, requiredTag string, srv *tsnet.Server) {
	for {
		conn, err := ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			emitLog("remote-control tailnet listener accept error: " + err.Error())
			return
		}
		go handleRemoteControlConn(ctx, conn, localPort, requiredTag, srv)
	}
}

// handleRemoteControlConn proxies a tailnet (remote-control) connection to
// the local remote-control server at 127.0.0.1:localPort. When requiredTag
// is non-empty, the tailnet peer must carry that tag (fail closed: a whois
// error or a missing tag rejects the connection before any local dial).
func handleRemoteControlConn(ctx context.Context, conn net.Conn, localPort int, requiredTag string, srv *tsnet.Server) {
	defer func() { _ = recover() }()
	defer conn.Close()

	peerIP := remoteControlPeerIP(conn.RemoteAddr())

	if requiredTag != "" {
		// The whois is injectable (tests inject a fake via
		// remoteControlWhoisFor) so the tag check can be exercised
		// without a tsnet server. Record lookup failure separately
		// from a tag mismatch so reject logs stay precise.
		var lookupErr error
		baseWhois := remoteControlWhoisFor(srv)
		whois := func(ctx context.Context, remoteAddr string) ([]string, error) {
			tags, err := baseWhois(ctx, remoteAddr)
			if err != nil {
				lookupErr = err
			}
			return tags, err
		}
		if !remoteControlPeerAllowed(ctx, srv, peerIP, requiredTag, whois) {
			if lookupErr != nil {
				emitLog("remote-control reject: whois unavailable")
			} else {
				emitLog("remote-control reject: tailnet tag ACL not satisfied")
			}
			return
		}
	}

	localConn, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", localPort), 5*time.Second)
	if err != nil {
		emitLog("remote-control dial to local server failed: " + err.Error())
		return
	}
	defer localConn.Close()

	proxyRemoteControlConns(conn, localConn)
}

// remoteControlPeerAllowed reports whether the remote peer may use the
// local remote-control server, applying the optional tailnet tag ACL.
// When requiredTag is empty it returns true without consulting whois.
// If whois is nil, it is built from srv (srv must not be nil in that case).
func remoteControlPeerAllowed(ctx context.Context, srv *tsnet.Server, remoteAddr string, requiredTag string, whois remoteControlWhoisFunc) bool {
	if requiredTag == "" {
		return true
	}
	if whois == nil {
		if srv == nil {
			return false
		}
		whois = remoteControlWhoisFor(srv)
	}
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	tags, err := whois(ctx, remoteAddr)
	if err != nil || tags == nil {
		return false
	}
	return peerHasRequiredTag(tags, requiredTag)
}

// peerHasRequiredTag reports whether any of tags contains required.
// Values are compared after TrimSpace. tailcfg stores tag values with the
// "tag:" prefix (e.g. "tag:prod"); required may be given either way.
func peerHasRequiredTag(tags []string, required string) bool {
	required = strings.TrimSpace(required)
	if required == "" {
		return true
	}
	want := required
	if strings.HasPrefix(want, "tag:") {
		want = strings.TrimPrefix(want, "tag:")
	}
	for _, t := range tags {
		t = strings.TrimSpace(t)
		if t == "" {
			continue
		}
		got := t
		if strings.HasPrefix(got, "tag:") {
			got = strings.TrimPrefix(got, "tag:")
		}
		if got == want {
			return true
		}
	}
	return false
}

// proxyRemoteControlConns pumps bytes in both directions between a and b.
// When either direction finishes, both conns are closed (sync.Once) so the
// other copy cannot hang on a dead peer.
func proxyRemoteControlConns(a, b net.Conn) {
	var once sync.Once
	closeBoth := func() {
		once.Do(func() {
			_ = a.Close()
			_ = b.Close()
		})
	}
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		defer func() { _ = recover() }()
		_, _ = io.Copy(a, b)
		closeBoth()
	}()
	go func() {
		defer wg.Done()
		defer func() { _ = recover() }()
		_, _ = io.Copy(b, a)
		closeBoth()
	}()
	wg.Wait()
}

// remoteControlPeerIP extracts the IP from a net.Addr, stripping any port
// and zone suffix.
func remoteControlPeerIP(addr net.Addr) string {
	if addr == nil {
		return ""
	}
	if tcp, ok := addr.(*net.TCPAddr); ok && tcp.IP != nil {
		return tcp.IP.String()
	}
	host, _, err := net.SplitHostPort(addr.String())
	if err != nil {
		return addr.String()
	}
	return stripAddrZone(host)
}
