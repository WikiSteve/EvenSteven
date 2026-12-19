package org.evensteven.remotecontrol

/**
 * Wire action vocabulary for the remote-control `act` channel (#489 W3),
 * aligned to the #502 api-schema action names (envelope actions
 * `seen.get` / `action.tap` / `action.text` / `action.key` /
 * `action.long_press` / `action.swipe`; `session.*` belongs to the
 * transport/indicator lanes and never reaches this planner).
 * LONG_PRESS/SWIPE are representable so the planner can refuse them
 * with a structured UNSUPPORTED_ACTION instead of a parse failure.
 */
enum class RemoteControlActionKind {
    SEEN,
    TAP,
    TEXT,
    KEY,
    DTMF,
    LONG_PRESS,
    SWIPE,
}

/**
 * One typed action request (post envelope-verification). [targetNumber]
 * is the envelope's optional dial target, re-checked here as defense in
 * depth: the envelope guard blocks emergency targets before dispatch,
 * and this planner repeats the block so a direct in-process caller
 * cannot bypass it (see [RemoteControlActionPlanner]). It is internal
 * only — the #502 wire payloads carry no targetNumber field.
 * [scope] is the seen-get scope (`screen` default / `full`).
 */
data class RemoteControlActionRequest(
    val kind: RemoteControlActionKind,
    val targetId: String? = null,
    val text: String? = null,
    val key: String? = null,
    val digit: Char? = null,
    val targetNumber: String? = null,
    val scope: String? = null,
)

/** KEY allowlist (internal lowercase names) shared by parser and planner. */
internal val REMOTE_CONTROL_KEY_ALLOWLIST = setOf(
    "back", "enter", "del",
    "dpad_up", "dpad_down", "dpad_left", "dpad_right", "dpad_center",
    "escape", "tab",
)

/** Schema `keyCode` wire names (uppercase) -> internal key names. */
internal val REMOTE_CONTROL_WIRE_KEYCODES = mapOf(
    "BACK" to "back",
    "ENTER" to "enter",
    "DEL" to "del",
    "DPAD_UP" to "dpad_up",
    "DPAD_DOWN" to "dpad_down",
    "DPAD_LEFT" to "dpad_left",
    "DPAD_RIGHT" to "dpad_right",
    "DPAD_CENTER" to "dpad_center",
    "ESCAPE" to "escape",
    "TAB" to "tab",
)

internal val REMOTE_CONTROL_DIGITS = setOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', '*', '#')

/** Schema `dtmf` field alphabet (single char): digits, `*`, `#`, `A`-`D`. */
internal fun remoteControlParserDtmfChar(raw: String): Char? {
    if (raw.length != 1) return null
    val c = raw[0]
    return if (c in REMOTE_CONTROL_DIGITS || c in 'A'..'D') c else null
}

/**
 * Canonical payload JSON for [RemoteControlActionRequest] plus a strict
 * parser for exactly the #502 api-schema payload shapes
 * (`seenGetPayload` / `actionPayload`): the transport's signed payload
 * is this document. Writer is deterministic (fixed key order per shape,
 * RFC 8259 escaping via the seen model's escaper); the parser rejects
 * anything outside the shapes — unknown/duplicate keys, non-string
 * values, raw control characters, bad escapes, trailing garbage
 * (including trailing whitespace) — so a hand-rolled client cannot
 * smuggle a second meaning into a signed payload. The pre-schema
 * `{action,targetId,text,key,digit}` dialect is rejected (unknown keys).
 */
object RemoteControlActionPayload {

