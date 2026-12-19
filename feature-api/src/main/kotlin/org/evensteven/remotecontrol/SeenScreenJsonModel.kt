package org.evensteven.remotecontrol

/**
 * Pure-JVM screen-snapshot model and canonical JSON serializer for the
 * remote-control "seen screen" channel (issue #489 Slice A).
 *
 * Constraints honored by this file:
 * - ZERO `android.*` imports and ZERO third-party JSON libraries: the
 *   serializer is hand-written RFC 8259 escaping over [StringBuilder], so
 *   `:feature-api` keeps compiling standalone with its existing JVM-only
 *   Gradle dependencies (see `feature-api/build.gradle.kts`).
 * - Deterministic output: every key is always emitted (nulls included) in
 *   constructor declaration order, and the document is a single compact
 *   line with no insignificant whitespace. Two equal snapshots therefore
 *   always serialize byte-identically, which keeps snapshot diffs stable.
 * - No redaction: `text`, `contentDescription` and `peerLabel` are carried
 *   verbatim per Steve's #489 decision. Redaction, if ever reintroduced,
 *   belongs at the display/transport boundary, not in this model.
 * - Runaway-tree guards: the node tree is capped at
 *   [SeenScreenSnapshot.MAX_TREE_DEPTH] levels (root = depth 0) and
 *   [SeenScreenSnapshot.MAX_TREE_NODES] nodes (root counted). The
 *   serializer fails loudly with [IllegalArgumentException] past either
 *   cap; the bounded [SeenScreenSnapshot.findByNodeId] /
 *   [SeenScreenSnapshot.findByTestTag] searches instead treat anything
 *   outside the window as "not found" (null), matching the codebase's
 *   fail-closed precedent.
 */

/**
 * On-screen rectangle of a seen node, in the same coordinate space as
 * `android.graphics.Rect` (left/top inclusive, right/bottom exclusive).
 * Pure data; no Android types cross this boundary.
 */
data class SeenBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * One node of the seen accessibility/semantics tree, as captured by the
 * handset observer. [children] order is the capture order and is preserved
 * verbatim by the serializer (it is part of snapshot identity).
 */
data class SeenNode(
    val nodeId: String,
    val testTag: String? = null,
    val role: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    /** Editable value when the node is a text field (#489 contract). */
    val value: String? = null,
    /** Toggle/choice state description (e.g. "On"/"Off") when announced. */
    val stateDescription: String? = null,
    /** Whether the node currently holds input focus (text entry dispatch). */
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val checked: Boolean? = null,
    val selected: Boolean? = null,
    val bounds: SeenBounds? = null,
    val children: List<SeenNode> = emptyList(),
)

/**
 * Telephony/call context attached to a snapshot so the remote controller
 * can explain why a screen looks the way it does. [peerLabel] is not
 * redacted here (issue #489 decision).
 */
data class SeenCallState(
    val activeCallCount: Int,
    val state: String,
    val transport: String? = null,
    val peerLabel: String? = null,
    val muted: Boolean = false,
    val speaker: Boolean = false,
    val held: Boolean = false,
    /** Requested/playback audio route name (e.g. "EARPIECE"), #489 W2. */
    val audioRoute: String? = null,
    /** Engine-confirmed playback route; null when unknown (never inferred). */
    val confirmedAudioRoute: String? = null,
    /** Offered playback routes (route names, stable order from the source set's iteration). */
    val availableRoutes: List<String> = emptyList(),
    /** Display label of the line the primary call is on. */
    val lineLabel: String? = null,
    val isVideo: Boolean = false,
    /** DTMF may be sent (primary phase ACTIVE) — gates incall_dtmf_key_* taps. */
    val canSendDtmf: Boolean = false,
    /** Secondary call phase name when a second call exists, else null. */
    val secondaryState: String? = null,
)

/**
 * One SIP account line as summarized for the remote controller.
 * W2 extension: [enabled], registration [detail] and the per-account
 * path-profile fields (signaling proxy / media relay / embedded
 * Tailscale) so `seen` explains registration state and path without the
 * client needing settings access. Never carries passwords.
 */
data class SeenAccountSummary(
    val id: String,
    val label: String,
    val registrationState: String,
    val transport: String? = null,
    val enabled: Boolean = true,
    val detail: String? = null,
    val signalingProxyType: String? = null,
    val mediaRelayPolicy: String? = null,
    val useEmbeddedTailscale: Boolean = false,
)

/**
 * One dialable line (SIM or SIP) for the remote controller (#489 W2).
 * [kind] is "sim" or "sip"; [id] is the stable line key string
 * (CallLineId encoding); [registrationState] is set for SIP lines only.
 */
