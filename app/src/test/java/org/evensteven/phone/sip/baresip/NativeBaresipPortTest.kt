package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.SignalingProxyType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #43 host-JVM proof for [NativeBaresipPort]: lifecycle against a fake
 * bridge (standing in for a pinned libbaresip build), missing-library and
 * retry behaviour, capability reporting, pre-network rejection of
 * unsupported settings, and explicit errors for unimplemented operations.
 * This is NOT a native registrar proof; see FINDINGS.md.
 */
class NativeBaresipPortTest {

    private class FakeBridge(
        var mask: Int = NativeBaresipPort.CAP_TLS or NativeBaresipPort.CAP_SRTP or
            NativeBaresipPort.CAP_AUDIO,
        var revision: String? = "baresip-fake-revision-1",
        var initCode: Int = 0,
        var addCode: Int = 0,
        var registerCode: Int = 0,
        var removeCode: Int = 0,
        var throwLinkErrorOnInit: Boolean = false,
    ) : BaresipNativeBridge {
        var initCount = 0
        var addCount = 0
        var updateCount = 0
        var removeCount = 0
        var registerCount = 0
        var shutdownCount = 0
        val registered = mutableListOf<Pair<String, Boolean>>()
        var listener: ((BaresipNativePort.Event) -> Unit)? = null

        override fun nativeRevision(): String? = revision
        override fun nativeCapabilitiesMask(): Int = mask
        override fun nativeInitialize(userAgent: String, dataDir: String?): Int {
            initCount++
            if (throwLinkErrorOnInit) throw UnsatisfiedLinkError("no symbols")
            return initCode
        }
        override fun nativeAddAccount(account: BaresipNativePort.Account): Int {
            addCount++
            return addCode
        }
        override fun nativeUpdateAccount(account: BaresipNativePort.Account): Int {
            updateCount++
            return 0
        }
        override fun nativeRemoveAccount(accountId: String): Int {
            removeCount++
            return removeCode
        }
        override fun nativeRegister(accountId: String, refresh: Boolean, attemptId: Long): Int {
            registerCount++
            registered += accountId to refresh
            return registerCode
        }
        override fun nativeShutdown() {
            shutdownCount++
        }
        override fun attachEventListener(listener: (BaresipNativePort.Event) -> Unit) {
            this.listener = listener
        }
    }

    private fun account(
        transport: SipTransport = SipTransport.TLS,
        mediaEncryption: SipMediaEncryption = SipMediaEncryption.SRTP,
        mandatory: Boolean = true,
        requiresRelay: Boolean = false,
        proxyType: SignalingProxyType = SignalingProxyType.NONE,
        relayPolicy: MediaRelayPolicy = MediaRelayPolicy.OFF,
    ) = BaresipNativePort.Account(
        id = "acc-1",
        uri = "sip:alice@example.com",
        authUser = "alice",
        password = "secret",
        transport = transport,
        mediaEncryption = mediaEncryption,
        mediaEncryptionMandatory = mandatory,
        outboundProxy = null,
        registerExpirySec = 3600,
        keepAliveIntervalSec = 60,
        port = 5061,
        routeHostBare = "example.com",
        routePort = 5061,
        tlsServerName = "example.com",
        requiresRelay = requiresRelay,
        signalingProxyType = proxyType,
        mediaRelayPolicy = relayPolicy,
    )

    private fun loadedPort(bridge: FakeBridge, loader: (String) -> Unit = {}): NativeBaresipPort {
        val port = NativeBaresipPort(loader) { bridge }
        assertEquals(BaresipNativePort.Result.Ok(), port.initialize(BaresipNativePort.Config()))
        return port
    }

    // ---- missing library ----

    @Test
    fun missingLibraryFailsExplicitlyWithoutCrashingOrBridgeCalls() {
        val bridge = FakeBridge()
        val port = NativeBaresipPort({ throw UnsatisfiedLinkError("no libbaresip") }) { bridge }
        val result = port.initialize(BaresipNativePort.Config())
        assertEquals(
            BaresipNativePort.Result.Error(
                NativeBaresipPort.ERROR_LIBRARY_UNAVAILABLE,
                "baresip native library unavailable",
            ),
            result,
        )
        assertEquals(0, bridge.initCount)
        assertEquals(BaresipNativePort.Capabilities(), port.capabilities())
        assertNull(port.loadedNativeRevision())
        // Account ops before a successful init are explicit errors, never Ok.
        assertTrue(port.addAccount(account()) is BaresipNativePort.Result.Error)
        assertTrue(port.register("acc-1", false, 1) is BaresipNativePort.Result.Error)
        assertEquals(0, bridge.addCount)
        assertEquals(0, bridge.registerCount)
    }

