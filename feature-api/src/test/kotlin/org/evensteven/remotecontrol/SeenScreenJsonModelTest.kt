package org.evensteven.remotecontrol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #489 Slice A tests for [SeenScreenJsonModel]: RFC 8259 escaping,
 * golden canonical JSON, bounded searches, runaway-tree guards and
 * determinism. Pure JVM — no Android, no third-party JSON parser.
 */
class SeenScreenJsonModelTest {

    // ---------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------

    private fun snapshotOf(
        root: SeenNode,
        capturedAtMs: Long = 1L,
        remoteControlActive: Boolean = true,
    ) = SeenScreenSnapshot(
        capturedAtMs = capturedAtMs,
        activityName = "TestActivity",
        remoteControlActive = remoteControlActive,
        root = root,
    )

    /** Chain root(n0) -> n1 -> ... -> n{depths-1}; tags the node at [tagAtDepth]. */
    private fun chain(depths: Int, tagAtDepth: Int?): SeenNode {
        var node: SeenNode? = null
        for (d in depths - 1 downTo 0) {
            node = SeenNode(
                nodeId = "n$d",
                testTag = if (d == tagAtDepth) "target" else null,
                children = listOfNotNull(node),
            )
        }
        return checkNotNull(node)
    }

    /** Root with [childCount] leaf children; tags the child at [tagAtChild]. */
    private fun wideTree(childCount: Int, tagAtChild: Int?): SeenNode = SeenNode(
        nodeId = "root",
        children = (0 until childCount).map { i ->
            SeenNode(
                nodeId = "c$i",
                testTag = if (i == tagAtChild) "target" else null,
            )
        },
    )

    private fun sampleSnapshot(
        remoteControlActive: Boolean = true,
    ) = SeenScreenSnapshot(
        capturedAtMs = 1_734_567_890_123L,
        activityName = "org.evensteven.phone.MainActivity",
        activeTab = "recents",
        openDialogs = listOf("PermissionDialog", "DialpadSheet"),
        remoteControlActive = remoteControlActive,
        callState = SeenCallState(
            activeCallCount = 1,
            state = "OFFERED",
            transport = "linphone",
            peerLabel = "Steve \"Boss\" ✓",
            muted = true,
        ),
        accounts = listOf(
            SeenAccountSummary(
                id = "sip-linphone",
                label = "Steve",
                registrationState = "REGISTERED",
                transport = "linphone",
            ),
            SeenAccountSummary(
                id = "sip-baresip",
                label = "Work line",
                registrationState = "IDLE",
            ),
        ),
        root = SeenNode(
            nodeId = "root",
            testTag = "screen_root",
            role = "Window",
            children = listOf(
                SeenNode(
                    nodeId = "dialpad-button",
                    testTag = "dialpad",
                    role = "Button",
                    text = "Call\nBob",
                    contentDescription = "Dial \"Bob\"",
                    clickable = true,
                    bounds = SeenBounds(left = 0, top = 10, right = 20, bottom = 30),
                ),
                SeenNode(
                    nodeId = "mute-check",
                    role = "CheckBox",
                    editable = true,
                    checked = false,
                    text = "mute\tkey\u0007",
                ),
            ),
        ),
    )

    // ---------------------------------------------------------------
    // RFC 8259 escaping (hand-written escaper, unit level)
    // ---------------------------------------------------------------

    @Test
    fun escapeJsonStringEscapesQuoteAndBackslash() {
        assertEquals("\"a\\\"b\"", escapeJsonString("a\"b"))
        assertEquals("\"c\\\\d\"", escapeJsonString("c\\d"))
        assertEquals("\"\\\"\\\\\\\"\"", escapeJsonString("\"\\\""))
    }

    @Test
    fun escapeJsonStringUsesRfc8259ShortForms() {
        val input = "\b\u000C\n\r\t\"\\ z"
        val expected = "\"\\b\\f\\n\\r\\t\\\"\\\\ z\""
        assertEquals(expected, escapeJsonString(input))
    }

