package org.evensteven.remotecontrol

/**
 * Redaction boundary for the debug-only EvenSteven event stream (issue #489).
 *
 * Everything that reaches an [EvenStevenEvent.Text] or a free-text event field
 * passes through here first. The rules are deliberately lossy - a debug stream
 * must never become a second copy of personal content:
 *
 *  - phone/number-like digit spans with 4+ digits (including international and
 *    separator-grouped forms such as `+1 (555) 123-4567`) are masked to
 *    `***` + the last two digits;
 *  - `user@domain` becomes `***@***` (neither user nor domain survives);
 *  - credential-shaped fragments (`password=...`, `Bearer ...`, `api_key: ...`)
 *    and long opaque tokens are replaced with `***`;
 *  - account/line labels are emitted ONLY when they start with `Lab`
 *    (case-insensitive); anything else falls back to the non-personal line
 *    KIND (`sip`/`sim`/`cellular`);
 *  - DTMF presses carry the literal key [EvenStevenEvent.Press.DTMF_KEY], never
 *    the digit;
 *  - text is bounded to [DEFAULT_MAX_TEXT_LENGTH] characters.
 *
 * Pure JVM, no state, unit-testable without a device.
 */
object EvenStevenEventSanitizer {

    const val DEFAULT_MAX_TEXT_LENGTH: Int = 160

    /** Non-personal line kinds allowed to stand in for a suppressed label. */
    private val LINE_KINDS = setOf("sip", "sim", "cellular", "line")

    private const val MASK: String = "***"

    /**
     * A maximal number-ish span: starts and ends with a digit, with `+`,
     * spaces, parentheses, dashes, dots and slashes allowed inside. The
     * separator set is intentionally broad so grouped/international forms are
     * masked as one span instead of leaking their inner groups.
     */
    private val NUMBER_SPAN = Regex("[+]?\\d[\\d ()\\-./\\u2013]*\\d")

    private val EMAIL = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+")

    private val CREDENTIAL = Regex(
        "(?i)\\b(password|passwd|pwd|token|secret|api[_\\- ]?key|apikey|authorization|auth)" +
            "(\\s*[:=]\\s*)(\\S+)"
    )

    private val BEARER = Regex("(?i)\\bbearer\\s+[A-Za-z0-9._~+/\\-]+=*")

    /** Long opaque token-ish run (base64/hex/jwt-ish); long enough to be a credential, not prose. */
    private val LONG_TOKEN = Regex("[A-Za-z0-9+/=_-]{16,}")

    /** Masks every digit span of 4+ digits to `***` + last two digits. */
    fun maskNumbers(value: String): String = NUMBER_SPAN.replace(value) { match ->
        val digits = match.value.filter { it.isDigit() }
        if (digits.length >= 4) MASK + digits.takeLast(2) else match.value
    }

    /** Replaces every `user@domain` with `***@***`. */
    fun maskEmails(value: String): String = EMAIL.replace(value, "$MASK@$MASK")

    /**
     * Full free-text redaction: credentials, bearer tokens, long opaque
     * tokens, e-mail addresses, number spans; then truncation.
     */
    fun sanitizeText(value: String, maxLength: Int = DEFAULT_MAX_TEXT_LENGTH): String {
        var out = value.trim()
        out = CREDENTIAL.replace(out) { m -> m.groupValues[1] + m.groupValues[2] + MASK }
        out = BEARER.replace(out, "Bearer $MASK")
        out = LONG_TOKEN.replace(out, MASK)
        out = maskEmails(out)
        out = maskNumbers(out)
        return if (out.length > maxLength) out.take(maxLength) + "…" else out
    }

    /**
     * Account/line label policy: emit the label only when it starts with
     * `Lab` (case-insensitive, already masked like any other text); otherwise
     * emit only the non-personal line kind. [kind] is coerced to the allowed
     * set so arbitrary personal text can never masquerade as a kind.
     */
    fun sanitizeLineLabel(raw: String?, kind: String): String {
        val safeKind = kind.lowercase().takeIf { it in LINE_KINDS } ?: "line"
        val value = raw?.trim().orEmpty()
        return if (value.startsWith("Lab", ignoreCase = true)) sanitizeText(value) else safeKind
    }

    /** Stable catalog tag check: tags are lowercase ids; anything else is redacted. */
    fun sanitizeTag(tag: String): String =
        tag.takeIf { TAG.matches(it) } ?: "unknown"

    private val TAG = Regex("[a-z][a-z0-9_]{0,63}")
}
