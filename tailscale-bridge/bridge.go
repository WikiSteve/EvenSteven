package tsbridge

import (
	"context"
	"crypto/sha256"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

// StatusCallback is implemented on the Android/Kotlin side to receive live Tailscale state updates.
type StatusCallback interface {
	OnStateChanged(state string, ip string, loginURL string, detail string)
	OnLog(line string)
}

// RelayEventCallback receives SOCKS+TURN plugin lifecycle events so the app layer
// can trigger re-INVITE after network handoff or terminate calls fail-closed on
// TURN allocation/refresh loss.
type RelayEventCallback interface {
	OnRelayRebound(key string)
	OnRelayMediaFailed(key string, reason string)
}

type androidIfaceDTO struct {
	Name      string   `json:"name"`
	Index     int      `json:"index"`
	MTU       int      `json:"mtu"`
	Up        bool     `json:"up"`
	Loopback  bool     `json:"loopback"`
	IsDefault bool     `json:"isDefault"`
	Addrs     []string `json:"addrs"`
}

var (
	mu                 sync.Mutex
	ifaceMu            sync.RWMutex
	cachedIfacesJSON   string
	registerNetmonOnce sync.Once

	server       *tsnet.Server
	runCancel    context.CancelFunc
	runGen       uint64
	callback     StatusCallback
	relayEventCb RelayEventCallback
	curState     = "STOPPED"
	curIP        = ""
	curLoginURL  = ""
	curDetail    = ""
	relays       = make(map[string]*sipRelayInstance)
)

// UpdateInterfaces caches the current Android network interfaces JSON pushed from ConnectivityManager
// and injects a netmon link-change event when interfaces change so MagicSock/DERP rebind cleanly.
// Keeping this pushed from Android avoids any Go->Java JNI re-entry from background netmon goroutines.
func UpdateInterfaces(jsonStr string) {
	trimmed := strings.TrimSpace(jsonStr)
	ifaceMu.Lock()
	changed := trimmed != cachedIfacesJSON
	cachedIfacesJSON = trimmed
	ifaceMu.Unlock()

	if changed {
		NotifyNetworkChanged()
	}
}

// NotifyNetworkChanged tells tsnet's internal netmon.Monitor to re-poll interfaces and rebind
// WireGuard/DERP sockets (critical on Android where SELinux blocks netlink route notifications).
func NotifyNetworkChanged() {
	mu.Lock()
	srv := server
	mu.Unlock()
	if srv == nil {
		return
	}
	if sys := srv.Sys(); sys != nil {
		if nm, ok := sys.NetMon.GetOK(); ok && nm != nil {
			nm.InjectEvent()
		}
	}
}

func registerAndroidInterfaceGetter() {
	registerNetmonOnce.Do(func() {
		netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
			ifaceMu.RLock()
			raw := cachedIfacesJSON
			ifaceMu.RUnlock()

			var dtos []androidIfaceDTO
			if raw != "" {
				_ = json.Unmarshal([]byte(raw), &dtos)
			}

			out := make([]netmon.Interface, 0, len(dtos)+1)
			for i, d := range dtos {
				name := strings.TrimSpace(d.Name)
				if name == "" {
					continue
				}
				idx := d.Index
				if idx <= 0 {
					idx = i + 1
				}
				mtu := d.MTU
				if mtu <= 0 {
					mtu = 1500
				}
				flags := net.FlagMulticast | net.FlagBroadcast
				if d.Up {
					flags |= net.FlagUp | net.FlagRunning
				}
				if d.Loopback {
					flags |= net.FlagLoopback
				}
				// IMPORTANT: Always allocate a non-nil slice so netmon.Interface.Addrs()
				// NEVER falls back to net.Interface.Addrs() (which fails with netlinkrib on Android 11+).
				addrs := make([]net.Addr, 0, len(d.Addrs))
				for _, cidr := range d.Addrs {
					trimmed := strings.TrimSpace(cidr)
					if trimmed == "" {
						continue
					}
					ip, ipNet, err := net.ParseCIDR(trimmed)
					if err != nil {
						if parsed := net.ParseIP(trimmed); parsed != nil {
							bits := 32
							if parsed.To4() == nil {
								bits = 128
							}
							addrs = append(addrs, &net.IPNet{IP: parsed, Mask: net.CIDRMask(bits, bits)})
						}
						continue
					}
					addrs = append(addrs, &net.IPNet{IP: ip, Mask: ipNet.Mask})
				}
				if d.IsDefault {
					setAndroidDefaultRouteInterface(name)
				}
				out = append(out, netmon.Interface{
					Interface: &net.Interface{
						Index: idx,
						MTU:   mtu,
						Name:  name,
						Flags: flags,
					},
					AltAddrs: addrs,
				})
			}

			// Always ensure loopback exists so netmon never sees an empty table
			hasLoopback := false
			for _, iface := range out {
				if iface.IsLoopback() {
					hasLoopback = true
					break
				}
			}
			if !hasLoopback {
				out = append(out, netmon.Interface{
					Interface: &net.Interface{
						Index: len(out) + 1,
						MTU:   65536,
						Name:  "lo",
						Flags: net.FlagUp | net.FlagLoopback | net.FlagRunning,
					},
					AltAddrs: []net.Addr{
						&net.IPNet{IP: net.IPv4(127, 0, 0, 1), Mask: net.CIDRMask(8, 32)},
					},
				})
			}

			return out, nil
		})
	})
}