data class SeenLineSummary(
    val kind: String,
    val id: String,
    val label: String,
    val selected: Boolean = false,
    val registrationState: String? = null,
    val phoneNumber: String? = null,
)

/**
 * Global network path profile for the snapshot (#489 W2): embedded
 * Tailscale enablement + live state, and the emergency-via-SIM routing
 * flag. Per-account SOCKS/TURN/relay detail lives on
 * [SeenAccountSummary]; this profile deliberately does not duplicate it.
 */
data class SeenPathProfile(
    val embeddedTailscaleEnabled: Boolean,
    val embeddedTailscaleState: String? = null,
    val forceEmergencyViaSim: Boolean = true,
)

/**
 * Immutable, deterministically serializable view of one handset screen.
 *
 * [toCanonicalJson] renders the snapshot as compact RFC 8259 JSON with a
 * fixed key order (constructor declaration order per type) so two equal
 * snapshots always produce byte-identical output. [findByNodeId] and
 * [findByTestTag] are pure pre-order searches bounded by
 * [MAX_TREE_DEPTH]/[MAX_TREE_NODES]; a match outside that window is not
 * searched and yields null.
 */
data class SeenScreenSnapshot(
    // Schema v2 (#489 W2): lines/selectedLine/pathProfile/sipEngineChoice
    // appended after `root`; callState/accounts gained trailing fields.
    // All additions are appended with defaults so v1 constructors compile.
    val schemaVersion: Int = 2,
    val capturedAtMs: Long,
    val activityName: String,
    val activeTab: String? = null,
    val openDialogs: List<String> = emptyList(),
    val remoteControlActive: Boolean,
    val callState: SeenCallState? = null,
    val accounts: List<SeenAccountSummary> = emptyList(),
    val root: SeenNode,
    /** All dialable lines (SIM + SIP) with selection + registration (#489 W2). */
    val lines: List<SeenLineSummary> = emptyList(),
    /** Stable key of the user-selected line, or null when none chosen. */
    val selectedLineId: String? = null,
    /** Global path profile (embedded Tailscale + routing flags). */
    val pathProfile: SeenPathProfile? = null,
    /** Raw stored SIP engine choice (verbatim, unknown values preserved). */
    val sipEngineChoice: String? = null,
) {

    /**
     * Compact canonical JSON (single line, no insignificant whitespace,
     * fixed key order). Nullable fields are emitted as JSON `null` rather
     * than omitted so the schema shape is stable for diffing.
     *
     * @throws IllegalArgumentException if the node tree exceeds
     *   [MAX_TREE_DEPTH] levels or [MAX_TREE_NODES] nodes.
     */
    fun toCanonicalJson(): String = SeenScreenCanonicalJson(this).render()

    /**
     * First node (pre-order) whose [SeenNode.nodeId] equals [nodeId], or
     * null. Searches at most [MAX_TREE_NODES] nodes (root counted first)
     * and at most [MAX_TREE_DEPTH] levels below the root; a matching node
     * outside that window is not found.
     */
    fun findByNodeId(nodeId: String): SeenNode? =
        findFirstBounded { it.nodeId == nodeId }

    /**
     * First node (pre-order) whose [SeenNode.testTag] equals [testTag],
     * or null. Nodes without a test tag never match. Same bounded-window
     * semantics as [findByNodeId].
     */
    fun findByTestTag(testTag: String): SeenNode? =
        findFirstBounded { it.testTag == testTag }

    private fun findFirstBounded(predicate: (SeenNode) -> Boolean): SeenNode? {
        var visited = 0
        // Explicit stack keeps pre-order without recursion depth risk;
        // children are pushed reversed so the first child pops first.
        val stack = ArrayDeque<Pair<SeenNode, Int>>()
        stack.addLast(root to 0)
        while (stack.isNotEmpty()) {
            val (node, depth) = stack.removeLast()
            visited++
            if (visited > MAX_TREE_NODES) return null
            if (predicate(node)) return node
            if (depth < MAX_TREE_DEPTH) {
                for (child in node.children.asReversed()) {
                    stack.addLast(child to depth + 1)
                }
            }
        }
        return null
    }

    companion object {
        /** Deepest node level handled (root = depth 0); deeper trees are rejected. */
        const val MAX_TREE_DEPTH = 64

        /** Most nodes handled, root counted; larger trees are rejected. */
        const val MAX_TREE_NODES = 4096
    }
}

