package org.evensteven.smsprovider

/**
 * Pure JVM WAP/MMS PDU codec (issue #42, PDU slice).
 *
 * ZERO Android SDK dependencies. Encodes M-Send.req and decodes
 * M-Notification.ind / M-Retrieve.conf. All failures are returned as typed
 * [MmsPduDecodeError] / [MmsPduEncodeError] values; this codec NEVER throws
 * on malformed/truncated/oversized/malicious input and NEVER allocates a
 * buffer sized from an untrusted length without an explicit cap check.
 *
 * Byte layout follows the WAP-209/WAP-230 MMS encapsulation conventions used
 * by the Android MMS stack: well-known header fields encoded as short-integers
 * (high bit set), uintvar value-lengths, encoded-string-values for addresses,
 * and WSP multipart bodies (uintvar part-count + per-part headersLen/dataLen
 * uintvars + content-type + headers + data). Text parts are encoded as UTF-8.
 */
object MmsPduCodec {

    /** MMS version 1.2 encoded as short-integer (0x80 | (1<<4 | 2)). */
    const val MMS_VERSION_1_2: Int = 0x92

    // Well-known header field names (short-integer form, high bit set).
    private const val HDR_BCC: Int = 0x81
    private const val HDR_CC: Int = 0x82
    private const val HDR_CONTENT_LOCATION: Int = 0x83
    private const val HDR_CONTENT_TYPE: Int = 0x84
    private const val HDR_DATE: Int = 0x85
    private const val HDR_DELIVERY_REPORT: Int = 0x86
    private const val HDR_EXPIRY: Int = 0x88
    private const val HDR_FROM: Int = 0x89
    private const val HDR_MESSAGE_CLASS: Int = 0x8A
    private const val HDR_MESSAGE_ID: Int = 0x8B
    private const val HDR_MESSAGE_TYPE: Int = 0x8C
    private const val HDR_MMS_VERSION: Int = 0x8D
    private const val HDR_MESSAGE_SIZE: Int = 0x8E
    private const val HDR_PRIORITY: Int = 0x8F
    private const val HDR_READ_REPORT: Int = 0x90
    private const val HDR_SUBJECT: Int = 0x96
    private const val HDR_TO: Int = 0x97
    private const val HDR_TRANSACTION_ID: Int = 0x98

    // X-Mms-Message-Type values.
    private const val TYPE_M_SEND_REQ: Int = 0x80
    private const val TYPE_M_NOTIFICATION_IND: Int = 0x82
    private const val TYPE_M_RETRIEVE_CONF: Int = 0x84

    // Well-known content types.
    private const val CT_TEXT_PLAIN: Int = 0x83 // well-known 0x03 | 0x80
    private const val CT_IMAGE_GIF: Int = 0x9D  // 0x1D | 0x80
    private const val CT_IMAGE_JPEG: Int = 0x9E // 0x1E | 0x80
    private const val CT_IMAGE_PNG: Int = 0xA0  // 0x20 | 0x80
    private const val CT_MULTIPART_MIXED: Int = 0xA3 // 0x23 | 0x80
    private const val CT_MULTIPART_RELATED: Int = 0xB3 // 0x33 | 0x80

    private const val FROM_INSERT_ADDRESS_TOKEN: Int = 0x81

    // Charset codes.
    private const val CHARSET_UTF8: Int = 0x6A // IANA MIBEnum for UTF-8

    // NotifyResp.ind status
    private const val STATUS_RETRIEVED: Int = 0x81
    private const val STATUS_DEFERRED: Int = 0x83 // OMA X-Mms-Status Deferred (0x80 is Expired)
    private const val TYPE_M_NOTIFYRESP_IND: Int = 0x83

    // Hard safety caps for parsing (independent of carrier limits) to prevent OOM.
    private const val MAX_PARSE_BYTES: Int = 2 * 1024 * 1024 // 2 MiB absolute ceiling
    private const val MAX_PARSE_PARTS: Int = 200
    private const val MAX_UINTVAR_BYTES: Int = 5 // uintvar max 32-bit = 5 octets
    private const val MAX_VALUE_LENGTH_OCTETS: Int = 5

    /** Typed encode failure. Never carries payload bytes. */
    sealed interface MmsPduEncodeError {
        data object NoRecipients : MmsPduEncodeError
        data object NoParts : MmsPduEncodeError
        data object MessageTooLarge : MmsPduEncodeError
        data object PartTooLarge : MmsPduEncodeError
        data object TooManyParts : MmsPduEncodeError
        data object InvalidHeader : MmsPduEncodeError
        data object InvalidPart : MmsPduEncodeError
    }

    /** Typed decode failure. Never carries raw bytes or exception messages. */
    sealed interface MmsPduDecodeError {
        data object Truncated : MmsPduDecodeError
        data object Malformed : MmsPduDecodeError
        data object UnsupportedMessageType : MmsPduDecodeError
        data object Oversized : MmsPduDecodeError
        data object InvalidLength : MmsPduDecodeError
        data object InvalidHeader : MmsPduDecodeError
    }

    sealed interface MmsEncodeResult {
        data class Ok(val bytes: ByteArray) : MmsEncodeResult {
            override fun equals(other: Any?): Boolean =
                other is Ok && bytes.contentEquals(other.bytes)
            override fun hashCode(): Int = bytes.contentHashCode()
            override fun toString(): String = "Ok(size=${bytes.size})"
        }
        data class Err(val error: MmsPduEncodeError) : MmsEncodeResult
    }

    sealed interface MmsDecodeResult<out T> {
        data class Ok<T>(val value: T) : MmsDecodeResult<T>
        data class Err(val error: MmsPduDecodeError) : MmsDecodeResult<Nothing>
    }