// Start boots an embedded userspace Tailscale node (tsnet) without touching Android's VpnService.
// authKey and controlURL are optional (leave controlURL empty for official Tailscale, or pass Headscale URL).
func Start(stateDir, hostname, authKey, controlURL string, cb StatusCallback) error {
	registerAndroidInterfaceGetter()

	mu.Lock()
	if server != nil {
		callback = cb
		mu.Unlock()
		emitState()
		return nil
	}
	runGen++
	myGen := runGen
	callback = cb
	curState = "STARTING"
	curIP = ""
	curLoginURL = ""
	curDetail = ""

	h := strings.TrimSpace(hostname)
	if h == "" {
		h = "evensteven"
	}

	srv := &tsnet.Server{
		Hostname:   h,
		Dir:        stateDir,
		AuthKey:    strings.TrimSpace(authKey),
		ControlURL: strings.TrimSpace(controlURL),
		Logf: func(format string, args ...any) {
			// Silence verbose internal tsnet logs
		},
		UserLogf: func(format string, args ...any) {
			// Silence stdout prints on Android
		},
	}

	ctx, cancel := context.WithCancel(context.Background())
	server = srv
	runCancel = cancel
	mu.Unlock()

	emitState()
	emitLog("Starting embedded userspace Tailscale (tsnet)...")

	go runServerLoop(ctx, srv, myGen)
	return nil
}

func runServerLoop(ctx context.Context, srv *tsnet.Server, myGen uint64) {
	defer func() {
		if r := recover(); r != nil {
			failServer(srv, myGen, fmt.Sprintf("internal panic: %v", r))
		}
	}()

	if err := srv.Start(); err != nil {
		failServer(srv, myGen, err.Error())
		return
	}

	lc, err := srv.LocalClient()
	if err != nil {
		failServer(srv, myGen, err.Error())
		return
	}

	// Watch Tailscale IPN bus for interactive BrowseToURL login & Running IPv4 state.
	// Retry transient WatchIPNBus disconnects (e.g. Doze suspend / local pipe hiccup) instead of
	// tearing down the whole tsnet.Server on the first error.
	const maxConsecutiveWatchErrors = 5
	consecutiveErrors := 0
	backoff := time.Second

	for {
		if ctx.Err() != nil || !isCurrentGen(myGen) {
			return
		}

		watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
		if err != nil {
			if ctx.Err() != nil || !isCurrentGen(myGen) {
				return
			}
			consecutiveErrors++
			emitLog(fmt.Sprintf("WatchIPNBus error (%d/%d): %v", consecutiveErrors, maxConsecutiveWatchErrors, err))
			if consecutiveErrors >= maxConsecutiveWatchErrors {
				failServer(srv, myGen, err.Error())
				return
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(backoff):
			}
			if backoff < 15*time.Second {
				backoff *= 2
			}
			continue
		}

		watchErr := func() error {
			defer watcher.Close()
			for {
				n, err := watcher.Next()
				if err != nil {
					return err
				}
				if !isCurrentGen(myGen) {
					return context.Canceled
				}
				consecutiveErrors = 0
				backoff = time.Second

				if n.BrowseToURL != nil && *n.BrowseToURL != "" {
					url := *n.BrowseToURL
					setStateIfGen(myGen, "NEEDS_LOGIN", "", url, "Sign in to Tailscale in browser")
					emitLog("Tailscale login required")
				}

				if n.State != nil {
					switch *n.State {
					case ipn.NeedsLogin:
						mu.Lock()
						loginURL := curLoginURL
						mu.Unlock()
						if loginURL == "" {
							if st, err := lc.Status(ctx); err == nil && st != nil && st.AuthURL != "" {
								loginURL = st.AuthURL
							}
						}
						setStateIfGen(myGen, "NEEDS_LOGIN", "", loginURL, "Sign in required")
					case ipn.Starting:
						setStateIfGen(myGen, "STARTING", "", "", "Connecting to Tailnet...")
					case ipn.Running:
						ip := fetchTailscaleIPv4(ctx, srv)
						setStateIfGen(myGen, "RUNNING", ip, "", "Connected (userspace, no VPN slot)")
						emitLog("Tailscale userspace connected: " + ip)
					case ipn.Stopped:
						setStateIfGen(myGen, "STOPPED", "", "", "")
					}
				}
			}
		}()

		if watchErr != nil {
			if ctx.Err() != nil || !isCurrentGen(myGen) {
				return
			}
			consecutiveErrors++
			emitLog(fmt.Sprintf("IPN bus stream interrupted (%d/%d): %v", consecutiveErrors, maxConsecutiveWatchErrors, watchErr))
			if consecutiveErrors >= maxConsecutiveWatchErrors {
				failServer(srv, myGen, watchErr.Error())
				return
			}
			select {
			case <-ctx.Done():
				return
			case <-time.After(backoff):
			}
			if backoff < 15*time.Second {
				backoff *= 2
			}
		}
	}
}