    fun toCanonicalJson(request: RemoteControlActionRequest): String = when (request.kind) {
        RemoteControlActionKind.SEEN ->
            members("scope" to escapeJsonString(request.scope ?: "screen"))
        RemoteControlActionKind.TAP ->
            members("op" to escapeJsonString("tap"), "ref" to escapeJsonString(checkNotNull(request.targetId)))
        RemoteControlActionKind.LONG_PRESS ->
            members("op" to escapeJsonString("long_press"), "ref" to escapeJsonString(checkNotNull(request.targetId)))
        RemoteControlActionKind.TEXT ->
            members(
                "op" to escapeJsonString("text_input"),
                "ref" to escapeJsonString(checkNotNull(request.targetId)),
                "value" to escapeJsonString(checkNotNull(request.text)),
            )
        RemoteControlActionKind.KEY ->
            members(
                "op" to escapeJsonString("key"),
                "keyCode" to escapeJsonString(
                    REMOTE_CONTROL_WIRE_KEYCODES.entries
                        .firstOrNull { it.value == request.key }?.key
                        ?: checkNotNull(request.key).uppercase(),
                ),
            )
        RemoteControlActionKind.DTMF ->
            members(
                "op" to escapeJsonString("key"),
                "dtmf" to escapeJsonString(checkNotNull(request.digit).toString()),
            )
        RemoteControlActionKind.SWIPE ->
            members(
                "op" to escapeJsonString("swipe"),
                "fromRef" to escapeJsonString(checkNotNull(request.targetId)),
                "toRef" to escapeJsonString(checkNotNull(request.text)),
                "direction" to escapeJsonString(request.key ?: "up"),
            )
    }

    private fun members(vararg pairs: Pair<String, String>): String =
        pairs.joinToString(separator = ",", prefix = "{", postfix = "}") { (k, v) ->
            escapeJsonString(k) + ":" + v
        }

    /**
     * Strict parse; returns null on ANY spec violation. A payload with
     * no `op` is a seen-get payload (`{}` / `{scope}` / `{sinceRevision}`
     * only); a payload with `op` must satisfy that op's #502 shape
     * exactly (no extra non-null fields). `targetNumber` is never
     * produced by the parser (internal-only field).
     */
    fun parse(json: String): RemoteControlActionRequest? {
        val fields = FlatJsonParser(json).parseObject() ?: return null
        val op = fields["op"]
        return if (op == null) {
            parseSeen(fields)
        } else {
            parseAction(op, fields)
        }
    }

    private fun parseSeen(fields: Map<String, String?>): RemoteControlActionRequest? {
        // seenGetPayload: optional scope (enum) + sinceRevision (ignored here).
        if (fields.keys.any { it !in setOf("scope", "sinceRevision") }) return null
        val scope = fields["scope"]
        if (scope != null && scope !in setOf("screen", "full")) return null
        if (fields.containsKey("sinceRevision") && fields["sinceRevision"] == null &&
            fields.size > 1
        ) {
            // Explicit null sinceRevision is tolerated (flat parser emits
            // it); anything else non-string was already rejected.
        }
        return RemoteControlActionRequest(RemoteControlActionKind.SEEN, scope = scope)
    }

    private fun parseAction(op: String, fields: Map<String, String?>): RemoteControlActionRequest? {
        fun absent(vararg keys: String): Boolean =
            keys.all { fields[it] == null }
        val ref = fields["ref"]
        if (ref != null && ref.isBlank()) return null
        return when (op) {
            "tap", "long_press" -> {
                if (ref == null || !absent("value", "keyCode", "dtmf", "fromRef", "toRef", "direction", "scope", "sinceRevision")) {
                    null
                } else {
                    RemoteControlActionRequest(
                        if (op == "tap") RemoteControlActionKind.TAP else RemoteControlActionKind.LONG_PRESS,
                        targetId = ref,
                    )
                }
            }
            "text_input" -> {
                val value = fields["value"]
                if (ref == null || value == null ||
                    !absent("keyCode", "dtmf", "fromRef", "toRef", "direction", "scope", "sinceRevision")
                ) {
                    null
                } else {
                    RemoteControlActionRequest(
                        RemoteControlActionKind.TEXT,
                        targetId = ref,
                        text = value,
                    )
                }
            }
            "key" -> parseKey(fields, ref)
            "swipe" -> {
                val fromRef = fields["fromRef"]
                val toRef = fields["toRef"]
                val direction = fields["direction"]
                if (fromRef.isNullOrBlank() || toRef.isNullOrBlank() ||
                    direction !in setOf("up", "down", "left", "right") ||
                    !absent("ref", "value", "keyCode", "dtmf", "scope", "sinceRevision")
                ) {
                    null
                } else {
                    // Direction rides in `key` for the unsupported refusal path.
                    RemoteControlActionRequest(
                        RemoteControlActionKind.SWIPE,
                        targetId = fromRef,
                        text = toRef,
                        key = direction,
                    )
                }
            }
            else -> null
        }
    }