    @Test
    fun escapeJsonStringEscapesOtherControlCharsAsLowercaseUnicode() {
        // 0x00, 0x01, 0x0B (VT, no short form), 0x1F -> \u00xx lowercase.
        assertEquals(
            "\"\\u0000\\u0001\\u000b\\u001f\"",
            escapeJsonString("\u0000\u0001\u000B\u001F"),
        )
    }

    @Test
    fun escapeJsonStringPassesUnicodePrintableAndDelThroughRaw() {
        // Non-ASCII and DEL (0x7F) are valid unescaped per RFC 8259 and
        // must stay raw so UTF-8 content remains human-diffable.
        val raw = "✓é日本🎛\u007F"
        assertEquals("\"$raw\"", escapeJsonString(raw))
    }

    // ---------------------------------------------------------------
    // Canonical serialization
    // ---------------------------------------------------------------

    @Test
    fun fullSampleSnapshotMatchesGoldenCanonicalJson() {
        assertEquals(GOLDEN_SAMPLE_JSON, sampleSnapshot().toCanonicalJson())
    }

    @Test
    fun remoteControlActiveBooleanIsSerializedVerbatim() {
        val off = snapshotOf(SeenNode("r"), remoteControlActive = false)
            .toCanonicalJson()
        assertTrue(off.contains("\"remoteControlActive\":false"))
        assertFalse(off.contains("\"remoteControlActive\":true"))
        val on = snapshotOf(SeenNode("r"), remoteControlActive = true)
            .toCanonicalJson()
        assertTrue(on.contains("\"remoteControlActive\":true"))
        assertFalse(on.contains("\"remoteControlActive\":false"))
    }

    @Test
    fun minimalSnapshotEmitsNullsAndEmptyArrays() {
        val minimal = SeenScreenSnapshot(
            capturedAtMs = 0L,
            activityName = "A",
            remoteControlActive = false,
            root = SeenNode(nodeId = "r"),
        )
        assertEquals(MINIMAL_SNAPSHOT_JSON, minimal.toCanonicalJson())
    }

    @Test
    fun w2ExtensionFieldsSerializeLinesPathCallAudioAndAccountPath() {
        // #489 W2: schema v2 carries lines+selection, path profile, audio
        // route / DTMF capability, and per-account path fields.
        val snap = SeenScreenSnapshot(
            capturedAtMs = 7L,
            activityName = "MainActivity",
            activeTab = "dialer",
            remoteControlActive = true,
            callState = SeenCallState(
                activeCallCount = 1,
                state = "ACTIVE",
                transport = "SIP",
                peerLabel = "600",
                muted = false,
                speaker = true,
                held = false,
                audioRoute = "SPEAKER",
                confirmedAudioRoute = "SPEAKER",
                availableRoutes = listOf("EARPIECE", "SPEAKER"),
                lineLabel = "Work",
                isVideo = false,
                canSendDtmf = true,
                secondaryState = null,
            ),
            accounts = listOf(
                SeenAccountSummary(
                    id = "acc-1",
                    label = "Work",
                    registrationState = "REGISTERED",
                    transport = "TLS",
                    enabled = true,
                    detail = "ok",
                    signalingProxyType = "SOCKS5",
                    mediaRelayPolicy = "RELAY_ONLY",
                    useEmbeddedTailscale = true,
                ),
            ),
            root = SeenNode(nodeId = "r"),
            lines = listOf(
                SeenLineSummary(
                    kind = "sim",
                    id = "sim:0",
                    label = "SIM 1",
                    selected = false,
                ),
                SeenLineSummary(
                    kind = "sip",
                    id = "sip:acc-1",
                    label = "Work",
                    selected = true,
                    registrationState = "REGISTERED",
                    phoneNumber = "600",
                ),
            ),
            selectedLineId = "sip:acc-1",
            pathProfile = SeenPathProfile(
                embeddedTailscaleEnabled = true,
                embeddedTailscaleState = "RUNNING",
                forceEmergencyViaSim = true,
            ),
            sipEngineChoice = "linphone",
        )
        val json = snap.toCanonicalJson()
        assertTrue(json.contains("\"schemaVersion\":2"))
        assertTrue(json.contains("\"audioRoute\":\"SPEAKER\""))
        assertTrue(json.contains("\"confirmedAudioRoute\":\"SPEAKER\""))
        assertTrue(json.contains("\"availableRoutes\":[\"EARPIECE\",\"SPEAKER\"]"))
        assertTrue(json.contains("\"canSendDtmf\":true"))
        assertTrue(json.contains("\"signalingProxyType\":\"SOCKS5\""))
        assertTrue(json.contains("\"mediaRelayPolicy\":\"RELAY_ONLY\""))
        assertTrue(json.contains("\"useEmbeddedTailscale\":true"))
        assertTrue(json.contains("\"kind\":\"sip\",\"id\":\"sip:acc-1\""))
        assertTrue(json.contains("\"selectedLineId\":\"sip:acc-1\""))
        assertTrue(json.contains("\"embeddedTailscaleState\":\"RUNNING\""))
        assertTrue(json.contains("\"sipEngineChoice\":\"linphone\""))
        // Password material must have nowhere to appear in the DTO.
        assertFalse(json.contains("assword"))
    }

