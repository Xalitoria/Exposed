package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.io.writeString
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.statements.api.ExposedBlob
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * Exception raised when a PostgreSQL wire protocol framing, decoding, or state invariant is violated.
 */
class PgProtocolException(message: String, cause: Throwable? = null) : SqlException(message, cause = cause)

/**
 * PostgreSQL Backend Wire Protocol v3.0 message model.
 */
internal sealed interface PgBackendMessage {
    data object AuthenticationOk : PgBackendMessage
    data object AuthenticationCleartextPassword : PgBackendMessage
    data class AuthenticationMD5Password(val salt: ByteArray) : PgBackendMessage {
        override fun equals(other: Any?): Boolean =
            this === other || (other is AuthenticationMD5Password && salt.contentEquals(other.salt))

        override fun hashCode(): Int = salt.contentHashCode()
    }
    data class AuthenticationSASL(val mechanisms: List<String>) : PgBackendMessage
    data class AuthenticationSASLContinue(val data: String) : PgBackendMessage
    data class AuthenticationSASLFinal(val data: String) : PgBackendMessage
    data class AuthenticationUnsupported(val code: Int) : PgBackendMessage
    data class ParameterStatus(val name: String, val value: String) : PgBackendMessage
    data class BackendKeyData(val processId: Int, val secretKey: Int) : PgBackendMessage
    data class ReadyForQuery(val status: Char) : PgBackendMessage
    data class RowDescription(val fields: List<PgFieldDescription>) : PgBackendMessage
    data class DataRow(val columns: List<ByteArray?>) : PgBackendMessage {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is DataRow || columns.size != other.columns.size) return false
            return columns.indices.all { i -> columns[i].contentEquals(other.columns[i]) }
        }

        override fun hashCode(): Int = columns.fold(1) { acc, col -> 31 * acc + col.contentHashCode() }
    }
    data class CommandComplete(val tag: String) : PgBackendMessage
    data object EmptyQueryResponse : PgBackendMessage
    data object ParseComplete : PgBackendMessage
    data object BindComplete : PgBackendMessage
    data object CloseComplete : PgBackendMessage
    data object NoData : PgBackendMessage
    data object CopyInResponse : PgBackendMessage
    data object CopyOutResponse : PgBackendMessage
    data object CopyBothResponse : PgBackendMessage
    data class ParameterDescription(val oids: IntArray) : PgBackendMessage {
        override fun equals(other: Any?): Boolean =
            this === other || (other is ParameterDescription && oids.contentEquals(other.oids))

        override fun hashCode(): Int = oids.contentHashCode()
    }
    data class ErrorResponse(val fields: Map<Char, String>) : PgBackendMessage {
        val severity: String get() = fields['V'] ?: fields['S'] ?: "ERROR"
        val sqlState: String get() = fields['C'].orEmpty()
        val message: String get() = fields['M'] ?: "PostgreSQL error"
        val detail: String? get() = fields['D']
        val hint: String? get() = fields['H']
    }
    data class NoticeResponse(val fields: Map<Char, String>) : PgBackendMessage
    data class Unknown(val type: Char, val payload: ByteArray) : PgBackendMessage {
        override fun equals(other: Any?): Boolean =
            this === other || (other is Unknown && type == other.type && payload.contentEquals(other.payload))

        override fun hashCode(): Int = 31 * type.hashCode() + payload.contentHashCode()
    }
}

internal data class PgFieldDescription(
    val name: String,
    val tableOid: Int,
    val columnAttributeNumber: Short,
    val dataTypeOid: Int,
    val dataTypeSize: Short,
    val typeModifier: Int,
    val formatCode: Short
)

/**
 * Pure Kotlin Multiplatform PostgreSQL Wire Protocol v3.0 encoder/decoder.
 *
 * Implements the text-format subset of the v3.0 protocol (Simple Query, Extended Query, startup, and
 * authentication messages). Binary parameter/result formats, `COPY` streaming, `LISTEN`/`NOTIFY`,
 * and replication subprotocols are not implemented. Incoming and outgoing frames are capped at [MAX_MESSAGE_LENGTH].
 */
internal object PgWireCodec {
    private const val PROTOCOL_VERSION_3_0 = 196608 // (3 << 16) | 0
    private const val SSL_REQUEST_CODE = 80877103 // (1234 << 16) | 5679

    /** Maximum backend wire frame size (64 MiB) to guard against malformed frames and OOM DoS. */
    const val MAX_MESSAGE_LENGTH = 64 * 1024 * 1024

    // --- Frontend Message Encoders ---

    fun encodeSslRequest(): ByteArray {
        val frame = Buffer()
        frame.writeInt(8)
        frame.writeInt(SSL_REQUEST_CODE)
        return frame.readByteArray()
    }