func isCurrentGen(gen uint64) bool {
	mu.Lock()
	defer mu.Unlock()
	return runGen == gen
}

func failServer(srv *tsnet.Server, myGen uint64, errMsg string) {
	mu.Lock()
	if runGen != myGen {
		mu.Unlock()
		return
	}
	if server == srv {
		server = nil
		if runCancel != nil {
			runCancel()
			runCancel = nil
		}
	}
	for k, r := range relays {
		r.close()
		delete(relays, k)
	}
	stopRemoteControlRelayLocked()
	curState = "ERROR"
	curIP = ""
	curLoginURL = ""
	curDetail = errMsg
	cb := callback
	mu.Unlock()

	_ = srv.Close()
	if cb != nil {
		cb.OnStateChanged("ERROR", "", "", errMsg)
		cb.OnLog("tsnet error: " + errMsg)
	}
}

func fetchTailscaleIPv4(ctx context.Context, srv *tsnet.Server) string {
	lc, err := srv.LocalClient()
	if err != nil {
		return ""
	}
	st, err := lc.Status(ctx)
	if err != nil || st == nil {
		return ""
	}
	for _, addr := range st.TailscaleIPs {
		if addr.Is4() {
			return addr.String()
		}
	}
	return ""
}

// Stop shuts down the embedded tsnet node and its tailnet relays.
// SOCKS5+TURN relays are preserved (independent of tsnet); use
// StopAllRelays for a full teardown including TURN relays.
func Stop() {
	mu.Lock()
	runGen++
	cancel := runCancel
	srv := server
	runCancel = nil
	server = nil
	for k, r := range relays {
		// SOCKS5+TURN relays are independent of the tsnet node
		// (#501 review): stopping/logging out the embedded tailnet
		// must not destroy active TURN calls. They close only via
		// StopAllRelays (explicit full teardown) or relay resume.
		if r.transport == "SOCKS5TURN" {
			continue
		}
		r.close()
		delete(relays, k)
	}
	stopRemoteControlRelayLocked()
	curState = "STOPPED"
	curIP = ""
	curLoginURL = ""
	curDetail = ""
	mu.Unlock()

	if cancel != nil {
		cancel()
	}
	if srv != nil {
		_ = srv.Close()
	}
	emitState()
	emitLog("Embedded Tailscale stopped")
}

// Logout logs out the current Tailscale node and stops tsnet.
func Logout() {
	mu.Lock()
	srv := server
	mu.Unlock()

	if srv != nil {
		if lc, err := srv.LocalClient(); err == nil {
			_ = lc.Logout(context.Background())
		}
	}
	Stop()
}