    @Test
    fun escapeJsonStringEscapesLoneSurrogatesButPassesPairsRaw() {
        // Lone surrogates become \uXXXX escapes so UTF-8 wire encoding
        // stays valid; a well-formed pair (emoji) passes through raw.
        assertEquals("\"\\ud800\"", escapeJsonString("\uD800"))
        assertEquals("\"\\udc00x\"", escapeJsonString("\uDC00x"))
        assertEquals("\"\uD83C\uDF9Bx\"", escapeJsonString("\uD83C\uDF9Bx"))
    }

    @Test
    fun boundsSerializeInDeclaredKeyOrder() {
        val snap = snapshotOf(
            SeenNode(
                nodeId = "r",
                bounds = SeenBounds(left = 1, top = 2, right = 3, bottom = 4),
            ),
        )
        assertTrue(
            snap.toCanonicalJson()
                .contains("\"bounds\":{\"left\":1,\"top\":2,\"right\":3,\"bottom\":4}"),
        )
    }

    @Test
    fun tristateCheckedAndSelectedDistinguishNullTrueFalse() {
        fun jsonFor(checked: Boolean?, selected: Boolean?): String =
            snapshotOf(SeenNode(nodeId = "r", checked = checked, selected = selected))
                .toCanonicalJson()

        assertTrue(jsonFor(null, null).contains("\"checked\":null,\"selected\":null"))
        assertTrue(jsonFor(true, false).contains("\"checked\":true,\"selected\":false"))
        assertTrue(jsonFor(false, true).contains("\"checked\":false,\"selected\":true"))
    }

    @Test
    fun longTimestampsSurviveExactly() {
        val json = snapshotOf(SeenNode("r"), capturedAtMs = Long.MAX_VALUE)
            .toCanonicalJson()
        assertTrue(json.contains("\"capturedAtMs\":9223372036854775807"))
    }

    @Test
    fun literalNewlinesNeverAppearInOutput() {
        val json = sampleSnapshot().toCanonicalJson()
        assertFalse(json.contains('\n'))
        assertFalse(json.contains('\r'))
    }

    @Test
    fun sensitiveLookingTextIsNotRedacted() {
        // Steve's #489 decision: text/contentDescription/peerLabel go out
        // verbatim; redaction, if ever needed, lives elsewhere.
        val snap = SeenScreenSnapshot(
            capturedAtMs = 2L,
            activityName = "A",
            remoteControlActive = true,
            callState = SeenCallState(
                activeCallCount = 1,
                state = "ACTIVE",
                peerLabel = "Steve +1 (555) 010-9999",
            ),
            root = SeenNode(
                nodeId = "r",
                text = "password=hunter2",
                contentDescription = "SSN 123-45-6789",
            ),
        )
        val json = snap.toCanonicalJson()
        assertTrue(json.contains("\"peerLabel\":\"Steve +1 (555) 010-9999\""))
        assertTrue(json.contains("\"text\":\"password=hunter2\""))
        assertTrue(json.contains("\"contentDescription\":\"SSN 123-45-6789\""))
        assertFalse(json.contains("redacted"))
    }

    // ---------------------------------------------------------------
    // Determinism
    // ---------------------------------------------------------------