    fun encodeStartup(user: String, database: String, params: Map<String, String> = emptyMap()): ByteArray {
        val body = Buffer()
        body.writeInt(PROTOCOL_VERSION_3_0)
        body.writeCString("user")
        body.writeCString(user)
        body.writeCString("database")
        body.writeCString(database)
        for ((k, v) in params) {
            if (k.equals("user", ignoreCase = true) || k.equals("database", ignoreCase = true)) continue
            body.writeCString(k)
            body.writeCString(v)
        }
        body.writeByte(0)
        val bodySize = body.size
        require(bodySize <= MAX_MESSAGE_LENGTH - 4L) {
            "PostgreSQL startup message length ${bodySize + 4L} exceeds maximum $MAX_MESSAGE_LENGTH"
        }
        val frame = Buffer()
        frame.writeInt(bodySize.toInt() + 4)
        frame.transferFrom(body)
        return frame.readByteArray()
    }

    fun encodePasswordMessage(password: String): ByteArray = framed('p') {
        writeCString(password)
    }

    fun encodeSaslInitialResponse(mechanism: String, initialResponse: String): ByteArray = framed('p') {
        writeCString(mechanism)
        val bytes = initialResponse.encodeToByteArray()
        writeInt(bytes.size)
        write(bytes)
    }

    fun encodeSaslResponse(response: String): ByteArray = framed('p') {
        write(response.encodeToByteArray())
    }

    fun encodeSimpleQuery(sql: String): ByteArray = framed('Q') {
        writeCString(sql)
    }

    fun encodeParse(statementName: String, sql: String, paramTypeOids: IntArray = IntArray(0)): ByteArray {
        require(paramTypeOids.size <= 65535) {
            "PostgreSQL wire protocol supports at most 65535 parameter types, got ${paramTypeOids.size}"
        }
        return framed('P') {
            writeCString(statementName)
            writeCString(sql)
            writeShort(paramTypeOids.size.toShort())
            for (oid in paramTypeOids) {
                writeInt(oid)
            }
        }
    }

    fun encodeBind(
        portalName: String,
        statementName: String,
        params: List<ByteArray?>
    ): ByteArray {
        require(params.size <= 65535) {
            "PostgreSQL wire protocol supports at most 65535 bind parameters, got ${params.size}"
        }
        return framed('B') {
            writeCString(portalName)
            writeCString(statementName)
            writeShort(0) // All parameter formats: text (0)
            writeShort(params.size.toShort())
            for (p in params) {
                if (p == null) {
                    writeInt(-1)
                } else {
                    writeInt(p.size)
                    write(p)
                }
            }
            writeShort(0) // All result column formats: text (0)
        }
    }

    fun encodeDescribe(targetType: Char, name: String): ByteArray = framed('D') {
        writeByte(targetType.code.toByte())
        writeCString(name)
    }

    fun encodeExecute(portalName: String, maxRows: Int = 0): ByteArray = framed('E') {
        writeCString(portalName)
        writeInt(maxRows)
    }

    fun encodeCopyFail(message: String): ByteArray = framed('f') {
        writeCString(message)
    }

    fun encodeSync(): ByteArray = framed('S') {}

    fun encodeTerminate(): ByteArray = framed('X') {}

    private inline fun framed(type: Char, buildBody: Buffer.() -> Unit): ByteArray {
        val body = Buffer().apply(buildBody)
        val bodySize = body.size
        require(bodySize <= MAX_MESSAGE_LENGTH - 4L) {
            "PostgreSQL frontend message '$type' length ${bodySize + 4L} exceeds maximum $MAX_MESSAGE_LENGTH"
        }
        val out = Buffer()
        out.writeByte(type.code.toByte())
        out.writeInt(bodySize.toInt() + 4)
        out.transferFrom(body)
        return out.readByteArray()
    }

    private fun Buffer.writeCString(value: String) {
        require('\u0000' !in value) { "PostgreSQL protocol C-string must not contain NUL byte" }
        writeString(value)
        writeByte(0)
    }

    // --- Backend Message Decoder ---

    suspend fun readBackendMessage(transport: PgTransport): PgBackendMessage {
        val header = transport.readExact(5)
        val type = (header[0].toInt() and 0xFF).toChar()
        val length = readIntBE(header, 1)
        if (length !in 4..MAX_MESSAGE_LENGTH) {
            throw PgProtocolException(
                "Invalid PostgreSQL backend message length $length for message type '$type' (valid range: 4..$MAX_MESSAGE_LENGTH)"
            )
        }
        val payloadLen = length - 4
        val payload = if (payloadLen > 0) transport.readExact(payloadLen) else ByteArray(0)
        return decodeBackendMessage(type, payload)
    }