    private fun parseKey(
        fields: Map<String, String?>,
        ref: String?,
    ): RemoteControlActionRequest? {
        if (ref != null) return null
        fun absent(vararg keys: String): Boolean = keys.all { fields[it] == null }
        if (!absent("ref", "value", "fromRef", "toRef", "direction", "scope", "sinceRevision")) {
            return null
        }
        val keyCode = fields["keyCode"]
        val dtmf = fields["dtmf"]
        if ((keyCode == null) == (dtmf == null)) return null // exactly one required
        if (dtmf != null) {
            val digit = remoteControlParserDtmfChar(dtmf) ?: return null
            return RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = digit)
        }
        checkNotNull(keyCode)
        if (keyCode.length == 1) {
            val digit = remoteControlParserDtmfChar(keyCode) ?: return null
            return RemoteControlActionRequest(RemoteControlActionKind.DTMF, digit = digit)
        }
        val internal = REMOTE_CONTROL_WIRE_KEYCODES[keyCode] ?: return null
        return RemoteControlActionRequest(RemoteControlActionKind.KEY, key = internal)
    }
}

/** Strict scanner for a flat `{string: string|null}` JSON object. */
private class FlatJsonParser(private val input: String) {
    private var pos = 0

    fun parseObject(): Map<String, String?>? {
        val out = LinkedHashMap<String, String?>()
        skipWhitespace()
        if (!consume('{')) return null
        skipWhitespace()
        if (consume('}')) return finish(out)
        while (true) {
            skipWhitespace()
            val key = parseString() ?: return null
            if (out.containsKey(key)) return null
            if (key !in ALLOWED_KEYS) return null
            skipWhitespace()
            if (!consume(':')) return null
            skipWhitespace()
            val value: String? = if (peekIsNull()) {
                pos += 4
                null
            } else {
                parseString() ?: return null
            }
            out[key] = value
            skipWhitespace()
            if (consume(',')) continue
            if (consume('}')) break
            return null
        }
        return finish(out)
    }

    private fun finish(out: Map<String, String?>): Map<String, String?>? {
        // Strict: anything after the closing brace (including whitespace)
        // is trailing garbage — canonical payloads end exactly at '}'.
        return if (pos == input.length) out else null
    }

    private fun parseString(): String? {
        if (!consume('"')) return null
        val sb = StringBuilder()
        while (pos < input.length) {
            val c = input[pos++]
            when {
                c == '"' -> return sb.toString()
                c == '\\' -> {
                    if (pos >= input.length) return null
                    when (val esc = input[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            val code = parseHex4() ?: return null
                            sb.append(code.toChar())
                        }
                        else -> return null
                    }
                }
                c < ' ' -> return null
                else -> sb.append(c)
            }
        }
        return null
    }

    private fun parseHex4(): Int? {
        if (pos + 4 > input.length) return null
        var value = 0
        repeat(4) {
            val c = input[pos++]
            val digit = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> return null
            }
            value = value * 16 + digit
        }
        return value
    }

    private fun peekIsNull(): Boolean =
        input.startsWith("null", pos) &&
            (pos + 4 >= input.length || input[pos + 4] !in 'a'..'z' && input[pos + 4] !in 'A'..'Z')

    private fun consume(c: Char): Boolean {
        if (pos < input.length && input[pos] == c) {
            pos++
            return true
        }
        return false
    }

    private fun skipWhitespace() {
        while (pos < input.length && input[pos] in " \t\n\r") pos++
    }

    private companion object {
        val ALLOWED_KEYS = setOf(
            "op", "ref", "value", "keyCode", "dtmf",
            "fromRef", "toRef", "direction", "scope", "sinceRevision",
        )
    }
}

/**
 * The result of planning a request against a captured snapshot: either
 * a ready-to-execute step for the app-side semantics executor, or a
 * fail-closed rejection. Planning never throws on malformed requests.
 */
sealed class RemoteControlActionPlan {
    data object Seen : RemoteControlActionPlan()
    data class Tap(val nodeId: String) : RemoteControlActionPlan()
    data class SetText(val nodeId: String, val text: String) : RemoteControlActionPlan()
    data class KeyPress(val key: String) : RemoteControlActionPlan()
    data class Dtmf(val nodeId: String, val digit: Char) : RemoteControlActionPlan()
    data class Rejected(val reason: Reason) : RemoteControlActionPlan()