    @Test
    fun toCanonicalJsonIsDeterministic() {
        val first = sampleSnapshot().toCanonicalJson()
        repeat(100) {
            assertEquals(first, sampleSnapshot().toCanonicalJson())
        }
        // Independently constructed but equal snapshots agree byte-wise.
        assertEquals(
            sampleSnapshot().toCanonicalJson(),
            sampleSnapshot().copy().toCanonicalJson(),
        )
    }

    @Test
    fun canonicalKeyOrderIsPinnedAcrossSnapshotAndNode() {
        val json = sampleSnapshot().toCanonicalJson()
        val snapshotKeys = listOf(
            "\"schemaVersion\":", "\"capturedAtMs\":", "\"activityName\":",
            "\"activeTab\":", "\"openDialogs\":", "\"remoteControlActive\":",
            "\"callState\":", "\"accounts\":", "\"root\":", "\"lines\":",
            "\"selectedLineId\":", "\"pathProfile\":", "\"sipEngineChoice\":",
        )
        val nodeKeys = listOf(
            "\"nodeId\":", "\"testTag\":", "\"role\":", "\"text\":",
            "\"contentDescription\":", "\"enabled\":", "\"clickable\":",
            "\"editable\":", "\"checked\":", "\"selected\":", "\"bounds\":",
            "\"children\":",
        )
        var cursor = -1
        for (key in snapshotKeys) {
            val at = json.indexOf(key, startIndex = cursor + 1)
            assertTrue("missing or out-of-order key $key", at > cursor)
            cursor = at
        }
        // Node keys live inside the root object, which precedes the
        // post-root snapshot keys — restart the cursor at "root".
        cursor = json.indexOf("\"root\":")
        assertTrue(cursor >= 0)
        for (key in nodeKeys) {
            val at = json.indexOf(key, startIndex = cursor + 1)
            assertTrue("missing or out-of-order node key $key", at > cursor)
            cursor = at
        }
    }

    // ---------------------------------------------------------------
    // Bounded searches
    // ---------------------------------------------------------------

    @Test
    fun findByNodeIdFindsNestedNodeAndReturnsNullWhenMissing() {
        val snap = snapshotOf(chain(depths = 20, tagAtDepth = null))
        assertEquals("n15", snap.findByNodeId("n15")?.nodeId)
        assertEquals("n0", snap.findByNodeId("n0")?.nodeId)
        assertNull(snap.findByNodeId("n999"))
    }

    @Test
    fun findByNodeIdReturnsFirstInPreOrder() {
        val first = SeenNode(nodeId = "t", text = "first")
        val second = SeenNode(nodeId = "t", text = "second")
        val snap = snapshotOf(
            SeenNode(nodeId = "root", children = listOf(first, second)),
        )
        assertEquals("first", snap.findByNodeId("t")?.text)
    }

    @Test
    fun findByTestTagFindsNestedNodeAndIgnoresUntaggedNodes() {
        val tagged = snapshotOf(chain(depths = 20, tagAtDepth = 12))
        assertEquals("n12", tagged.findByTestTag("target")?.nodeId)
        assertNull(tagged.findByTestTag("missing"))
        // No node carries the tag at all -> null, never an exception.
        val untagged = snapshotOf(chain(depths = 20, tagAtDepth = null))
        assertNull(untagged.findByTestTag("target"))
    }

    @Test
    fun findByTestTagStopsAtMaxDepthWindow() {
        // Depth 64 (== MAX_TREE_DEPTH) is still searched ...
        val atLimit = snapshotOf(chain(depths = 65, tagAtDepth = 64))
        assertEquals("n64", atLimit.findByTestTag("target")?.nodeId)
        // ... depth 65 is outside the bounded window -> not found.
        val beyond = snapshotOf(chain(depths = 66, tagAtDepth = 65))
        assertNull(beyond.findByTestTag("target"))
    }

    @Test
    fun findByTestTagStopsAtMaxNodesWindow() {
        // Pre-order: root is visit #1, child i is visit #i+2, so the last
        // node within MAX_TREE_NODES (4096) is child index 4094.
        assertEquals(
            "c0",
            snapshotOf(wideTree(4100, 0)).findByTestTag("target")?.nodeId,
        )
        assertEquals(
            "c4094",
            snapshotOf(wideTree(4100, 4094)).findByTestTag("target")?.nodeId,
        )
        assertNull(
            snapshotOf(wideTree(4100, 4095)).findByTestTag("target"),
        )
    }