    fun decodeBackendMessage(type: Char, payload: ByteArray): PgBackendMessage {
        val reader = ByteReader(payload)
        return when (type) {
            'R' -> when (val authCode = reader.readInt()) {
                0 -> PgBackendMessage.AuthenticationOk
                3 -> PgBackendMessage.AuthenticationCleartextPassword
                5 -> PgBackendMessage.AuthenticationMD5Password(reader.readBytes(4))
                10 -> {
                    val mechs = mutableListOf<String>()
                    while (reader.remaining > 0) {
                        val m = reader.readCString()
                        if (m.isEmpty()) break
                        mechs.add(m)
                    }
                    PgBackendMessage.AuthenticationSASL(mechs)
                }
                11 -> PgBackendMessage.AuthenticationSASLContinue(reader.readRemaining().decodeToString())
                12 -> PgBackendMessage.AuthenticationSASLFinal(reader.readRemaining().decodeToString())
                else -> PgBackendMessage.AuthenticationUnsupported(authCode)
            }
            'S' -> PgBackendMessage.ParameterStatus(reader.readCString(), reader.readCString())
            'K' -> PgBackendMessage.BackendKeyData(reader.readInt(), reader.readInt())
            'Z' -> {
                val status = (reader.readByte().toInt() and 0xFF).toChar()
                if (status != 'I' && status != 'T' && status != 'E') {
                    throw PgProtocolException(
                        "Invalid PostgreSQL ReadyForQuery transaction status: 0x${status.code.toString(16)}"
                    )
                }
                PgBackendMessage.ReadyForQuery(status)
            }
            'T' -> {
                val count = reader.readShort().toInt() and 0xFFFF
                if (reader.remaining < count * 19) {
                    throw PgProtocolException(
                        "RowDescription declares $count fields, requiring at least ${count * 19} bytes, but only ${reader.remaining} remain"
                    )
                }
                val fields = List(count) {
                    PgFieldDescription(
                        name = reader.readCString(),
                        tableOid = reader.readInt(),
                        columnAttributeNumber = reader.readShort(),
                        dataTypeOid = reader.readInt(),
                        dataTypeSize = reader.readShort(),
                        typeModifier = reader.readInt(),
                        formatCode = reader.readShort()
                    )
                }
                PgBackendMessage.RowDescription(fields)
            }
            'D' -> {
                val count = reader.readShort().toInt() and 0xFFFF
                if (reader.remaining < count * 4) {
                    throw PgProtocolException(
                        "DataRow declares $count columns, requiring at least ${count * 4} bytes, but only ${reader.remaining} remain"
                    )
                }
                val cols = List(count) {
                    val len = reader.readInt()
                    when {
                        len == -1 -> null
                        len >= 0 -> reader.readBytes(len)
                        else -> throw PgProtocolException("Invalid negative DataRow column length: $len")
                    }
                }
                PgBackendMessage.DataRow(cols)
            }
            'C' -> PgBackendMessage.CommandComplete(reader.readCString())
            'I' -> PgBackendMessage.EmptyQueryResponse
            '1' -> PgBackendMessage.ParseComplete
            '2' -> PgBackendMessage.BindComplete
            '3' -> PgBackendMessage.CloseComplete
            'n' -> PgBackendMessage.NoData
            'G' -> PgBackendMessage.CopyInResponse
            'H' -> PgBackendMessage.CopyOutResponse
            'W' -> PgBackendMessage.CopyBothResponse
            't' -> {
                val count = reader.readShort().toInt() and 0xFFFF
                if (reader.remaining < count * 4) {
                    throw PgProtocolException(
                        "ParameterDescription declares $count parameters, requiring at least ${count * 4} bytes, but only ${reader.remaining} remain"
                    )
                }
                PgBackendMessage.ParameterDescription(IntArray(count) { reader.readInt() })
            }
            'E' -> PgBackendMessage.ErrorResponse(readFieldMap(reader))
            'N' -> PgBackendMessage.NoticeResponse(readFieldMap(reader))
            else -> PgBackendMessage.Unknown(type, payload)
        }
    }

    private fun readFieldMap(reader: ByteReader): Map<Char, String> {
        val map = LinkedHashMap<Char, String>()
        while (reader.remaining > 0) {
            val code = (reader.readByte().toInt() and 0xFF).toChar()
            if (code == '\u0000') break
            map[code] = reader.readCString()
        }
        return map
    }

    private fun readIntBE(bytes: ByteArray, offset: Int): Int {
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)
    }

    private class ByteReader(private val data: ByteArray) {
        var pos: Int = 0
        val remaining: Int get() = data.size - pos

        private fun requireRemaining(n: Int) {
            if (n !in 0..remaining) {
                throw PgProtocolException("Truncated PostgreSQL wire message: needed $n bytes, only $remaining remaining")
            }
        }

        fun readByte(): Byte {
            requireRemaining(1)
            return data[pos++]
        }

        fun readShort(): Short {
            requireRemaining(2)
            val v = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 2
            return v.toShort()
        }

        fun readInt(): Int {
            requireRemaining(4)
            val v = readIntBE(data, pos)
            pos += 4
            return v
        }

        fun readBytes(len: Int): ByteArray {
            requireRemaining(len)
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return slice
        }

        fun readRemaining(): ByteArray = readBytes(remaining)

        fun readCString(): String {
            val start = pos
            while (pos < data.size && data[pos] != 0.toByte()) {
                pos++
            }
            if (pos >= data.size) {
                throw PgProtocolException("Unterminated C-string in PostgreSQL wire message")
            }
            val str = data.decodeToString(start, pos)
            pos++ // skip NUL terminator
            return str
        }
    }
}