    /** Decoded M-Notification.ind (compact, no-leak toString). */
    data class NotificationInd(
        val transactionId: String,
        val contentLocation: String,
        val messageSize: Long?,
        val expirySeconds: Long?,
        val from: String?,
        val subject: String?,
        val version: Int = MMS_VERSION_1_2,
    ) {
        override fun toString(): String =
            "NotificationInd(transactionIdPresent=${transactionId.isNotEmpty()}, " +
                "contentLocationPresent=${contentLocation.isNotEmpty()}, " +
                "messageSize=$messageSize, expirySeconds=$expirySeconds, " +
                "fromPresent=${from != null}, subjectPresent=${subject != null}, " +
                "version=$version)"
    }

    /** One decoded body part. [data] is owned (copied on decode). */
    data class DecodedPart(
        val contentType: String,
        val name: String? = null,
        val contentId: String? = null,
        val data: ByteArray,
    ) {
        override fun equals(other: Any?): Boolean =
            other is DecodedPart && contentType == other.contentType &&
                name == other.name && contentId == other.contentId &&
                data.contentEquals(other.data)
        override fun hashCode(): Int =
            listOf(contentType, name, contentId, data.contentHashCode()).hashCode()
        override fun toString(): String =
            "DecodedPart(contentType=$contentType, namePresent=${name != null}, " +
                "contentIdPresent=${contentId != null}, dataSize=${data.size})"
    }

    /** Decoded M-Retrieve.conf. */
    data class RetrieveConf(
        val transactionId: String?,
        val messageId: String?,
        val from: String?,
        val to: List<String>,
        val cc: List<String>,
        val dateSeconds: Long?,
        val subject: String?,
        val parts: List<DecodedPart>,
        val version: Int = MMS_VERSION_1_2,
    ) {
        override fun toString(): String =
            "RetrieveConf(transactionIdPresent=${transactionId != null}, " +
                "messageIdPresent=${messageId != null}, fromPresent=${from != null}, " +
                "toCount=${to.size}, ccCount=${cc.size}, dateSeconds=$dateSeconds, " +
                "subjectPresent=${subject != null}, partCount=${parts.size}, version=$version)"
    }

    /** Input for encoding a text part. */
    data class TextPartInput(val text: String, val name: String? = "text.txt", val contentId: String? = "<text>") {
        override fun toString(): String =
            "TextPartInput(textSize=${text.length}, namePresent=${name != null}, contentIdPresent=${contentId != null})"
    }

    /** Input for encoding a binary attachment part. */
    data class AttachmentPartInput(
        val contentType: String,
        val data: ByteArray,
        val name: String? = null,
        val contentId: String? = null,
    ) {
        override fun toString(): String =
            "AttachmentPartInput(contentType=$contentType, dataSize=${data.size}, " +
                "namePresent=${name != null}, contentIdPresent=${contentId != null})"
    }

    /** Input for M-Send.req encoding. */
    data class SendReq(
        val transactionId: String,
        val from: String? = null,
        val to: List<String>,
        val cc: List<String> = emptyList(),
        val subject: String? = null,
        val text: TextPartInput? = null,
        val attachments: List<AttachmentPartInput> = emptyList(),
        val deliveryReport: Boolean = false,
        val readReport: Boolean = false,
    ) {
        override fun toString(): String =
            "SendReq(transactionIdPresent=${transactionId.isNotEmpty()}, fromPresent=${from != null}, " +
                "toCount=${to.size}, ccCount=${cc.size}, subjectPresent=${subject != null}, " +
                "textPresent=${text != null}, attachmentCount=${attachments.size}, " +
                "deliveryReport=$deliveryReport, readReport=$readReport)"
    }

    /**
     * Encode an M-Send.req PDU. Enforces [maxMessageBytes] as a hard cap on the
     * final encoded size. Returns typed error on any invalid input or overflow.
     */
    fun encodeSendReq(req: SendReq, maxMessageBytes: Long): MmsEncodeResult {
        if (req.transactionId.isBlank()) return MmsEncodeResult.Err(MmsPduEncodeError.InvalidHeader)
        if (req.to.isEmpty() && req.cc.isEmpty()) return MmsEncodeResult.Err(MmsPduEncodeError.NoRecipients)
        if (req.to.any { it.isBlank() } || req.cc.any { it.isBlank() }) {
            return MmsEncodeResult.Err(MmsPduEncodeError.InvalidHeader)
        }
        val partsCount = (if (req.text != null) 1 else 0) + req.attachments.size
        if (partsCount == 0) return MmsEncodeResult.Err(MmsPduEncodeError.NoParts)
        if (partsCount > MAX_PARSE_PARTS) return MmsEncodeResult.Err(MmsPduEncodeError.TooManyParts)
        for (a in req.attachments) {
            if (a.contentType.isBlank() || a.data.size.toLong() > maxMessageBytes) {
                return MmsEncodeResult.Err(MmsPduEncodeError.InvalidPart)
            }
        }
        if (maxMessageBytes <= 0 || maxMessageBytes > MAX_PARSE_BYTES.toLong()) {
            return MmsEncodeResult.Err(MmsPduEncodeError.MessageTooLarge)
        }

        return try {
            val out = ByteArrayBuilder()
            // Header: Message-Type, Transaction-Id, MMS-Version, Date(optional omitted), From, To/Cc, Subject, Delivery/Read report, Content-Type
            out.writeByte(HDR_MESSAGE_TYPE)
            out.writeByte(TYPE_M_SEND_REQ)
            out.writeByte(HDR_TRANSACTION_ID)
            out.writeTextString(req.transactionId)
            out.writeByte(HDR_MMS_VERSION)
            out.writeByte(MMS_VERSION_1_2)
            // From: insert-address-token or address-present + encoded-string-value
            out.writeByte(HDR_FROM)
            if (req.from.isNullOrBlank()) {
                out.writeValueLength(1)
                out.writeByte(FROM_INSERT_ADDRESS_TOKEN)
            } else {
                val addr = encodeEncodedStringValue(normalizeAddressForEncode(req.from))
                // address-present-token + encoded-string-value
                out.writeValueLength(1 + addr.size)
                out.writeByte(0x80) // address-present-token
                out.writeBytes(addr)
            }
            for (to in req.to) {
                out.writeByte(HDR_TO)
                out.writeEncodedStringValue(normalizeAddressForEncode(to))
            }
            for (cc in req.cc) {
                out.writeByte(HDR_CC)
                out.writeEncodedStringValue(normalizeAddressForEncode(cc))
            }
            if (!req.subject.isNullOrBlank()) {
                out.writeByte(HDR_SUBJECT)
                out.writeEncodedStringValue(req.subject)
            }
            if (req.deliveryReport) {
                out.writeByte(HDR_DELIVERY_REPORT)
                out.writeByte(0x80) // Yes
            }
            if (req.readReport) {
                out.writeByte(HDR_READ_REPORT)
                out.writeByte(0x80) // Yes
            }

            val body = encodeMultipartBody(req.text, req.attachments)
                ?: return MmsEncodeResult.Err(MmsPduEncodeError.InvalidPart)

            // Content-Type header: value-length + content-type-value (well-known or string) + params
            val ct = if (req.attachments.isEmpty()) CT_MULTIPART_MIXED else CT_MULTIPART_RELATED
            val ctParams = ByteArrayBuilder()
            // start parameter <type-field> = "application/smil" not required for our simple case;
            // include boundary-like param not needed for WSP uintvar form. We just encode type.
            val ctValue = ByteArrayBuilder()
            // ct is already a well-known short-integer (high bit set)
            ctValue.writeByte(ct)
            // Mms multipart params: type parameter (0x89) is optional; omit for simplicity.
            ctValue.writeBytes(ctParams.toByteArray())
            val ctBytes = ctValue.toByteArray()

            out.writeByte(HDR_CONTENT_TYPE)
            out.writeValueLength(ctBytes.size)
            out.writeBytes(ctBytes)
            out.writeBytes(body)

            val result = out.toByteArray()
            if (result.size.toLong() > maxMessageBytes) {
                MmsEncodeResult.Err(MmsPduEncodeError.MessageTooLarge)
            } else {
                MmsEncodeResult.Ok(result)
            }
        } catch (_: IllegalArgumentException) {
            MmsEncodeResult.Err(MmsPduEncodeError.InvalidHeader)
        } catch (_: ArithmeticException) {
            MmsEncodeResult.Err(MmsPduEncodeError.MessageTooLarge)
        }
    }