// EnsureSipRelay opens (or reuses) a local loopback SIP+RTP relay on 127.0.0.1:<port>
// forwarding traffic to remoteHost:remotePort inside the embedded Tailnet.
// Returns the local port (> 0), or -1 if Tailscale is not running or relay creation fails.
//
// For TLS transport the bridge terminates TLS: liblinphone speaks plaintext
// to the loopback leg and the bridge dials the remote with verified TLS
// (issue #377). caCertPath, when non-empty, is a PEM CA bundle used as the
// root pool for that leg (e.g. the staged lab CA); an unreadable or
// unparsable file fails relay creation closed — never insecure fallback.
// Empty means system roots.
func EnsureSipRelay(remoteHost string, remotePort int, transport string, caCertPath string) int {
	mu.Lock()
	srv := server
	state := curState
	mu.Unlock()

	if srv == nil || (state != "RUNNING" && state != "STARTING") {
		return -1
	}

	t := strings.ToUpper(strings.TrimSpace(transport))
	if t != "TCP" && t != "TLS" {
		t = "UDP"
	}
	key := fmt.Sprintf("%s:%d:%s", strings.ToLower(strings.TrimSpace(remoteHost)), remotePort, t)

	mu.Lock()
	if existing, ok := relays[key]; ok {
		port := existing.localPort
		mu.Unlock()
		return port
	}
	mu.Unlock()

	if state != "RUNNING" {
		return -1
	}

	tlsRootCAs, err := loadSipRelayCAPool(caCertPath, t == "TLS", key)
	if err != nil {
		return -1
	}

	inst, err := startSipRelay(context.Background(), srv, GetTailscaleIP, strings.TrimSpace(remoteHost), remotePort, t, tlsRootCAs)
	if err != nil {
		emitLog("SIP relay error for " + key + ": " + err.Error())
		return -1
	}

	mu.Lock()
	if server == nil {
		mu.Unlock()
		inst.close()
		return -1
	}
	relays[key] = inst
	port := inst.localPort
	mu.Unlock()

	emitLog(fmt.Sprintf("Tailnet SIP relay ready: 127.0.0.1:%d -> %s (%s)", port, remoteHost, t))
	return port
}

// SipRelayToken returns the auth token for a tailnet SIP relay and
// arms its first-frame gate (issue #491). Empty when no such relay
// exists. The token is a credential: callers must not log it.
func SipRelayToken(remoteHost string, remotePort int, transport string) string {
	t := strings.ToUpper(strings.TrimSpace(transport))
	if t != "TCP" && t != "TLS" {
		t = "UDP"
	}
	key := fmt.Sprintf("%s:%d:%s", strings.ToLower(strings.TrimSpace(remoteHost)), remotePort, t)
	mu.Lock()
	inst, ok := relays[key]
	mu.Unlock()
	if !ok {
		return ""
	}
	return inst.relayToken()
}

// SocksRelayToken returns the auth token for a SOCKS SIP relay and
// arms its first-frame gate (issue #491). Empty when no such relay
// exists. The token is a credential: callers must not log it.
func SocksRelayToken(proxyHost string, proxyPort int, proxyUser string, proxyTls bool, remoteHost string, remotePort int) string {
	key := fmt.Sprintf("socks:%s:%d:%s->%s:%d", strings.TrimSpace(proxyHost), proxyPort, proxyUser, strings.TrimSpace(remoteHost), remotePort)
	if proxyTls {
		// Mirror EnsureSocksRelay: TLS-wrapped legs are distinct relays.
		key += "+tls"
	}
	mu.Lock()
	inst, ok := relays[key]
	mu.Unlock()
	if !ok {
		return ""
	}
	return inst.relayToken()
}

// SocksTurnRelayToken returns the auth token for a SOCKS+TURN relay and
// arms its first-frame gate (issue #491). Empty when no such relay
// exists. The token is a credential: callers must not log it.
func SocksTurnRelayToken(proxyHost string, proxyPort int, proxyUser string, proxyTls bool, remoteHost string, remotePort int, turnHost string, turnPort int, turnTransport string) string {
	tt, ok := normalizeTurnTransport(turnTransport)
	if !ok {
		return ""
	}
	userTag := "anon"
	if proxyUser != "" {
		uh := sha256.Sum256([]byte(proxyUser))
		userTag = hex.EncodeToString(uh[:4])
	}
	key := fmt.Sprintf("socksturn:%s:%d:%t:%s->%s:%d/turn:%s:%d:%s",
		strings.TrimSpace(proxyHost), proxyPort, proxyTls, userTag, strings.TrimSpace(remoteHost), remotePort, strings.TrimSpace(turnHost), turnPort, tt)
	mu.Lock()
	inst, ok := relays[key]
	mu.Unlock()
	if !ok {
		return ""
	}
	return inst.relayToken()
}