private val NON_VALUE_ENDING_KEYWORDS = setOf(
    "SELECT", "DISTINCT", "ALL", "FROM", "WHERE", "AND", "OR", "NOT",
    "IN", "IS", "AS", "ON", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "OUTER", "CROSS", "LATERAL", "NATURAL",
    "GROUP", "ORDER", "BY", "HAVING", "LIMIT", "OFFSET", "FETCH",
    "UNION", "INTERSECT", "EXCEPT",
    "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "RETURNING",
    "CASE", "WHEN", "THEN", "ELSE",
    "BETWEEN", "SYMMETRIC", "ASYMMETRIC", "LIKE", "ILIKE", "SIMILAR", "TO", "ESCAPE",
    "ANY", "SOME", "EXISTS",
    "WITH", "RECURSIVE", "USING", "DEFAULT", "DO",
    "COLLATE", "RETURN", "PLACING", "LEADING", "TRAILING", "BOTH"
)

/**
 * Rewrites standard `?` SQL placeholders into PostgreSQL `$1, $2, ...` positional placeholders
 * while respecting single-quoted literals (including `E'...'` C-style escape strings),
 * double-quoted identifiers, PostgreSQL dollar-quoted strings, nested `/* /* ... */ */` block comments,
 * `--` line comments (LF and CR terminated), `??` escaped question marks, and JSONB `?|` / `?&` operators
 * in infix operator position.
 */
internal fun rewriteQuestionMarksToDollarParams(sql: String): String {
    if ('?' !in sql) return sql
    val sb = StringBuilder(sql.length + 16)
    var i = 0
    var paramIdx = 1
    var inSingleQuote = false
    var inEscapeString = false
    var inDoubleQuote = false
    var blockCommentDepth = 0
    var dollarTag: String? = null
    var justClosedDollarQuote = false
    var prevCanEndValue = false

    fun isIdentChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_' || ch == '$'
    fun isDollarTagStart(ch: Char): Boolean = ch.isLetter() || ch == '_'
    fun isDollarTagPart(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'

    while (i < sql.length) {
        val c = sql[i]
        val prevClosedDollarQuote = justClosedDollarQuote
        justClosedDollarQuote = false
        when {
            blockCommentDepth > 0 -> {
                when {
                    c == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> {
                        blockCommentDepth++
                        sb.append("/*")
                        i += 2
                    }
                    c == '*' && i + 1 < sql.length && sql[i + 1] == '/' -> {
                        blockCommentDepth--
                        sb.append("*/")
                        i += 2
                    }
                    else -> {
                        sb.append(c)
                        i++
                    }
                }
            }
            dollarTag != null -> {
                if (sql.startsWith(dollarTag, i)) {
                    sb.append(dollarTag)
                    i += dollarTag.length
                    dollarTag = null
                    justClosedDollarQuote = true
                    prevCanEndValue = true
                } else {
                    sb.append(c)
                    i++
                }
            }
            inSingleQuote -> {
                if (inEscapeString && c == '\\' && i + 1 < sql.length) {
                    sb.append(c).append(sql[i + 1])
                    i += 2
                } else if (c == '\'' && i + 1 < sql.length && sql[i + 1] == '\'') {
                    sb.append("''")
                    i += 2
                } else {
                    sb.append(c)
                    if (c == '\'') {
                        inSingleQuote = false
                        inEscapeString = false
                        prevCanEndValue = true
                    }
                    i++
                }
            }
            inDoubleQuote -> {
                sb.append(c)
                if (c == '"' && i + 1 < sql.length && sql[i + 1] == '"') {
                    sb.append('"')
                    i += 2
                } else {
                    if (c == '"') {
                        inDoubleQuote = false
                        prevCanEndValue = true
                    }
                    i++
                }
            }
            c == '-' && i + 1 < sql.length && sql[i + 1] == '-' -> {
                var end = i + 2
                while (end < sql.length && sql[end] != '\n' && sql[end] != '\r') {
                    end++
                }
                if (end < sql.length) {
                    end += if (sql[end] == '\r' && end + 1 < sql.length && sql[end + 1] == '\n') 2 else 1
                }
                sb.append(sql, i, end)
                i = end
            }
            c == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> {
                blockCommentDepth = 1
                sb.append("/*")
                i += 2
            }
            (c == 'E' || c == 'e') && i + 1 < sql.length && sql[i + 1] == '\'' &&
                (i == 0 || prevClosedDollarQuote || !isIdentChar(sql[i - 1])) -> {
                inSingleQuote = true
                inEscapeString = true
                sb.append(c).append('\'')
                i += 2
            }
            c == '\'' -> {
                inSingleQuote = true
                inEscapeString = false
                sb.append(c)
                i++
            }
            c == '"' -> {
                inDoubleQuote = true
                sb.append(c)
                i++
            }
            c == '$' -> {
                val prevIsIdent = !prevClosedDollarQuote && i > 0 && isIdentChar(sql[i - 1])
                if (!prevIsIdent) {
                    val endDollar = sql.indexOf('$', i + 1)
                    if (endDollar > i) {
                        val candidate = sql.substring(i + 1, endDollar)
                        val validTag = candidate.isEmpty() ||
                            (isDollarTagStart(candidate[0]) && candidate.all { isDollarTagPart(it) })
                        if (validTag) {
                            val tag = "$$candidate$"
                            dollarTag = tag
                            sb.append(tag)
                            i = endDollar + 1
                            continue
                        }
                    }
                }
                sb.append(c)
                prevCanEndValue = false
                i++
            }
            c == '?' -> {
                val next = if (i + 1 < sql.length) sql[i + 1] else '\u0000'
                if (next == '?') {
                    sb.append('?')
                    prevCanEndValue = false
                    i += 2
                } else if ((next == '|' || next == '&') && prevCanEndValue) {
                    // PostgreSQL JSONB ?| and ?& operators when following a value-ending token
                    sb.append(c).append(next)
                    prevCanEndValue = false
                    i += 2
                } else {
                    sb.append('$').append(paramIdx++)
                    prevCanEndValue = true
                    i++
                }
            }
            c.isWhitespace() -> {
                sb.append(c)
                i++
            }
            c.isLetterOrDigit() || c == '_' -> {
                var end = i + 1
                while (end < sql.length && isIdentChar(sql[end])) {
                    end++
                }
                val word = sql.substring(i, end)
                prevCanEndValue = c.isDigit() || word.uppercase() !in NON_VALUE_ENDING_KEYWORDS
                sb.append(word)
                i = end
            }
            c == ')' || c == ']' -> {
                sb.append(c)
                prevCanEndValue = true
                i++
            }
            else -> {
                sb.append(c)
                prevCanEndValue = false
                i++
            }
        }
    }
    return sb.toString()
}

/**
 * PostgreSQL standard type OID constants and pure-KMP text-format encoder/decoder.
 */
internal object PgTypeCodec {
    const val MAX_ARRAY_DEPTH = 32

    const val OID_BOOL = 16
    const val OID_BYTEA = 17
    const val OID_INT8 = 20
    const val OID_INT2 = 21
    const val OID_INT4 = 23
    const val OID_TEXT = 25
    const val OID_OID = 26
    const val OID_JSON = 114
    const val OID_FLOAT4 = 700
    const val OID_FLOAT8 = 701
    const val OID_BPCHAR = 1042
    const val OID_VARCHAR = 1043
    const val OID_DATE = 1082
    const val OID_TIME = 1083
    const val OID_TIMESTAMP = 1114
    const val OID_TIMESTAMPTZ = 1184
    const val OID_NUMERIC = 1700
    const val OID_UUID = 2950
    const val OID_JSONB = 3802

    // Standard PostgreSQL array OIDs -> element OIDs
    const val OID_JSON_ARRAY = 199
    const val OID_BOOL_ARRAY = 1000
    const val OID_BYTEA_ARRAY = 1001
    const val OID_INT2_ARRAY = 1005
    const val OID_INT4_ARRAY = 1007
    const val OID_TEXT_ARRAY = 1009
    const val OID_BPCHAR_ARRAY = 1014
    const val OID_VARCHAR_ARRAY = 1015
    const val OID_INT8_ARRAY = 1016
    const val OID_FLOAT4_ARRAY = 1021
    const val OID_FLOAT8_ARRAY = 1022
    const val OID_TIMESTAMP_ARRAY = 1115
    const val OID_DATE_ARRAY = 1182
    const val OID_TIME_ARRAY = 1183
    const val OID_TIMESTAMPTZ_ARRAY = 1185
    const val OID_NUMERIC_ARRAY = 1231
    const val OID_UUID_ARRAY = 2951
    const val OID_JSONB_ARRAY = 3807

    private fun arrayElementOid(arrayOid: Int): Int? = when (arrayOid) {
        OID_BOOL_ARRAY -> OID_BOOL
        OID_BYTEA_ARRAY -> OID_BYTEA
        OID_INT2_ARRAY -> OID_INT2
        OID_INT4_ARRAY -> OID_INT4
        OID_INT8_ARRAY -> OID_INT8
        OID_TEXT_ARRAY -> OID_TEXT
        OID_BPCHAR_ARRAY -> OID_BPCHAR
        OID_VARCHAR_ARRAY -> OID_VARCHAR
        OID_FLOAT4_ARRAY -> OID_FLOAT4
        OID_FLOAT8_ARRAY -> OID_FLOAT8
        OID_NUMERIC_ARRAY -> OID_NUMERIC
        OID_UUID_ARRAY -> OID_UUID
        OID_DATE_ARRAY -> OID_DATE
        OID_TIME_ARRAY -> OID_TIME
        OID_TIMESTAMP_ARRAY -> OID_TIMESTAMP
        OID_TIMESTAMPTZ_ARRAY -> OID_TIMESTAMPTZ
        OID_JSON_ARRAY -> OID_JSON
        OID_JSONB_ARRAY -> OID_JSONB
        else -> null
    }

    fun encodeParam(value: Any?): ByteArray? {
        if (value == null) return null
        return encodeScalarText(value).encodeToByteArray()
    }

    fun encodeScalarText(value: Any): String = when (value) {
        is Boolean -> if (value) "true" else "false"
        is ByteArray -> "\\x" + PgCrypto.toHex(value)
        is ExposedBlob -> "\\x" + PgCrypto.toHex(value.bytes)
        is BigDecimal -> value.toString()
        is Uuid -> value.toString()
        is Instant -> value.toString()
        is OffsetDateTime -> value.toIsoString()
        is LocalDate -> value.toString()
        is LocalTime -> value.toString()
        is LocalDateTime -> value.toString()
        else -> value.toString()
    }

    fun encodeArrayLiteral(elements: List<*>): String = buildString {
        appendArrayLiteral(this, elements, depth = 1)
    }

    private fun appendArrayLiteral(sb: StringBuilder, elements: List<*>, depth: Int) {
        require(depth <= MAX_ARRAY_DEPTH) {
            "PostgreSQL array nesting depth exceeds maximum of $MAX_ARRAY_DEPTH"
        }
        sb.append('{')
        elements.forEachIndexed { idx, elem ->
            if (idx > 0) sb.append(',')
            when (elem) {
                null -> sb.append("NULL")
                is Array<*> -> appendArrayLiteral(sb, elem.asList(), depth + 1)
                is List<*> -> appendArrayLiteral(sb, elem, depth + 1)
                is IntArray -> appendPrimitiveArray(sb, elem.size, depth + 1) { sb.append(elem[it]) }
                is LongArray -> appendPrimitiveArray(sb, elem.size, depth + 1) { sb.append(elem[it]) }
                is ShortArray -> appendPrimitiveArray(sb, elem.size, depth + 1) { sb.append(elem[it]) }
                is FloatArray -> appendPrimitiveArray(sb, elem.size, depth + 1) { sb.append(elem[it]) }
                is DoubleArray -> appendPrimitiveArray(sb, elem.size, depth + 1) { sb.append(elem[it]) }
                is BooleanArray -> appendPrimitiveArray(sb, elem.size, depth + 1) { sb.append(if (elem[it]) "true" else "false") }
                else -> {
                    val raw = encodeScalarText(elem)
                    val needsQuoting = elem is String ||
                        elem is ByteArray ||
                        elem is ExposedBlob ||
                        raw.isEmpty() ||
                        raw.equals("NULL", ignoreCase = true) ||
                        raw.any { it == ',' || it == '{' || it == '}' || it == '"' || it == '\\' || it.isWhitespace() }
                    if (needsQuoting) {
                        sb.append('"')
                        for (ch in raw) {
                            if (ch == '\\' || ch == '"') sb.append('\\')
                            sb.append(ch)
                        }
                        sb.append('"')
                    } else {
                        sb.append(raw)
                    }
                }
            }
        }
        sb.append('}')
    }

    private inline fun appendPrimitiveArray(
        sb: StringBuilder,
        size: Int,
        depth: Int,
        appendElement: (Int) -> Unit
    ) {
        require(depth <= MAX_ARRAY_DEPTH) {
            "PostgreSQL array nesting depth exceeds maximum of $MAX_ARRAY_DEPTH"
        }
        sb.append('{')
        for (i in 0 until size) {
            if (i > 0) sb.append(',')
            appendElement(i)
        }
        sb.append('}')
    }

    fun decodeColumn(bytes: ByteArray?, oid: Int): Any? {
        if (bytes == null) return null
        return decodeColumnText(bytes.decodeToString(), oid)
    }

    internal fun decodeColumnText(text: String, oid: Int): Any {
        arrayElementOid(oid)?.let { elemOid ->
            return decodePgArray(text, elemOid)
        }
        return when (oid) {
            OID_BOOL -> text == "t" || text.equals("true", ignoreCase = true) || text == "1"
            OID_INT2 -> text.toShort()
            OID_INT4 -> text.toInt()
            OID_INT8, OID_OID -> text.toLong()
            OID_FLOAT4 -> parsePgFloat(text)
            OID_FLOAT8 -> parsePgDouble(text)
            OID_NUMERIC -> if (isSpecialNumeric(text)) text else BigDecimal(text)
            OID_UUID -> Uuid.parse(text)
            OID_BYTEA -> decodeBytea(text)
            OID_DATE -> if (isSpecialTemporal(text)) text else LocalDate.parse(normalizePgExtendedYear(text))
            OID_TIME -> if (isPgMidnight24(text)) text else LocalTime.parse(text)
            OID_TIMESTAMP -> if (isSpecialTemporal(text)) text else LocalDateTime.parse(normalizePgExtendedYear(text).replace(' ', 'T'))
            OID_TIMESTAMPTZ -> if (isSpecialTemporal(text)) text else OffsetDateTime.parse(normalizePgExtendedYear(text))
            else -> text
        }
    }

    private fun parsePgFloat(text: String): Float = when {
        text.equals("NaN", ignoreCase = true) -> Float.NaN
        text.equals("Infinity", ignoreCase = true) -> Float.POSITIVE_INFINITY
        text.equals("-Infinity", ignoreCase = true) -> Float.NEGATIVE_INFINITY
        else -> text.toFloat()
    }

    private fun parsePgDouble(text: String): Double = when {
        text.equals("NaN", ignoreCase = true) -> Double.NaN
        text.equals("Infinity", ignoreCase = true) -> Double.POSITIVE_INFINITY
        text.equals("-Infinity", ignoreCase = true) -> Double.NEGATIVE_INFINITY
        else -> text.toDouble()
    }

    private fun isSpecialNumeric(text: String): Boolean =
        text.equals("NaN", ignoreCase = true) ||
            text.equals("Infinity", ignoreCase = true) ||
            text.equals("-Infinity", ignoreCase = true)

    private fun isSpecialTemporal(text: String): Boolean =
        text.equals("infinity", ignoreCase = true) ||
            text.equals("-infinity", ignoreCase = true) ||
            text.endsWith(" BC", ignoreCase = true)

    private fun isPgMidnight24(text: String): Boolean {
        if (!text.startsWith("24:00:00")) return false
        if (text.length == 8) return true
        return text[8] == '.' && text.length > 9 && (9 until text.length).all { text[it] == '0' }
    }

    private fun normalizePgExtendedYear(text: String): String {
        var digits = 0
        while (digits < text.length && text[digits] in '0'..'9') {
            digits++
        }
        return if (digits > 4 && digits < text.length && text[digits] == '-') "+$text" else text
    }

    private fun isSignedIntToken(token: String): Boolean {
        if (token.isEmpty()) return false
        val start = if (token[0] == '-' || token[0] == '+') 1 else 0
        if (start >= token.length) return false
        for (i in start until token.length) {
            if (token[i] !in '0'..'9') return false
        }
        return token.toIntOrNull() != null
    }

    /**
     * Decodes PostgreSQL text-format array literals (`{1,2}`, `{"a,b",NULL,"NULL"}`, `{{1,2},{3,4}}`, `[1:2]={a,b}`).
     */
    fun decodePgArray(text: String, elementOid: Int): List<Any?> {
        var pos = 0
        // Optional dimension prefix, e.g. [1:2][1:2]={...}
        if (pos < text.length && text[pos] == '[') {
            var dimCount = 0
            while (pos < text.length && text[pos] == '[') {
                if (++dimCount > MAX_ARRAY_DEPTH) {
                    throw PgProtocolException("PostgreSQL array dimension count exceeds maximum of $MAX_ARRAY_DEPTH")
                }
                val closeIdx = text.indexOf(']', pos + 1)
                if (closeIdx < 0) {
                    throw PgProtocolException("Malformed PostgreSQL array dimension header: missing ']' at index $pos")
                }
                val spec = text.substring(pos + 1, closeIdx)
                val colonIdx = spec.indexOf(':')
                if (colonIdx <= 0 || colonIdx >= spec.lastIndex || spec.indexOf(':', colonIdx + 1) >= 0) {
                    throw PgProtocolException("Malformed PostgreSQL array dimension header '[$spec]'")
                }
                val lower = spec.substring(0, colonIdx)
                val upper = spec.substring(colonIdx + 1)
                if (!isSignedIntToken(lower) || !isSignedIntToken(upper)) {
                    throw PgProtocolException("Malformed PostgreSQL array dimension bounds '[$spec]'")
                }
                pos = closeIdx + 1
            }
            if (pos >= text.length || text[pos] != '=') {
                throw PgProtocolException("Malformed PostgreSQL array dimension header: expected '=' at index $pos")
            }
            pos++ // skip '='
        }
        if (pos >= text.length || text[pos] != '{') {
            throw PgProtocolException("Malformed PostgreSQL array literal: expected '{' at index $pos")
        }

        fun parseGroup(depth: Int): List<Any?> {
            if (depth > MAX_ARRAY_DEPTH) {
                throw PgProtocolException("PostgreSQL array nesting depth exceeds maximum of $MAX_ARRAY_DEPTH")
            }
            if (text[pos] != '{') {
                throw PgProtocolException("Expected '{' in PostgreSQL array literal at index $pos")
            }
            pos++ // skip '{'
            val items = mutableListOf<Any?>()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return items
            }
            while (pos < text.length) {
                when (text[pos]) {
                    '{' -> items.add(parseGroup(depth + 1))
                    '"' -> {
                        pos++ // skip opening '"'
                        val sb = StringBuilder()
                        var closed = false
                        while (pos < text.length) {
                            val ch = text[pos++]
                            if (ch == '\\') {
                                if (pos >= text.length) {
                                    throw PgProtocolException("Unterminated escape in PostgreSQL array literal")
                                }
                                sb.append(text[pos++])
                            } else if (ch == '"') {
                                closed = true
                                break
                            } else {
                                sb.append(ch)
                            }
                        }
                        if (!closed) throw PgProtocolException("Unterminated quoted element in PostgreSQL array literal")
                        items.add(decodeColumnText(sb.toString(), elementOid))
                    }
                    else -> {
                        val start = pos
                        while (pos < text.length && text[pos] != ',' && text[pos] != '}') {
                            val ch = text[pos]
                            if (ch == '{' || ch == '"' || ch == '\\') {
                                throw PgProtocolException("Unexpected '$ch' in unquoted PostgreSQL array element at index $pos")
                            }
                            pos++
                        }
                        val token = text.substring(start, pos)
                        if (token.isEmpty()) {
                            throw PgProtocolException("Empty unquoted element in PostgreSQL array literal at index $start")
                        }
                        if (token.equals("NULL", ignoreCase = true)) {
                            items.add(null)
                        } else {
                            items.add(decodeColumnText(token, elementOid))
                        }
                    }
                }
                if (pos < text.length && text[pos] == ',') {
                    pos++
                } else if (pos < text.length && text[pos] == '}') {
                    pos++
                    return items
                } else {
                    throw PgProtocolException("Expected ',' or '}' in PostgreSQL array literal at index $pos")
                }
            }
            throw PgProtocolException("Unterminated PostgreSQL array literal")
        }

        val result = parseGroup(depth = 1)
        if (pos != text.length) {
            throw PgProtocolException("Unexpected trailing characters in PostgreSQL array literal at index $pos")
        }
        return result
    }

    /**
     * Decodes PostgreSQL `bytea` values in both `hex` (`\xDEADBEEF`) and `escape` (`\\`, `\NNN`) output formats.
     */
    fun decodeBytea(text: String): ByteArray {
        if (text.startsWith("\\x") || text.startsWith("\\X")) {
            val hex = text.substring(2)
            if (hex.length % 2 != 0) {
                throw PgProtocolException("Invalid odd-length PostgreSQL hex bytea payload (length=${hex.length})")
            }
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = hex[i * 2].digitToIntOrNull(16)
                    ?: throw PgProtocolException("Invalid hex digit '${hex[i * 2]}' in PostgreSQL bytea")
                val lo = hex[i * 2 + 1].digitToIntOrNull(16)
                    ?: throw PgProtocolException("Invalid hex digit '${hex[i * 2 + 1]}' in PostgreSQL bytea")
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
        // PostgreSQL bytea_output = 'escape' format
        val out = Buffer()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\\') {
                if (i + 1 >= text.length) {
                    throw PgProtocolException("Truncated escape sequence in PostgreSQL bytea")
                }
                val next = text[i + 1]
                if (next == '\\') {
                    out.writeByte('\\'.code.toByte())
                    i += 2
                } else if (
                    i + 3 < text.length &&
                    next in '0'..'3' &&
                    text[i + 2] in '0'..'7' &&
                    text[i + 3] in '0'..'7'
                ) {
                    val value = ((next - '0') shl 6) or ((text[i + 2] - '0') shl 3) or (text[i + 3] - '0')
                    out.writeByte(value.toByte())
                    i += 4
                } else {
                    throw PgProtocolException("Invalid escape sequence in PostgreSQL bytea at index $i")
                }
            } else if (ch.code < 0x80) {
                out.writeByte(ch.code.toByte())
                i++
            } else {
                val start = i
                while (i < text.length && text[i] != '\\' && text[i].code >= 0x80) {
                    i++
                }
                out.writeString(text, start, i)
            }
        }
        return out.readByteArray()
    }

    fun parseAffectedRows(commandTag: String): Int {
        // Examples: "INSERT 0 1", "UPDATE 3", "DELETE 2", "SELECT 5"
        val lastToken = commandTag.trim().substringAfterLast(' ', "")
        if (lastToken.isEmpty() || !lastToken.all { it in '0'..'9' }) return 0
        val parsed = lastToken.toLongOrNull() ?: return Int.MAX_VALUE
        return parsed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