    enum class Reason {
        EMERGENCY_NUMBER,
        TARGET_NOT_FOUND,
        TARGET_NOT_CLICKABLE,
        TARGET_NOT_EDITABLE,
        INVALID_REQUEST,
        UNSUPPORTED_ACTION,
    }

    /** #502 api-schema `errorBody.code` for this reason (transport-owned mapping). */
    fun wireErrorCode(): String = when (this) {
        is Rejected -> when (reason) {
            Reason.EMERGENCY_NUMBER -> "EMERGENCY_NUMBER_BLOCKED"
            Reason.TARGET_NOT_FOUND -> "REF_NOT_FOUND"
            Reason.TARGET_NOT_CLICKABLE, Reason.TARGET_NOT_EDITABLE -> "NOT_ENABLED"
            Reason.INVALID_REQUEST -> "INVALID_PAYLOAD"
            Reason.UNSUPPORTED_ACTION -> "UNSUPPORTED_ACTION"
        }
        else -> "INTERNAL"
    }
}

/**
 * Pure planner: snapshot + request -> [RemoteControlActionPlan].
 *
 * Order is deliberate: emergency hard-block runs BEFORE any node lookup
 * (so an emergency-armed dialpad reports EMERGENCY_NUMBER even when the
 * call button is currently absent), then shape checks, then node-state
 * checks against the snapshot. The live executor re-validates against
 * the real semantics tree at dispatch time.
 *
 * Emergency rule (Steve's only #489 rule): besides the envelope guard's
 * targetNumber block, this planner also blocks (a) TEXT that would put
 * an emergency number into a field, (b) TAP on a dialpad call button
 * while the seen dialpad number field holds an emergency number — the
 * tap that would actually place the call — and (c) KEY enter while the
 * dialpad field holds an emergency number (IME Go places the call from
 * the keyboard-mode field, same path as the call buttons).
 */
object RemoteControlActionPlanner {

    /** Catalog dialpad call-button ids whose tap places a call. */
    internal val DIALPAD_CALL_BUTTON_IDS = setOf(
        "dialpad_single_pill_call_button",
        "dialpad_single_circular_call_button",
        "dialpad_dual_sim_call_button",
        "dialpad_dual_sip_audio_button",
        "dialpad_dual_sip_video_button",
        "dialpad_sip_audio_button",
        "dialpad_sip_video_button",
    )

    internal const val DIALPAD_NUMBER_FIELD_ID = "dialpad_number_textfield"

    /** T9 (non-keyboard) dialed-number display; emergency arming reads it too. */
    internal const val DIALPAD_NUMBER_DISPLAY_ID = "dialpad_number_display"