// loadSipRelayCAPool builds the root pool for a TLS relay leg from an
// optional PEM CA bundle layered on top of the platform system roots so
// staging sip-lab-ca.pem never breaks verification of public TLS servers
// (voip.ms, Cloudflare/Metered TURN, Let's Encrypt). Empty path (or
// non-TLS transport) yields nil (system roots). Unreadable/unparsable
// files fail closed with a log and a non-nil error — never insecure fallback.
func loadSipRelayCAPool(caCertPath string, tlsTransport bool, key string) (*x509.CertPool, error) {
	if !tlsTransport || strings.TrimSpace(caCertPath) == "" {
		return nil, nil
	}
	pem, err := os.ReadFile(strings.TrimSpace(caCertPath))
	if err != nil {
		emitLog("SIP relay CA file unreadable for " + key + ": " + err.Error())
		return nil, err
	}
	pool, err := x509.SystemCertPool()
	if err != nil || pool == nil {
		pool = x509.NewCertPool()
	}
	if !pool.AppendCertsFromPEM(pem) {
		emitLog("SIP relay CA file contains no certificates for " + key)
		return nil, fmt.Errorf("CA file contains no certificates")
	}
	return pool, nil
}

// SetRelayEventCallback installs the callback notified when a SOCKS+TURN relay
// rebinds after a network change or fails mid-call. Passing nil clears it.
func SetRelayEventCallback(cb RelayEventCallback) {
	mu.Lock()
	relayEventCb = cb
	mu.Unlock()
}

func emitRelayRebound(key string) {
	mu.Lock()
	cb := relayEventCb
	mu.Unlock()
	if cb != nil {
		cb.OnRelayRebound(key)
	}
}

func emitRelayMediaFailed(key, reason string) {
	mu.Lock()
	cb := relayEventCb
	mu.Unlock()
	if cb != nil {
		cb.OnRelayMediaFailed(key, reason)
	}
}

// EnsureSocksRelay opens (or reuses) a loopback SIP relay whose remote
// leg dials remoteHost:remotePort through an authenticated SOCKS5 proxy
// and then verified TLS (issue #52 Slice A; owner decision: SOCKS5+TURN
// is our network plugin below both engines). The engine talks plaintext
// to the loopback leg; framed SIP then flows with no SDP/media rewrite
// in this mode (media relaying arrives with the TURN slice). Returns
// the local port (> 0), or -1 on any failure (fail-closed: callers must
// refuse registration rather than fall back to direct). The proxy
// password is never logged.
func EnsureSocksRelay(proxyHost string, proxyPort int, proxyUser string, proxyPass string, proxyTls bool, remoteHost string, remotePort int, caCertPath string) int {
	proxyHost = strings.TrimSpace(proxyHost)
	remoteHost = strings.TrimSpace(remoteHost)
	if proxyHost == "" || remoteHost == "" || proxyPort < 1 || proxyPort > 65535 || remotePort < 1 || remotePort > 65535 {
		return -1
	}
	// Username is part of the key (never the password): two accounts
	// sharing proxy+remote but with different credentials get distinct
	// relays, matching per-account profile binding (#52). A cred
	// fingerprint (hash only, never logged) additionally makes password
	// or CA rotation replace the relay instead of silently reusing the
	// old credentials.
	key := fmt.Sprintf("socks:%s:%d:%s->%s:%d", proxyHost, proxyPort, proxyUser, remoteHost, remotePort)
	if proxyTls {
		// TLS-wrapped and plaintext SOCKS legs to the same proxy are
		// distinct relays (different dial behavior + creds exposure).
		key += "+tls"
	}
	sum := sha256.Sum256([]byte(proxyUser + "\x00" + proxyPass + "\x00" + strings.TrimSpace(caCertPath) + "\x00" + strconv.FormatBool(proxyTls)))
	credHash := hex.EncodeToString(sum[:8])

	// CA pool load may emitLog (takes mu), so it runs before locking.
	tlsRootCAs, err := loadSipRelayCAPool(caCertPath, true, key)
	if err != nil {
		return -1
	}

	// Creation is serialized under mu: concurrent callers for the same
	// key get the one relay (no untracked duplicate listeners), and a
	// concurrent StopAllRelays either runs entirely before creation
	// or closes the inserted relay.
	mu.Lock()
	if existing, ok := relays[key]; ok {
		if existing.socksCredHash == credHash {
			port := existing.localPort
			mu.Unlock()
			return port
		}
		existing.close()
		delete(relays, key)
	}

	ctx, cancel := context.WithCancel(context.Background())
	inst := &sipRelayInstance{
		key:            key,
		transport:      "SOCKS5TLS",
		remoteHost:     remoteHost,
		remotePort:     remotePort,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     tlsRootCAs,
		socksMode:      true,
		socksProxyHost: proxyHost,
		socksProxy:     net.JoinHostPort(proxyHost, fmt.Sprintf("%d", proxyPort)),
		socksUser:      proxyUser,
		socksPassword:  proxyPass,
		socksCredHash:  credHash,
		socksProxyTls:  proxyTls,
		authToken:      newRelayToken(),
	}
	if err := inst.startSocksTunnel(ctx); err != nil {
		cancel()
		mu.Unlock()
		emitLog("SOCKS SIP relay error for " + key + ": " + err.Error())
		return -1
	}
	go inst.cleanupLoop(ctx)
	relays[key] = inst
	port := inst.localPort
	mu.Unlock()

	emitLog(fmt.Sprintf("SOCKS SIP relay ready: 127.0.0.1:%d -> %s:%d via %s (auth=%t)", port, remoteHost, remotePort, inst.socksProxy, proxyUser != ""))
	return port
}