    // ---------------------------------------------------------------
    // Runaway-tree guards on serialization
    // ---------------------------------------------------------------

    @Test
    fun toCanonicalJsonRejectsTreesDeeperThanMaxDepth() {
        val ok = snapshotOf(chain(depths = 65, tagAtDepth = null))
        assertTrue(ok.toCanonicalJson().isNotEmpty())
        val tooDeep = snapshotOf(chain(depths = 66, tagAtDepth = null))
        assertThrows(IllegalArgumentException::class.java) {
            tooDeep.toCanonicalJson()
        }
    }

    @Test
    fun toCanonicalJsonRejectsTreesLargerThanMaxNodes() {
        val ok = snapshotOf(wideTree(childCount = 4095, tagAtChild = null))
        assertTrue(ok.toCanonicalJson().isNotEmpty())
        val tooBig = snapshotOf(wideTree(childCount = 4096, tagAtChild = null))
        assertThrows(IllegalArgumentException::class.java) {
            tooBig.toCanonicalJson()
        }
    }

    // ---------------------------------------------------------------
    // Golden documents (raw strings: backslash sequences are literal,
    // exactly the escape text the serializer must emit)
    // ---------------------------------------------------------------

    companion object {
        private const val GOLDEN_SAMPLE_JSON =
            """{"schemaVersion":2,"capturedAtMs":1734567890123,"activityName":"org.evensteven.phone.MainActivity","activeTab":"recents","openDialogs":["PermissionDialog","DialpadSheet"],"remoteControlActive":true,"callState":{"activeCallCount":1,"state":"OFFERED","transport":"linphone","peerLabel":"Steve \"Boss\" ✓","muted":true,"speaker":false,"held":false,"audioRoute":null,"confirmedAudioRoute":null,"availableRoutes":[],"lineLabel":null,"isVideo":false,"canSendDtmf":false,"secondaryState":null},"accounts":[{"id":"sip-linphone","label":"Steve","registrationState":"REGISTERED","transport":"linphone","enabled":true,"detail":null,"signalingProxyType":null,"mediaRelayPolicy":null,"useEmbeddedTailscale":false},{"id":"sip-baresip","label":"Work line","registrationState":"IDLE","transport":null,"enabled":true,"detail":null,"signalingProxyType":null,"mediaRelayPolicy":null,"useEmbeddedTailscale":false}],"root":{"nodeId":"root","testTag":"screen_root","role":"Window","text":null,"contentDescription":null,"value":null,"stateDescription":null,"focused":false,"enabled":true,"clickable":false,"editable":false,"checked":null,"selected":null,"bounds":null,"children":[{"nodeId":"dialpad-button","testTag":"dialpad","role":"Button","text":"Call\nBob","contentDescription":"Dial \"Bob\"","value":null,"stateDescription":null,"focused":false,"enabled":true,"clickable":true,"editable":false,"checked":null,"selected":null,"bounds":{"left":0,"top":10,"right":20,"bottom":30},"children":[]},{"nodeId":"mute-check","testTag":null,"role":"CheckBox","text":"mute\tkey\u0007","contentDescription":null,"value":null,"stateDescription":null,"focused":false,"enabled":true,"clickable":false,"editable":true,"checked":false,"selected":null,"bounds":null,"children":[]}]},"lines":[],"selectedLineId":null,"pathProfile":null,"sipEngineChoice":null}"""

        private const val MINIMAL_SNAPSHOT_JSON =
            """{"schemaVersion":2,"capturedAtMs":0,"activityName":"A","activeTab":null,"openDialogs":[],"remoteControlActive":false,"callState":null,"accounts":[],"root":{"nodeId":"r","testTag":null,"role":null,"text":null,"contentDescription":null,"value":null,"stateDescription":null,"focused":false,"enabled":true,"clickable":false,"editable":false,"checked":null,"selected":null,"bounds":null,"children":[]},"lines":[],"selectedLineId":null,"pathProfile":null,"sipEngineChoice":null}"""
    }
}