/**
 * RFC 8259 string escaping, hand-written to keep `:feature-api` free of
 * any JSON dependency. Escapes `"` and `\`, uses the short forms
 * `\b \f \n \r \t`, and escapes every other code point below 0x20 as
 * lowercase `\u00xx`. All other code points — including non-ASCII text
 * and DEL (0x7F), which RFC 8259 permits unescaped — pass through raw so
 * UTF-8 content stays human-diffable. Surrogate pairs pass through as a
 * unit; lone surrogates are escaped as `\uXXXX` so the output stays
 * well-formed UTF-8 on the wire (same rule as the audit ring buffer).
 */
internal fun escapeJsonString(value: String): String {
    val out = StringBuilder(value.length + 2)
    out.append('"')
    var index = 0
    while (index < value.length) {
        val c = value[index]
        when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c == '\b' -> out.append("\\b")
            c == '\u000C' -> out.append("\\f")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c < ' ' -> {
                // 0x00..0x1F -> \u00xx with lowercase hex digits.
                out.append("\\u00")
                out.append(JSON_HEX_DIGITS[(c.code shr 4) and 0xF])
                out.append(JSON_HEX_DIGITS[c.code and 0xF])
            }
            c.isHighSurrogate() && (index + 1 >= value.length || !value[index + 1].isLowSurrogate()) -> {
                // Lone high surrogate: escape so UTF-8 wire encoding stays valid.
                out.append("\\u")
                appendHex4(out, c.code)
            }
            c.isLowSurrogate() && (index == 0 || !value[index - 1].isHighSurrogate()) -> {
                out.append("\\u")
                appendHex4(out, c.code)
            }
            else -> out.append(c)
        }
        index++
    }
    out.append('"')
    return out.toString()
}

private const val JSON_HEX_DIGITS = "0123456789abcdef"

private fun appendHex4(out: StringBuilder, code: Int) {
    out.append(JSON_HEX_DIGITS[(code shr 12) and 0xF])
    out.append(JSON_HEX_DIGITS[(code shr 8) and 0xF])
    out.append(JSON_HEX_DIGITS[(code shr 4) and 0xF])
    out.append(JSON_HEX_DIGITS[code and 0xF])
}

/**
 * Streaming writer for [SeenScreenSnapshot.toCanonicalJson]. Members of
 * each object are collected into a list and joined, which makes the fixed
 * key order structural rather than incidental. The node counter enforces
 * [SeenScreenSnapshot.MAX_TREE_NODES]; the depth argument enforces
 * [SeenScreenSnapshot.MAX_TREE_DEPTH] before recursing.
 */
private class SeenScreenCanonicalJson(private val snapshot: SeenScreenSnapshot) {

    private var nodesWritten = 0

    fun render(): String {
        val members = ArrayList<String>(9)
        members += "\"schemaVersion\":" + snapshot.schemaVersion
        members += "\"capturedAtMs\":" + snapshot.capturedAtMs
        members += "\"activityName\":" + escapeJsonString(snapshot.activityName)
        members += "\"activeTab\":" + nullableString(snapshot.activeTab)
        members += "\"openDialogs\":" + stringArray(snapshot.openDialogs)
        members += "\"remoteControlActive\":" + snapshot.remoteControlActive
        members += "\"callState\":" +
            (snapshot.callState?.let { callState(it) } ?: "null")
        members += "\"accounts\":" + accountArray(snapshot.accounts)
        members += "\"root\":" + node(snapshot.root, depth = 0)
        members += "\"lines\":" + lineArray(snapshot.lines)
        members += "\"selectedLineId\":" + nullableString(snapshot.selectedLineId)
        members += "\"pathProfile\":" +
            (snapshot.pathProfile?.let { pathProfile(it) } ?: "null")
        members += "\"sipEngineChoice\":" + nullableString(snapshot.sipEngineChoice)
        return members.joinToString(separator = ",", prefix = "{", postfix = "}")
    }