// EnsureSocksTurnRelay opens (or reuses) a loopback SIP+media relay whose
// signaling dials remoteHost:remotePort through SOCKS5 (optionally wrapped
// in verified TLS when proxyTls is true) plus verified SIP-over-TLS, and
// whose SDP/RTP/RTCP media is strictly relayed through an RFC 5766/8656
// TURN allocation (default TLS, or TCP/UDP). Returns the local loopback
// port (> 0) or -1 on any validation/setup error (fail-closed).
// Credentials are never logged.
func EnsureSocksTurnRelay(
	proxyHost string, proxyPort int, proxyUser string, proxyPass string, proxyTls bool,
	remoteHost string, remotePort int,
	turnHost string, turnPort int, turnUser string, turnPass string, turnRealm string,
	turnTransport string, caCertPath string,
) int {
	proxyHost = strings.TrimSpace(proxyHost)
	remoteHost = strings.TrimSpace(remoteHost)
	turnHost = strings.TrimSpace(turnHost)
	if proxyHost == "" || remoteHost == "" || turnHost == "" {
		return -1
	}
	if proxyPort < 1 || proxyPort > 65535 || remotePort < 1 || remotePort > 65535 || turnPort < 1 || turnPort > 65535 {
		return -1
	}
	tt, ok := normalizeTurnTransport(turnTransport)
	if !ok {
		return -1
	}

	userTag := "anon"
	if proxyUser != "" {
		uh := sha256.Sum256([]byte(proxyUser))
		userTag = hex.EncodeToString(uh[:4])
	}
	key := fmt.Sprintf("socksturn:%s:%d:%t:%s->%s:%d/turn:%s:%d:%s",
		proxyHost, proxyPort, proxyTls, userTag, remoteHost, remotePort, turnHost, turnPort, tt)
	sum := sha256.Sum256([]byte(
		proxyUser + "\x00" + proxyPass + "\x00" +
			fmt.Sprintf("%t", proxyTls) + "\x00" +
			turnHost + "\x00" + fmt.Sprintf("%d", turnPort) + "\x00" +
			turnUser + "\x00" + turnPass + "\x00" + turnRealm + "\x00" +
			tt + "\x00" + strings.TrimSpace(caCertPath),
	))
	credHash := hex.EncodeToString(sum[:8])

	tlsRootCAs, err := loadSipRelayCAPool(caCertPath, true, key)
	if err != nil {
		return -1
	}

	mu.Lock()
	if existing, ok := relays[key]; ok {
		if existing.socksCredHash == credHash {
			port := existing.localPort
			mu.Unlock()
			return port
		}
		existing.close()
		delete(relays, key)
	}

	ctx, cancel := context.WithCancel(context.Background())
	inst := &sipRelayInstance{
		key:            key,
		transport:      "SOCKS5TURN",
		remoteHost:     remoteHost,
		remotePort:     remotePort,
		ctx:            ctx,
		cancel:         cancel,
		tlsRootCAs:     tlsRootCAs,
		socksMode:      true,
		socksProxyTls:  proxyTls,
		socksProxyHost: proxyHost,
		socksProxy:     net.JoinHostPort(proxyHost, fmt.Sprintf("%d", proxyPort)),
		socksUser:      proxyUser,
		socksPassword:  proxyPass,
		socksCredHash:  credHash,
		authToken:      newRelayToken(),
		turnMode:       true,
		turnCfg: &turnConfig{
			host:      turnHost,
			port:      turnPort,
			user:      turnUser,
			pass:      turnPass,
			realm:     turnRealm,
			transport: tt,
			rootCAs:   tlsRootCAs,
		},
	}
	if err := inst.startSocksTunnel(ctx); err != nil {
		cancel()
		mu.Unlock()
		emitLog("SOCKS+TURN relay error for " + key + ": " + err.Error())
		return -1
	}
	go inst.cleanupLoop(ctx)
	relays[key] = inst
	port := inst.localPort
	mu.Unlock()

	emitLog(fmt.Sprintf("SOCKS+TURN relay ready: 127.0.0.1:%d -> %s:%d via %s (proxyTls=%t auth=%t turn=%s:%d/%s)",
		port, remoteHost, remotePort, inst.socksProxy, proxyTls, proxyUser != "", turnHost, turnPort, tt))
	return port
}