    @Test
    fun repeatedStartupAfterFailedInitRetriesAndSucceeds() {
        val bridge = FakeBridge()
        var attempts = 0
        val port = NativeBaresipPort({
            attempts++
            if (attempts == 1) throw UnsatisfiedLinkError("not staged yet")
        }) { bridge }
        assertTrue(port.initialize(BaresipNativePort.Config()) is BaresipNativePort.Result.Error)
        assertEquals(BaresipNativePort.Result.Ok(), port.initialize(BaresipNativePort.Config()))
        assertEquals(2, attempts)
        assertEquals(1, bridge.initCount)
        assertEquals("baresip-fake-revision-1", port.loadedNativeRevision())
    }

    @Test
    fun missingNativeEntryPointsAreExplicitErrorNotCrash() {
        val bridge = FakeBridge(throwLinkErrorOnInit = true)
        val port = NativeBaresipPort({}) { bridge }
        assertEquals(
            NativeBaresipPort.ERROR_NATIVE_LINK_MISSING,
            (port.initialize(BaresipNativePort.Config()) as BaresipNativePort.Result.Error).code,
        )
    }

    // ---- lifecycle against the (fake) loaded build ----

    @Test
    fun accountLifecycleAddRegisterRefreshUpdateRemove() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertEquals(BaresipNativePort.Result.Ok(), port.addAccount(account()))
        assertEquals(BaresipNativePort.Result.Ok(), port.register("acc-1", false, 11))
        assertEquals(BaresipNativePort.Result.Ok(), port.register("acc-1", true, 12))
        assertEquals(BaresipNativePort.Result.Ok(), port.updateAccount(account()))
        assertEquals(BaresipNativePort.Result.Ok(), port.removeAccount("acc-1"))
        assertEquals(listOf("acc-1" to false, "acc-1" to true), bridge.registered)
        assertEquals(1, bridge.addCount)
        assertEquals(1, bridge.updateCount)
        assertEquals(1, bridge.removeCount)
        // After removal the account is unknown: explicit error, no bridge call.
        assertTrue(port.register("acc-1", false, 13) is BaresipNativePort.Result.Error)
        assertEquals(2, bridge.registerCount)
    }

    @Test
    fun deniedRegistrationSurfacesNativeCode() {
        val bridge = FakeBridge(registerCode = 403)
        val port = loadedPort(bridge)
        port.addAccount(account())
        assertEquals(
            BaresipNativePort.Result.Error(403, "register failed"),
            port.register("acc-1", false, 1),
        )
    }

    @Test
    fun nativeRegistrationEventForwardsThroughAttachedListener() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        val events = mutableListOf<BaresipNativePort.Event>()
        port.setEventListener { events += it }
        bridge.listener?.invoke(
            BaresipNativePort.Event.Registration("acc-1", 7, RegistrationState.REGISTERED),
        )
        assertEquals(1, events.size)
        assertEquals(7, (events.single() as BaresipNativePort.Event.Registration).attemptId)
    }

    @Test
    fun initializeIsIdempotentAndShutdownAllowsReinitialize() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertEquals(BaresipNativePort.Result.Ok(), port.initialize(BaresipNativePort.Config()))
        assertEquals(1, bridge.initCount)
        port.shutdown()
        assertEquals(1, bridge.shutdownCount)
        assertTrue(port.register("acc-1", false, 1) is BaresipNativePort.Result.Error)
        assertEquals(BaresipNativePort.Result.Ok(), port.initialize(BaresipNativePort.Config()))
        assertEquals(2, bridge.initCount)
    }

    // ---- capabilities from the loaded implementation ----

    @Test
    fun capabilitiesComeFromLoadedBridgeMask() {
        val bridge = FakeBridge(
            mask = NativeBaresipPort.CAP_TLS or NativeBaresipPort.CAP_SRTP,
        )
        val port = loadedPort(bridge)
        val caps = port.capabilities()
        assertTrue(caps.tls)
        assertTrue(caps.srtp)
        assertFalse(caps.video)
        assertFalse(caps.dtls)
        assertFalse(caps.turnRelay)
    }

    // ---- unsupported settings rejected before any bridge/network call ----

    @Test
    fun tlsAccountRejectedWhenBuildHasNoTls() {
        val bridge = FakeBridge(mask = NativeBaresipPort.CAP_SRTP)
        val port = loadedPort(bridge)
        val result = port.addAccount(account())
        assertEquals(
            NativeBaresipPort.ERROR_UNSUPPORTED_SETTING,
            (result as BaresipNativePort.Result.Error).code,
        )
        assertEquals(0, bridge.addCount)
    }

    @Test
    fun mandatoryEncryptionSettingsRejectedBeforeNetwork() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertTrue(
            port.addAccount(
                account(mediaEncryption = SipMediaEncryption.NONE, mandatory = true),
            ) is BaresipNativePort.Result.Error,
        )
        assertTrue(
            port.addAccount(
                account(transport = SipTransport.UDP, mandatory = true),
            ) is BaresipNativePort.Result.Error,
        )
        assertTrue(
            port.addAccount(
                account(mediaEncryption = SipMediaEncryption.DTLS),
            ) is BaresipNativePort.Result.Error,
        )
        assertEquals(0, bridge.addCount)
    }

    @Test
    fun relayProxyAndRelayOnlySettingsRejectedBeforeNetwork() {
        val bridge = FakeBridge()
        val port = loadedPort(bridge)
        assertTrue(port.addAccount(account(requiresRelay = true)) is BaresipNativePort.Result.Error)
        assertTrue(
            port.addAccount(account(proxyType = SignalingProxyType.SOCKS5)) is BaresipNativePort.Result.Error,
        )
        assertTrue(
            port.addAccount(account(relayPolicy = MediaRelayPolicy.RELAY_ONLY)) is BaresipNativePort.Result.Error,
        )
        assertEquals(0, bridge.addCount)
    }

    // ---- unimplemented operations are explicit, never silent Ok ----

    @Test
    fun unimplementedOperationsReturnExplicitUnsupported() {
        val port = loadedPort(FakeBridge())
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_CALL),
            port.makeCall("acc-1", "sip:bob@example.com", false),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.VIDEO_CALL),
            port.makeCall("acc-1", "sip:bob@example.com", true),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.HOLD),
            port.hold("c1", true),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.DTMF),
            port.sendDtmf("c1", '1'),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.SIP_MESSAGE),
            port.sendMessage("acc-1", "sip:bob@example.com", "hi"),
        )
        assertEquals(
            BaresipNativePort.Result.Unsupported(BaresipNativePort.Feature.AUDIO_ROUTE),
            port.setAudioRoute(AudioRoute.SPEAKER),
        )
        assertEquals(BaresipNativePort.DialogState.Unknown, port.dialogState("c1", 1))
        assertTrue(port.audioCodecs().isEmpty())
        assertTrue(port.availableRoutes().isEmpty())
        assertNull(port.callStats("c1"))
    }

    // ---- engine-level repeated startup after failed initialization ----

    @Test
    fun engineRetriesInitializationAfterFailureInsteadOfCachingIt() {
        val fake = FakeBaresipPort()
        fake.initResult = BaresipNativePort.Result.Error(-4301, "baresip native library unavailable")
        val listener = RecordingVoipListener()
        val engine = BaresipSipEngine(fake, listener)
        val sipAccount = SipAccount(
            id = "acc-1",
            displayName = "Alice",
            username = "alice",
            password = "secret",
            domain = "example.com",
            port = 5061,
            transport = SipTransport.TLS,
            mediaEncryption = SipMediaEncryption.SRTP,
            mediaEncryptionMandatory = true,
            enabled = true,
        )
        engine.syncAccounts(listOf(sipAccount))
        assertEquals(1, fake.initCount)
        assertEquals(0, fake.added.size)
        assertEquals(
            RegistrationState.ERROR,
            listener.registrations.last().state,
        )
        // Library staged later: the same engine instance must retry, not
        // replay the cached failure.
        fake.initResult = BaresipNativePort.Result.Ok()
        engine.syncAccounts(listOf(sipAccount))
        assertEquals(2, fake.initCount)
        assertEquals(1, fake.added.size)
        assertEquals(1, fake.registered.size)
    }
}