    fun plan(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): RemoteControlActionPlan {
        if (emergencyBlocked(snapshot, request)) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.EMERGENCY_NUMBER)
        }
        return when (request.kind) {
            RemoteControlActionKind.SEEN -> RemoteControlActionPlan.Seen
            RemoteControlActionKind.LONG_PRESS, RemoteControlActionKind.SWIPE ->
                RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.UNSUPPORTED_ACTION)
            RemoteControlActionKind.KEY -> {
                val key = request.key
                if (key == null || key !in REMOTE_CONTROL_KEY_ALLOWLIST) {
                    RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
                } else {
                    RemoteControlActionPlan.KeyPress(key)
                }
            }
            RemoteControlActionKind.DTMF -> planDtmf(snapshot, request)
            RemoteControlActionKind.TAP -> planTap(snapshot, request)
            RemoteControlActionKind.TEXT -> planText(snapshot, request)
        }
    }

    private fun emergencyBlocked(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): Boolean {
        if (request.kind == RemoteControlActionKind.SEEN) return false
        if (RemoteControlEnvelopeGuard.isEmergencyTarget(request.targetNumber)) return true
        // Digit-gated: unparseable letter-only text is refused only as a
        // dial TARGET (envelope layer); as field content ("abc" in a name
        // field, the T9 hint string) it must not trip the emergency block.
        if (request.kind == RemoteControlActionKind.TEXT &&
            request.text?.any { it.isDigit() } == true &&
            RemoteControlEnvelopeGuard.isEmergencyTarget(request.text)
        ) {
            return true
        }
        val dialpadArmed = request.targetId in DIALPAD_CALL_BUTTON_IDS ||
            (request.kind == RemoteControlActionKind.KEY && request.key == "enter")
        if (dialpadArmed) {
            val dialedNode = snapshot.findByTestTag(DIALPAD_NUMBER_FIELD_ID)
                ?: snapshot.findByTestTag(DIALPAD_NUMBER_DISPLAY_ID)
            // Keyboard mode exposes EditableText (value); T9 mode renders
            // the number as plain Text — both must arm the block. An
            // empty-field hint is not an emergency number, so reading
            // text as fallback is safe.
            val dialed = dialedNode?.value ?: dialedNode?.text
            if (dialed?.any { it.isDigit() } == true &&
                RemoteControlEnvelopeGuard.isEmergencyTarget(dialed)
            ) {
                return true
            }
        }
        return false
    }

    private fun planTap(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): RemoteControlActionPlan {
        val targetId = request.targetId?.takeIf { it.isNotBlank() }
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        val node = snapshot.findByTestTag(targetId) ?: snapshot.findByNodeId(targetId)
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND)
        if (!node.clickable || !node.enabled) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE)
        }
        return RemoteControlActionPlan.Tap(node.nodeId)
    }

    private fun planText(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): RemoteControlActionPlan {
        val targetId = request.targetId?.takeIf { it.isNotBlank() }
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        val text = request.text
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        val node = snapshot.findByTestTag(targetId) ?: snapshot.findByNodeId(targetId)
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND)
        if (!node.editable) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE)
        }
        return RemoteControlActionPlan.SetText(node.nodeId, text)
    }

    private fun planDtmf(
        snapshot: SeenScreenSnapshot,
        request: RemoteControlActionRequest,
    ): RemoteControlActionPlan {
        val digit = request.digit
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        if (digit !in REMOTE_CONTROL_DIGITS) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.INVALID_REQUEST)
        }
        val node = snapshot.findByTestTag(dtmfTagFor(digit))
            ?: return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_FOUND)
        if (!node.clickable || !node.enabled) {
            return RemoteControlActionPlan.Rejected(RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE)
        }
        return RemoteControlActionPlan.Dtmf(node.nodeId, digit)
    }

    /** Catalog DTMF key id for [digit] (`incall_dtmf_key_0` ... `_star`/`_hash`). */
    internal fun dtmfTagFor(digit: Char): String = when (digit) {
        '*' -> "incall_dtmf_key_star"
        '#' -> "incall_dtmf_key_hash"
        else -> "incall_dtmf_key_$digit"
    }
}

/**
 * Maps a plan + dispatch outcome onto the audit ring taxonomy
 * ([RemoteControlAuditOutcome]) 1:1, for the transport pipeline:
 * emergency refusals are REJECTED_EMERGENCY; INVALID_REQUEST and
 * UNSUPPORTED_ACTION are REJECTED_MALFORMED (gate refused before
 * dispatch); node-state refusals (not found / not clickable / not
 * editable) are REJECTED_CONFLICT (well-formed request, current screen
 * conflicts); a ready plan whose executor failed is also
 * REJECTED_CONFLICT (plan and live tree disagreed); performed/seen
 * captures are ACCEPTED.
 */
object RemoteControlActionAudit {

    fun auditOutcomeFor(plan: RemoteControlActionPlan, dispatched: Boolean): RemoteControlAuditOutcome =
        when (plan) {
            is RemoteControlActionPlan.Rejected -> when (plan.reason) {
                RemoteControlActionPlan.Reason.EMERGENCY_NUMBER ->
                    RemoteControlAuditOutcome.REJECTED_EMERGENCY
                RemoteControlActionPlan.Reason.TARGET_NOT_FOUND,
                RemoteControlActionPlan.Reason.TARGET_NOT_CLICKABLE,
                RemoteControlActionPlan.Reason.TARGET_NOT_EDITABLE ->
                    RemoteControlAuditOutcome.REJECTED_CONFLICT
                else -> RemoteControlAuditOutcome.REJECTED_MALFORMED
            }
            else -> if (dispatched) {
                RemoteControlAuditOutcome.ACCEPTED
            } else {
                RemoteControlAuditOutcome.REJECTED_CONFLICT
            }
        }
}