// RebindSocksTurnRelays tears down stale SOCKS/TURN sockets on network change,
// allocates fresh TURN allocations for active calls, and invokes
// RelayEventCallback.OnRelayRebound(key) so the app layer triggers re-INVITE.
func RebindSocksTurnRelays() {
	mu.Lock()
	list := make([]*sipRelayInstance, 0, len(relays))
	for _, r := range relays {
		if r.socksMode && r.turnMode {
			list = append(list, r)
		}
	}
	mu.Unlock()
	for _, r := range list {
		r.rebindSocksTurn()
	}
}

// StopAllRelays closes all active loopback SIP/RTP relays without stopping tsnet.
func StopAllRelays() {
	mu.Lock()
	for k, r := range relays {
		r.close()
		delete(relays, k)
	}
	mu.Unlock()
}

// RebindRelays forces a netmon link refresh and rebinds tailnet UDP sockets on all active relays
// without changing the local loopback ports used by liblinphone.
func RebindRelays() {
	NotifyNetworkChanged()
	mu.Lock()
	list := make([]*sipRelayInstance, 0, len(relays))
	for _, r := range relays {
		list = append(list, r)
	}
	mu.Unlock()
	for _, r := range list {
		if r.transport == "UDP" {
			r.rebindTailUdp()
		}
	}
}

func GetState() string {
	mu.Lock()
	defer mu.Unlock()
	return curState
}

func GetTailscaleIP() string {
	mu.Lock()
	defer mu.Unlock()
	return curIP
}

func GetLoginURL() string {
	mu.Lock()
	defer mu.Unlock()
	return curLoginURL
}

func setStateIfGen(myGen uint64, state, ip, loginURL, detail string) {
	mu.Lock()
	if runGen != myGen {
		mu.Unlock()
		return
	}
	curState = state
	if ip != "" || state != "RUNNING" {
		curIP = ip
	}
	if loginURL != "" || state != "NEEDS_LOGIN" {
		curLoginURL = loginURL
	}
	curDetail = detail
	cb := callback
	mu.Unlock()

	if cb != nil {
		cb.OnStateChanged(state, curIP, curLoginURL, detail)
	}
}

func emitState() {
	mu.Lock()
	state, ip, url, detail, cb := curState, curIP, curLoginURL, curDetail, callback
	mu.Unlock()
	if cb != nil {
		cb.OnStateChanged(state, ip, url, detail)
	}
}

func emitLog(line string) {
	mu.Lock()
	cb := callback
	mu.Unlock()
	if cb != nil {
		cb.OnLog(line)
	}
}