    private fun node(value: SeenNode, depth: Int): String {
        if (depth > SeenScreenSnapshot.MAX_TREE_DEPTH) {
            throw IllegalArgumentException(
                "seen-screen node tree deeper than " +
                    SeenScreenSnapshot.MAX_TREE_DEPTH
            )
        }
        nodesWritten++
        if (nodesWritten > SeenScreenSnapshot.MAX_TREE_NODES) {
            throw IllegalArgumentException(
                "seen-screen node tree larger than " +
                    SeenScreenSnapshot.MAX_TREE_NODES + " nodes"
            )
        }
        val members = ArrayList<String>(15)
        members += "\"nodeId\":" + escapeJsonString(value.nodeId)
        members += "\"testTag\":" + nullableString(value.testTag)
        members += "\"role\":" + nullableString(value.role)
        members += "\"text\":" + nullableString(value.text)
        members += "\"contentDescription\":" +
            nullableString(value.contentDescription)
        members += "\"value\":" + nullableString(value.value)
        members += "\"stateDescription\":" + nullableString(value.stateDescription)
        members += "\"focused\":" + value.focused
        members += "\"enabled\":" + value.enabled
        members += "\"clickable\":" + value.clickable
        members += "\"editable\":" + value.editable
        members += "\"checked\":" + (value.checked?.toString() ?: "null")
        members += "\"selected\":" + (value.selected?.toString() ?: "null")
        members += "\"bounds\":" + (value.bounds?.let { bounds(it) } ?: "null")
        members += "\"children\":[" +
            value.children.joinToString(separator = ",") {
                node(it, depth + 1)
            } +
            "]"
        return members.joinToString(separator = ",", prefix = "{", postfix = "}")
    }

    private fun bounds(value: SeenBounds): String {
        val members = ArrayList<String>(4)
        members += "\"left\":" + value.left
        members += "\"top\":" + value.top
        members += "\"right\":" + value.right
        members += "\"bottom\":" + value.bottom
        return members.joinToString(separator = ",", prefix = "{", postfix = "}")
    }

    private fun callState(value: SeenCallState): String {
        val members = ArrayList<String>(14)
        members += "\"activeCallCount\":" + value.activeCallCount
        members += "\"state\":" + escapeJsonString(value.state)
        members += "\"transport\":" + nullableString(value.transport)
        members += "\"peerLabel\":" + nullableString(value.peerLabel)
        members += "\"muted\":" + value.muted
        members += "\"speaker\":" + value.speaker
        members += "\"held\":" + value.held
        members += "\"audioRoute\":" + nullableString(value.audioRoute)
        members += "\"confirmedAudioRoute\":" +
            nullableString(value.confirmedAudioRoute)
        members += "\"availableRoutes\":" + stringArray(value.availableRoutes)
        members += "\"lineLabel\":" + nullableString(value.lineLabel)
        members += "\"isVideo\":" + value.isVideo
        members += "\"canSendDtmf\":" + value.canSendDtmf
        members += "\"secondaryState\":" + nullableString(value.secondaryState)
        return members.joinToString(separator = ",", prefix = "{", postfix = "}")
    }

    private fun accountArray(values: List<SeenAccountSummary>): String =
        values.joinToString(separator = ",", prefix = "[", postfix = "]") { account ->
            val members = ArrayList<String>(9)
            members += "\"id\":" + escapeJsonString(account.id)
            members += "\"label\":" + escapeJsonString(account.label)
            members += "\"registrationState\":" +
                escapeJsonString(account.registrationState)
            members += "\"transport\":" + nullableString(account.transport)
            members += "\"enabled\":" + account.enabled
            members += "\"detail\":" + nullableString(account.detail)
            members += "\"signalingProxyType\":" +
                nullableString(account.signalingProxyType)
            members += "\"mediaRelayPolicy\":" +
                nullableString(account.mediaRelayPolicy)
            members += "\"useEmbeddedTailscale\":" +
                account.useEmbeddedTailscale
            members.joinToString(separator = ",", prefix = "{", postfix = "}")
        }

    private fun lineArray(values: List<SeenLineSummary>): String =
        values.joinToString(separator = ",", prefix = "[", postfix = "]") { line ->
            val members = ArrayList<String>(6)
            members += "\"kind\":" + escapeJsonString(line.kind)
            members += "\"id\":" + escapeJsonString(line.id)
            members += "\"label\":" + escapeJsonString(line.label)
            members += "\"selected\":" + line.selected
            members += "\"registrationState\":" +
                nullableString(line.registrationState)
            members += "\"phoneNumber\":" + nullableString(line.phoneNumber)
            members.joinToString(separator = ",", prefix = "{", postfix = "}")
        }

    private fun pathProfile(value: SeenPathProfile): String {
        val members = ArrayList<String>(3)
        members += "\"embeddedTailscaleEnabled\":" +
            value.embeddedTailscaleEnabled
        members += "\"embeddedTailscaleState\":" +
            nullableString(value.embeddedTailscaleState)
        members += "\"forceEmergencyViaSim\":" + value.forceEmergencyViaSim
        return members.joinToString(separator = ",", prefix = "{", postfix = "}")
    }

    private fun stringArray(values: List<String>): String =
        values.joinToString(separator = ",", prefix = "[", postfix = "]") {
            escapeJsonString(it)
        }

    private fun nullableString(value: String?): String =
        value?.let { escapeJsonString(it) } ?: "null"
}