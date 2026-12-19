package org.evensteven.feature;

/** Optional embedded networking. No dependency on the Android or Go runtime. */
public interface TailnetBridge {
    interface Listener {
        void onStateChanged(String state, String ip, String loginUrl, String detail);
        void onLog(String line);
    }

    interface RelayEventListener {
        void onRelayRebound(String key);
        void onRelayMediaFailed(String key, String reason);
    }

    void start(String stateDirectory, String hostname, String authKey, String controlUrl,
               Listener listener);
    void updateInterfaces(String json);
    /**
     * Opens/reuses a loopback SIP relay. For TLS transport the bridge
     * terminates TLS at the loopback leg and re-encrypts to the remote
     * with verified TLS (#377); caCertPath is an optional PEM CA bundle
     * for that verification (empty = system roots, never insecure).
     */
    long ensureSipRelay(String host, long port, String transport, String caCertPath);
    /**
     * Opens/reuses the #489 remote-control tailnet listener: tsnet-only
     * TCP listener on {@code tailnetPort} proxying each accepted
     * connection to 127.0.0.1:{@code localPort} (the Kotlin loopback
     * transport, which enforces Ed25519). When {@code requiredTag} is
     * non-empty, peers whose WhoIs tags lack it are refused in the
     * bridge (fail-closed). Returns tailnetPort, or -1 when the tailnet
     * is not RUNNING / the listen fails.
     */
    long ensureRemoteControlRelay(long localPort, long tailnetPort, String requiredTag);
    void stopRemoteControlRelay();
    /**
     * Opens/reuses a loopback SIP relay whose remote leg dials
     * host:port through an authenticated SOCKS5 proxy and then verified
     * TLS (#52 Slice A: SOCKS5+TURN is our network plugin below both
     * engines; the engine consumes only the plaintext loopback leg).
     * caCertPath as above. Returns the loopback port (> 0) or -1 on any
     * failure (fail-closed). The proxy password must never be logged.
     */
    default long ensureSocksSipRelay(String proxyHost, long proxyPort, String proxyUser,
                                     String proxyPass, boolean proxyTls,
                                     String host, long port, String caCertPath) {
        return -1L;
    }
    /**
     * Returns the relay auth token for a tailnet SIP relay and arms its
     * first-frame gate (#491); empty when no such relay exists. The
     * token is a credential: never log it.
     */
    default String sipRelayToken(String host, long port, String transport) { return ""; }
    /** Same as {@link #sipRelayToken} for a SOCKS SIP relay (#491). */
    default String socksRelayToken(String proxyHost, long proxyPort, String proxyUser,
                                   boolean proxyTls, String host, long port) { return ""; }
    /** Same as {@link #sipRelayToken} for a SOCKS+TURN relay (#491). */
    default String socksTurnRelayToken(String proxyHost, long proxyPort, String proxyUser,
                                       boolean proxyTls,
                                       String host, long port,
                                       String turnHost, long turnPort, String turnTransport) { return ""; }
    /**
     * Opens/reuses a loopback SIP+TURN relay whose signaling leg dials
     * host:port through an authenticated SOCKS5 proxy (optionally wrapped
     * in verified TLS when proxyTls is true) and verified SIP TLS, while
     * rewriting SDP and relaying RTP/RTCP through the configured TURN server.
     * Returns the loopback port (> 0) or -1 on any failure (fail-closed).
     * Passwords must never be logged.
     */
    default long ensureSocksTurnSipRelay(
        String proxyHost, long proxyPort, String proxyUser, String proxyPass, boolean proxyTls,
        String host, long port,
        String turnHost, long turnPort, String turnUser, String turnPass, String turnRealm,
        String turnTransport, String caCertPath
    ) {
        return -1L;
    }
    default void rebindSocksTurnRelays() {}
    default void setRelayEventListener(RelayEventListener listener) {}
    default String turnRelayStats() { return "{}"; }
    void rebindRelays();
    void stop();
    void logout();
}