    /**
     * Encode an M-NotifyResp.ind PDU (retrieved acknowledgement).
     * Wire: 8C 83 98 <tid text-string> 8D 92 95 <81 Retrieved if retrieved else 83 Deferred>.
     */
    fun encodeNotifyRespInd(transactionId: String, retrieved: Boolean = true): MmsEncodeResult {
        if (transactionId.isBlank()) return MmsEncodeResult.Err(MmsPduEncodeError.InvalidHeader)
        return try {
            val out = ByteArrayBuilder()
            out.writeByte(HDR_MESSAGE_TYPE)
            out.writeByte(TYPE_M_NOTIFYRESP_IND)
            out.writeByte(HDR_TRANSACTION_ID)
            out.writeTextString(transactionId)
            out.writeByte(HDR_MMS_VERSION)
            out.writeByte(MMS_VERSION_1_2)
            out.writeByte(0x95) // X-Mms-Status
            out.writeByte(if (retrieved) STATUS_RETRIEVED else STATUS_DEFERRED)
            MmsEncodeResult.Ok(out.toByteArray())
        } catch (_: IllegalArgumentException) {
            MmsEncodeResult.Err(MmsPduEncodeError.InvalidHeader)
        }
    }

    /**
     * Decode an M-Notification.ind PDU. Fail-closed on any malformed input.
     * [maxBytes] caps both input size and any declared lengths.
     */
    fun decodeNotificationInd(bytes: ByteArray, maxBytes: Int = MAX_PARSE_BYTES): MmsDecodeResult<NotificationInd> {
        if (bytes.isEmpty()) return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
        if (bytes.size > maxBytes || bytes.size > MAX_PARSE_BYTES) {
            return MmsDecodeResult.Err(MmsPduDecodeError.Oversized)
        }
        val r = Reader(bytes)
        val type = readMessageType(r) ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
        if (type != TYPE_M_NOTIFICATION_IND) {
            return MmsDecodeResult.Err(MmsPduDecodeError.UnsupportedMessageType)
        }
        var transactionId: String? = null
        var contentLocation: String? = null
        var messageSize: Long? = null
        var expirySeconds: Long? = null
        var from: String? = null
        var subject: String? = null
        var version: Int = MMS_VERSION_1_2

        while (r.hasRemaining()) {
            val field = r.readByte() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
            val f = field.toInt() and 0xFF
            if ((f and 0x80) == 0) {
                // Extension-header name (text-string) or unknown field-name encoding.
                // Rewind and read text-string name, then skip its value per WSP rule.
                r.pos -= 1
                val name = r.readTextString() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                if (name.isEmpty()) return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                if (!r.skipWspValue(MAX_PARSE_BYTES)) {
                    return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                continue
            }
            when (f) {
                HDR_MMS_VERSION -> {
                    val v = r.readByte() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                    version = v.toInt() and 0xFF
                }
                HDR_TRANSACTION_ID -> {
                    transactionId = r.readTextString() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                HDR_CONTENT_LOCATION -> {
                    contentLocation = r.readTextString() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                HDR_MESSAGE_SIZE -> {
                    messageSize = r.readLongInteger() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    if (messageSize < 0) return MmsDecodeResult.Err(MmsPduDecodeError.InvalidLength)
                }
                HDR_EXPIRY -> {
                    val len = r.readValueLength() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    if (!r.canRead(len)) return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                    expirySeconds = decodeExpiry(r, len)
                        ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                HDR_FROM -> {
                    val len = r.readValueLength() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    if (!r.canRead(len)) return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                    val fv = decodeFrom(r, len) ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    from = normalizeAddressFromDecode(fv).ifEmpty { null }
                }
                HDR_SUBJECT -> {
                    subject = r.readEncodedStringValue() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                HDR_MESSAGE_CLASS, HDR_PRIORITY, HDR_DELIVERY_REPORT -> {
                    // short-integer value
                    if (r.readByte() == null) return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                }
                else -> {
                    // Unknown well-known header: skip by WSP value rule (fail-closed on truncation/oversize).
                    if (!r.skipWspValue(MAX_PARSE_BYTES)) {
                        return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    }
                }
            }
        }

        val tid = transactionId ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
        val loc = contentLocation ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
        return MmsDecodeResult.Ok(
            NotificationInd(
                transactionId = tid,
                contentLocation = loc,
                messageSize = messageSize,
                expirySeconds = expirySeconds,
                from = from,
                subject = subject,
                version = version,
            ),
        )
    }

    /**
     * Decode an M-Retrieve.conf PDU (headers + multipart body).
     * Fail-closed on malformed/truncated/oversized/negative-length input.
     */
    fun decodeRetrieveConf(bytes: ByteArray, maxBytes: Int = MAX_PARSE_BYTES): MmsDecodeResult<RetrieveConf> {
        if (bytes.isEmpty()) return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
        if (bytes.size > maxBytes || bytes.size > MAX_PARSE_BYTES) {
            return MmsDecodeResult.Err(MmsPduDecodeError.Oversized)
        }
        val r = Reader(bytes)
        val type = readMessageType(r) ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
        if (type != TYPE_M_RETRIEVE_CONF) {
            return MmsDecodeResult.Err(MmsPduDecodeError.UnsupportedMessageType)
        }

        var transactionId: String? = null
        var messageId: String? = null
        var from: String? = null
        val to = mutableListOf<String>()
        val cc = mutableListOf<String>()
        var dateSeconds: Long? = null
        var subject: String? = null
        var version: Int = MMS_VERSION_1_2
        var contentTypeSeen = false

        // Read headers until we hit Content-Type (which signals body follows per WSP layout).
        while (r.hasRemaining()) {
            val field = r.readByte() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
            val f = field.toInt() and 0xFF
            if ((f and 0x80) == 0) {
                // Extension-header name (text-string) - skip name + value.
                r.pos -= 1
                val name = r.readTextString() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                if (name.isEmpty()) return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                if (!r.skipWspValue(MAX_PARSE_BYTES)) {
                    return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                continue
            }
            if (f == HDR_CONTENT_TYPE) {
                // Content-type-value = Constrained-media (short-int or text-string, no
                // params) | Content-general-form (value-length media *params). WAP-230.
                val first = r.peekByte()?.toInt()?.and(0xFF) ?: return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                when {
                    first >= 0x80 -> r.readByte() // bare short-integer media type
                    first <= 31 -> { // general form: value-length + media + params
                        val len = r.readValueLength() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                        if (!r.canRead(len)) return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                        if (!r.skip(len)) return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                    }
                    else -> r.readTextString() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                contentTypeSeen = true
                break
            }
            when (f) {
                HDR_MMS_VERSION -> {
                    val v = r.readByte() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                    version = v.toInt() and 0xFF
                }
                HDR_TRANSACTION_ID -> {
                    transactionId = r.readTextString() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                HDR_MESSAGE_ID -> {
                    messageId = r.readTextString() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                HDR_FROM -> {
                    val len = r.readValueLength() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    if (!r.canRead(len)) return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                    val fv = decodeFrom(r, len) ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    from = normalizeAddressFromDecode(fv).ifEmpty { null }
                }
                HDR_TO -> {
                    val v = r.readEncodedStringValue() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    val n = normalizeAddressFromDecode(v)
                    if (n.isNotBlank()) to.add(n)
                }
                HDR_CC -> {
                    val v = r.readEncodedStringValue() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    val n = normalizeAddressFromDecode(v)
                    if (n.isNotBlank()) cc.add(n)
                }
                HDR_DATE -> {
                    dateSeconds = r.readLongInteger() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    if (dateSeconds < 0) return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                HDR_SUBJECT -> {
                    subject = r.readEncodedStringValue() ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                }
                HDR_DELIVERY_REPORT, HDR_READ_REPORT, HDR_PRIORITY, HDR_MESSAGE_CLASS -> {
                    if (r.readByte() == null) return MmsDecodeResult.Err(MmsPduDecodeError.Truncated)
                }
                else -> {
                    // Unknown well-known header: skip by WSP value rule (fail-closed on truncation/oversize).
                    if (!r.skipWspValue(MAX_PARSE_BYTES)) {
                        return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
                    }
                }
            }
        }

        if (!contentTypeSeen) return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)
        val parts = decodeMultipartBody(r, maxBytes)
            ?: return MmsDecodeResult.Err(MmsPduDecodeError.Malformed)

        return MmsDecodeResult.Ok(
            RetrieveConf(
                transactionId = transactionId,
                messageId = messageId,
                from = from,
                to = to,
                cc = cc,
                dateSeconds = dateSeconds,
                subject = subject,
                parts = parts,
                version = version,
            ),
        )
    }

    // -------------------- multipart encoding/decoding --------------------

    private fun encodeMultipartBody(
        text: TextPartInput?,
        attachments: List<AttachmentPartInput>,
    ): ByteArray? {
        val parts = mutableListOf<Pair<ByteArray, ByteArray>>() // (headers, data)
        if (text != null) {
            val data = text.text.toByteArray(Charsets.UTF_8)
            val headers = buildPartHeaders("text/plain", text.name, text.contentId)
            parts.add(headers to data)
        }
        for (a in attachments) {
            val ct = a.contentType.trim().lowercase()
            val headers = buildPartHeaders(ct, a.name, a.contentId)
            parts.add(headers to a.data.copyOf())
        }
        val out = ByteArrayBuilder()
        out.writeUintVar(parts.size.toLong())
        for ((headers, data) in parts) {
            out.writeUintVar(headers.size.toLong())
            out.writeUintVar(data.size.toLong())
            out.writeBytes(headers)
            out.writeBytes(data)
        }
        return out.toByteArray()
    }

    private fun wellKnownContentType(ctLower: String): Int? = when (ctLower) {
        "text/plain" -> CT_TEXT_PLAIN
        "image/gif" -> CT_IMAGE_GIF
        "image/jpeg" -> CT_IMAGE_JPEG
        "image/png" -> CT_IMAGE_PNG
        "application/vnd.wap.multipart.mixed" -> CT_MULTIPART_MIXED
        "application/vnd.wap.multipart.related" -> CT_MULTIPART_RELATED
        else -> null
    }

    private fun buildPartHeaders(contentType: String, name: String?, contentId: String?): ByteArray {
        val h = ByteArrayBuilder()
        val ctLower = contentType.lowercase()
        // General form: value-length ; media-type ; parameter*
        val ctField = ByteArrayBuilder()
        val wellKnown = wellKnownContentType(ctLower)
        if (wellKnown != null) {
            ctField.writeByte(wellKnown) // short-integer well-known media
        } else {
            ctField.writeTextString(ctLower)
        }
        // Parameters inside the content-type value-length.
        // Name parameter (0x85) for any named part.
        if (!name.isNullOrBlank()) {
            ctField.writeByte(0x85)
            ctField.writeTextString(name)
        }
        // Charset parameter (0x81 = charset) for text parts: UTF-8 (MIBEnum 106 = 0x6A, as short-int 0xEA).
        if (ctLower.startsWith("text/")) {
            ctField.writeByte(0x81) // charset parameter
            ctField.writeByte(0xEA) // UTF-8 as well-known-charset short-integer (106|0x80)
        }
        val ctBytes = ctField.toByteArray()
        h.writeValueLength(ctBytes.size)
        h.writeBytes(ctBytes)

        if (!contentId.isNullOrBlank()) {
            // Content-Id (0xC0) quoted-string
            h.writeByte(0xC0)
            h.writeQuotedString(contentId)
        }
        // Content-Location (0x8E) could carry name; skip to keep simple.
        return h.toByteArray()
    }

    private fun decodeMultipartBody(r: Reader, maxBytes: Int): List<DecodedPart>? {
        val nParts = r.readUintVar() ?: return null
        if (nParts < 0 || nParts > MAX_PARSE_PARTS.toLong()) return null
        val count = nParts.toInt()
        val parts = ArrayList<DecodedPart>(count)
        for (i in 0 until count) {
            if (!r.hasRemaining()) return null
            val headersLen = r.readUintVar() ?: return null
            val dataLen = r.readUintVar() ?: return null
            if (headersLen < 0 || dataLen < 0) return null
            if (headersLen > maxBytes.toLong() || dataLen > maxBytes.toLong()) return null
            if (!r.canRead(headersLen.toInt())) return null
            if (!r.canRead(dataLen.toInt())) return null
            // Guard combined overflow
            val total = headersLen + dataLen
            if (total < 0 || total > (r.remaining().toLong())) return null

            val headersStart = r.pos
            val headersEnd = headersStart + headersLen.toInt()
            r.ctLimit = -1
            val contentType = readContentTypeValue(r, headersEnd) ?: return null
            // skip any remaining part headers (name/content-id) - best effort parse
            var partName: String? = null
            var partContentId: String? = null

            fun parseParam(limit: Int): Boolean {
                if (r.pos >= limit) return true
                val b = r.peekByte() ?: return false
                val v = b.toInt() and 0xFF
                if (v == 0xC0) { // Content-Id
                    r.readByte()
                    partContentId = r.readQuotedString() ?: r.readTextString() ?: return false
                    return true
                } else if (v == 0x8E) { // Content-Location
                    r.readByte()
                    val loc = r.readTextString() ?: return false
                    if (partName == null) partName = loc
                    return true
                } else if (v == 0x85 || v == 0x86) { // Name / Filename param
                    r.readByte()
                    partName = r.readTextString() ?: return false
                    return true
                } else if (v == 0x81) { // Charset param
                    r.readByte()
                    // value is integer (short-int or long-int) - skip by WSP rule
                    return r.skipWspValue(limit - r.pos)
                } else if ((v and 0x80) != 0) {
                    // Unknown well-known param: skip param token + its value by WSP rule.
                    r.readByte() // consume the well-known param name token
                    return r.skipWspValue(limit - r.pos)
                } else {
                    // Token-text param name followed by value
                    val paramName = r.readTextString() ?: return false
                    if (paramName.isEmpty()) return false
                    // read value (text-string or quoted-string or short-int) - use WSP rule tolerant
                    val pv = r.peekByte() ?: return false
                    val pvv = pv.toInt() and 0xFF
                    val paramVal: String? = when {
                        pvv == 0 -> { r.readByte(); "" }
                        pvv >= 0x80 -> { r.readByte(); ((pvv and 0x7F).toString()) }
                        pvv == 127 -> r.readQuotedString()
                        pvv >= 32 -> r.readTextString()
                        pvv == 31 -> {
                            // length-quoted value: read raw bytes as best-effort; treat as opaque skip
                            // but better to skip via skipWspValue
                            // rewind? no - we haven't consumed. use skipWspValue
                            null
                        }
                        else -> {
                            // small value-length as value - unusual for param value; skip by wsp rule
                            null
                        }
                    }
                    if (paramVal == null) {
                        // fall back to generic skip
                        return r.skipWspValue(limit - r.pos)
                    }
                    val pn = paramName.lowercase()
                    if ((pn == "name" || pn == "filename") && partName == null) partName = paramVal
                    return true
                }
            }

            // If general form, first parse ct params inside ctLimit, then part headers up to headersEnd.
            val ctEndLimit = r.ctLimit
            if (ctEndLimit >= 0) {
                while (r.pos < ctEndLimit) {
                    if (!parseParam(ctEndLimit)) return null
                }
                if (r.pos != ctEndLimit) {
                    if (!r.skip(ctEndLimit - r.pos)) return null
                }
            }
            // Parse remaining part headers (e.g. Content-Id) up to headersEnd
            while (r.pos < headersEnd) {
                if (!parseParam(headersEnd)) return null
            }
            // Ensure we are exactly at headersEnd
            if (r.pos != headersEnd) {
                if (!r.skip(headersEnd - r.pos)) return null
            }
            // Read data
            val data = r.readBytes(dataLen.toInt()) ?: return null
            parts.add(DecodedPart(contentType = contentType, name = partName, contentId = partContentId, data = data))
        }
        if (r.hasRemaining()) {
            // trailing bytes are suspicious; fail closed
            return null
        }
        return parts
    }

    private fun readContentTypeValue(r: Reader, headersEnd: Int): String? {
        val b = r.peekByte() ?: return null
        val v = b.toInt() and 0xFF
        // General form: first byte is value-length (0..30) or length-quote (31)
        // meaning content-type + params are packed into that length.
        // Tolerant legacy: bare short-int media (>=128) or bare text-string media (32..127 that is not a length).
        if (v <= 31) {
            // value-length form (general form)
            val len = r.readValueLength() ?: return null
            if (len <= 0) return null
            if (!r.canRead(len)) return null
            val ctEnd = r.pos + len
            if (ctEnd > headersEnd) return null
            val media = readMediaType(r, ctEnd) ?: return null
            // Skip/parse params within ctEnd (name/charset etc.) best-effort bounded by ctEnd.
            // Remaining params are consumed by caller's header scan; but they are inside ct value-length.
            // We must advance to ctEnd here; caller will parse remaining headers after ctEnd.
            // However our caller expects to scan name/content-id after content type in the headers area.
            // To preserve name extraction: parse name/charset params here and stash? Simpler: leave r.pos
            // at ctEnd and also extract name by scanning was done by caller; caller currently scans after.
            // We'll store nothing here; caller will not see name inside ct value. Instead, we pre-scan
            // params here for name and reposition? Easier: parse params here and return via a wrapper.
            // But to keep signature, just skip to ctEnd; name inside content-type general form will be
            // handled by scanning params inside this range.
            // So: we should NOT skip blindly; we should let caller scan. That means we need to return
            // ctEnd info. Simpler approach: read params here into a side channel is not possible with this sig.
            // Adjust: move param scan into this function by returning a pair isn't possible.
            // Instead: read media, then set a marker by NOT advancing past params — but ctEnd bounds them.
            // We'll handle by: do not advance to ctEnd; let caller's param scan run but it must stop at ctEnd
            // AND also at headersEnd. We signal ctEnd via a thread-local? No.
            // Simplest: parse media + params here, store name in a field on Reader? No.
            // Pragmatic: set r.ctLimit = ctEnd (add field) and have caller respect it.
            r.ctLimit = ctEnd
            return media
        }
        // Tolerant legacy bare forms:
        return if (v >= 0x80) {
            // well-known media in short-integer form (bare)
            r.readByte()
            wellKnownMediaToString(v)
        } else {
            // bare text-string content type (legacy)
            val s = r.readTextString() ?: return null
            if (s.isBlank()) return null
            s.lowercase()
        }
    }

    private fun readMediaType(r: Reader, limit: Int): String? {
        val b = r.peekByte() ?: return null
        val v = b.toInt() and 0xFF
        return if (v >= 0x80) {
            r.readByte()
            wellKnownMediaToString(v)
        } else {
            val s = r.readTextString() ?: return null
            if (r.pos > limit) return null
            s.ifBlank { return null }.lowercase()
        }
    }

    private fun wellKnownMediaToString(v: Int): String = when (v) {
        CT_TEXT_PLAIN -> "text/plain"
        CT_IMAGE_GIF -> "image/gif"
        CT_IMAGE_JPEG -> "image/jpeg"
        CT_IMAGE_PNG -> "image/png"
        CT_MULTIPART_MIXED -> "application/vnd.wap.multipart.mixed"
        CT_MULTIPART_RELATED -> "application/vnd.wap.multipart.related"
        else -> "application/octet-stream" // unknown but safe fallback
    }

    // -------------------- field-level helpers --------------------

    private fun readMessageType(r: Reader): Int? {
        val b1 = r.readByte() ?: return null
        if ((b1.toInt() and 0xFF) != HDR_MESSAGE_TYPE) return null
        val b2 = r.readByte() ?: return null
        return b2.toInt() and 0xFF
    }

    private fun normalizeAddressForEncode(addr: String): String {
        val trimmed = addr.trim()
        // E-mail addresses are not PLMN phone numbers; leave them untagged (AOSP does the same).
        if ('@' in trimmed) return trimmed
        // append /TYPE=PLMN if no /TYPE= suffix (case-insensitive)
        val idx = trimmed.lastIndexOf('/')
        if (idx >= 0) {
            val suffix = trimmed.substring(idx + 1)
            if (suffix.startsWith("TYPE=", ignoreCase = true)) return trimmed
        }
        return "$trimmed/TYPE=PLMN"
    }

    private fun normalizeAddressFromDecode(addr: String): String {
        val trimmed = addr.trim()
        val idx = trimmed.lastIndexOf('/')
        if (idx >= 0) {
            val suffix = trimmed.substring(idx + 1)
            if (suffix.startsWith("TYPE=", ignoreCase = true)) {
                return trimmed.substring(0, idx)
            }
        }
        return trimmed
    }

    private fun encodeEncodedStringValue(text: String): ByteArray {
        val out = ByteArrayBuilder()
        out.writeEncodedStringValue(text)
        return out.toByteArray()
    }

    private fun decodeExpiry(r: Reader, len: Int): Long? {
        if (len <= 0) return null
        val start = r.pos
        val token = r.readByte() ?: return null
        val t = token.toInt() and 0xFF
        // 0x80 = absolute, 0x81 = relative; both followed by long-integer (delta-seconds/value).
        // Reject any other token (including 0x82) fail-closed.
        val seconds = when (t) {
            0x80, 0x81 -> r.readLongInteger()
            else -> null
        } ?: return null
        // consume any remaining bytes of the value-length (be strict: should be exact)
        val consumed = r.pos - start
        if (consumed != len) return null
        if (seconds < 0) return null
        return seconds
    }

    /**
     * Decodes From value. Returns null on parse error; returns "" for insert-address-token
     * (meaning sender not included / absent). Caller maps "" to null.
     */
    private fun decodeFrom(r: Reader, len: Int): String? {
        if (len <= 0) return null
        val start = r.pos
        val first = r.peekByte() ?: return null
        val v = first.toInt() and 0xFF
        val result: String = when (v) {
            FROM_INSERT_ADDRESS_TOKEN -> {
                r.readByte() // consume token
                "" // insert-address-token means sender not included
            }
            0x80 -> { // address-present-token
                r.readByte()
                r.readEncodedStringValue() ?: return null
            }
            else -> {
                // Some encoders put encoded-string-value directly (no token)
                r.readEncodedStringValue() ?: return null
            }
        }
        val consumed = r.pos - start
        if (consumed != len) return null
        return result
    }

    // -------------------- low-level reader/writer --------------------

    private class Reader(val buf: ByteArray) {
        var pos: Int = 0
        var ctLimit: Int = -1
        fun hasRemaining(): Boolean = pos < buf.size
        fun remaining(): Int = buf.size - pos
        fun canRead(n: Int): Boolean = n >= 0 && pos <= buf.size - n
        fun peekByte(): Byte? = if (pos < buf.size) buf[pos] else null
        fun readByte(): Byte? {
            if (pos >= buf.size) return null
            return buf[pos++]
        }
        fun readBytes(n: Int): ByteArray? {
            if (n < 0 || !canRead(n)) return null
            val out = buf.copyOfRange(pos, pos + n)
            pos += n
            return out
        }
        fun skip(n: Int): Boolean {
            if (n < 0 || !canRead(n)) return false
            pos += n
            return true
        }

        /**
         * Skip a WSP value based on next byte:
         * <31 => value-length + bytes; 31 => uintvar length + bytes;
         * 32..127 => text-string; >=128 => exactly one byte.
         * Returns false on truncation/malformed/oversize.
         */
        fun skipWspValue(maxBytes: Int): Boolean {
            val b = peekByte() ?: return false
            val v = b.toInt() and 0xFF
            return when {
                v < 31 -> {
                    readByte() // length
                    if (v > remaining()) return false
                    if (v > maxBytes) return false
                    skip(v)
                }
                v == 31 -> {
                    readByte() // quote
                    val len = readUintVar() ?: return false
                    if (len < 0 || len > remaining().toLong() || len > maxBytes.toLong()) return false
                    skip(len.toInt())
                }
                v <= 127 -> {
                    // text-string (includes quote 127 case as start of quoted-string? 127 is > 31 and <=127)
                    // quoted-string starts with 127 then text-string; readQuotedString handles it.
                    val s = readQuotedString() ?: return false
                    // length already consumed by readQuotedString; just ensure not absurd (it was bounded by buffer)
                    s.length <= maxBytes
                }
                else -> {
                    // >=128: exactly one byte (short-integer / well-known octet)
                    readByte() != null
                }
            }
        }

        fun readUintVar(): Long? {
            var result = 0L
            var count = 0
            while (count < MAX_UINTVAR_BYTES) {
                val b = readByte() ?: return null
                count++
                result = (result shl 7) or ((b.toInt() and 0x7F).toLong())
                if ((b.toInt() and 0x80) == 0) {
                    if (result < 0) return null
                    return result
                }
            }
            return null // too long / malformed
        }

        fun readValueLength(): Int? {
            val first = peekByte() ?: return null
            val v = first.toInt() and 0xFF
            return if (v < 31) {
                readByte()
                v
            } else if (v == 31) {
                readByte()
                val len = readUintVar() ?: return null
                if (len < 0 || len > Int.MAX_VALUE.toLong()) return null
                len.toInt()
            } else {
                // 31 < v < 128 is not a valid value-length first byte in this encoding
                null
            }
        }

        fun readTextString(): String? {
            val start = pos
            while (pos < buf.size) {
                val b = buf[pos++]
                if (b.toInt() == 0) {
                    val end = pos - 1
                    if (end == start) return ""
                    return try {
                        String(buf, start, end - start, Charsets.UTF_8)
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            return null // no terminator
        }

        fun readQuotedString(): String? {
            val first = peekByte() ?: return null
            if ((first.toInt() and 0xFF) == 127) {
                readByte() // consume quote
            }
            // then read as text-string
            return readTextString()
        }

        fun readEncodedStringValue(): String? {
            // Either text-string (quote + text + NUL) or value-length + charset + text-bytes
            val first = peekByte() ?: return null
            val fv = first.toInt() and 0xFF
            // Heuristic: if it looks like a value-length leading into charset encoding, handle.
            // Text-string starts with a char or quote (127). A leading length-quote (31)
            // or small length followed by charset would indicate charset-encoded form.
            // But encoded-string-value is ambiguous in isolation; we use the safe rule:
            // if first is 0x7F (quote) or a printable-ish/text byte (not a length marker pattern
            // that would be a small value-length for charset+bytes) treat as text-string.
            // In practice: try text-string when first is 127 or >= 32 or 0x00.
            // Value-length form: first is 0..30 or 31 (length quote). Distinguish by checking
            // if treating as value-length gives a plausible charset-prefixed buffer.
            if (fv == 127) {
                return readQuotedString()
            }
            if (fv == 0) {
                readByte(); return ""
            }
            // If first byte is a length-quote (31) or a small integer that could be a value-length,
            // peek ahead: value-length form is: value-length ; charset ; text-bytes-without-nul
            // text-string form is: bytes... NUL
            // We detect value-length+charset form by trying to see if the bytes at [pos+lenField..pos+lenField+len)
            // look like charset(0x6A=utf8) followed by non-nul-terminated string.
            // Value-length form (first byte <31 or 31): Char-set IntegerValue + Text-string,
            // bounded by the declared length. Any legal Char-set is consumed within those
            // bounds - rewind-to-text-string here would desync into following headers.
            val save = pos
            val maybeLen = readValueLength()
            if (maybeLen != null && maybeLen > 0 && canRead(maybeLen)) {
                return rReadCharsetEncoded(this, maybeLen)
            }
            pos = save
            // Fallback: text-string
            return readTextString()
        }

        fun readLongInteger(): Long? {
            val len = peekByte() ?: return null
            val n = len.toInt() and 0xFF
            // long-integer is short-length (1-30) followed by n bytes, or length-quote form not used.
            if (n > 30) return null
            readByte() // consume length
            if (n == 0) return 0L
            if (!canRead(n)) return null
            if (n > 8) return null // we only support up to 8-byte values
            var result = 0L
            for (i in 0 until n) {
                result = (result shl 8) or ((buf[pos + i].toInt() and 0xFF).toLong())
            }
            pos += n
            return result
        }
    }

    private fun rReadCharsetEncoded(r: Reader, len: Int): String? {
        val start = r.pos
        if (!r.canRead(len)) return null
        val end = start + len
        if (end <= start) return null
        fun byteAt(i: Int): Int = r.buf[i].toInt() and 0xFF
        // Char-set is an IntegerValue: short-integer (well-known, >=0x80) or
        // long-integer (length byte + big-endian MIBEnum), bounded by len.
        val first = byteAt(start)
        val mib: Long
        val csLen: Int
        if (first >= 0x80) {
            mib = (first and 0x7F).toLong()
            csLen = 1
        } else {
            val n = first
            if (n < 1 || start + 1 + n > end) return null
            var v = 0L
            for (i in 0 until n) v = (v shl 8) or byteAt(start + 1 + i).toLong()
            mib = v
            csLen = 1 + n
        }
        val charset = when (mib) {
            3L -> Charsets.US_ASCII
            4L -> Charsets.ISO_8859_1
            106L -> Charsets.UTF_8
            1000L -> Charsets.UTF_16BE
            1015L -> Charsets.UTF_16
            else -> Charsets.UTF_8 // unknown charset: still consume bounded bytes, never desync
        }
        var textEnd = end
        if (textEnd > start + csLen && byteAt(textEnd - 1) == 0) textEnd--
        r.pos = end
        return try {
            String(r.buf, start + csLen, textEnd - (start + csLen), charset)
        } catch (_: Exception) {
            null
        }
    }

    private class ByteArrayBuilder {
        private val buf = ArrayList<Byte>(256)

        fun toByteArray(): ByteArray = ByteArray(buf.size) { i -> buf[i] }

        fun writeByte(v: Int) {
            buf.add((v and 0xFF).toByte())
        }

        fun writeBytes(bytes: ByteArray) {
            for (b in bytes) buf.add(b)
        }

        fun writeShortInteger(v: Int) {
            require(v in 0..127)
            buf.add(((v or 0x80) and 0xFF).toByte())
        }

        fun writeUintVar(value: Long) {
            require(value >= 0)
            if (value < 0x80) {
                writeByte(value.toInt())
                return
            }
            val bytes = ArrayList<Int>(5)
            var v = value
            bytes.add((v and 0x7F).toInt())
            v = v ushr 7
            while (v > 0) {
                bytes.add(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            for (i in bytes.size - 1 downTo 0) writeByte(bytes[i])
        }

        fun writeValueLength(len: Int) {
            require(len >= 0)
            if (len < 31) {
                writeByte(len)
            } else {
                writeByte(31)
                writeUintVar(len.toLong())
            }
        }

        fun writeTextString(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            // text-string must not contain NUL except terminator
            for (b in bytes) {
                require(b.toInt() != 0) { "text-string contains NUL" }
            }
            writeBytes(bytes)
            writeByte(0x00)
        }

        fun writeQuotedString(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (bytes.isNotEmpty()) {
                val first = bytes[0].toInt() and 0xFF
                if (first in 0..127 && first >= 32) {
                    // no quote needed unless first is quote char
                    if (first == 127) writeByte(127)
                } else {
                    writeByte(127)
                }
            }
            writeTextString(text)
        }

        fun writeEncodedStringValue(text: String) {
            // Use simple UTF-8 text-string form when ASCII-safe and no leading quote issue;
            // otherwise use charset-encoded form (value-length + charset + bytes).
            val bytes = text.toByteArray(Charsets.UTF_8)
            val isAscii = bytes.all { (it.toInt() and 0xFF) in 0x20..0x7E }
            if (isAscii) {
                writeTextString(text)
            } else {
                // Encoded-string-value charset form: Value-length Char-set Text-string.
                // Text-string is NUL-terminated and the NUL counts in the value-length;
                // AOSP receivers read to the NUL, so omitting it desyncs them.
                // UTF-8 MIBEnum is 106; as short-integer: 106 | 0x80 = 0xEA.
                val inner = ByteArrayBuilder()
                inner.writeByte(0xEA)
                inner.writeBytes(bytes)
                inner.writeByte(0x00)
                val innerBytes = inner.toByteArray()
                writeValueLength(innerBytes.size)
                writeBytes(innerBytes)
            }
        }

        fun writeLongInteger(value: Long) {
            require(value >= 0)
            if (value == 0L) {
                writeByte(1)
                writeByte(0)
                return
            }
            // determine minimal byte count
            var n = 0
            var v = value
            while (v != 0L) { n++; v = v ushr 8 }
            writeByte(n)
            for (i in n - 1 downTo 0) {
                writeByte(((value ushr (i * 8)) and 0xFF).toInt())
            }
        }
    }
}
