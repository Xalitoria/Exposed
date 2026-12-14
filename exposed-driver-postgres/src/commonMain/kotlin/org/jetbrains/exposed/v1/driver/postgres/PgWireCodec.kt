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
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * PostgreSQL Backend Wire Protocol v3.0 message model.
 */
internal sealed interface PgBackendMessage {
    data object AuthenticationOk : PgBackendMessage
    data object AuthenticationCleartextPassword : PgBackendMessage
    data class AuthenticationMD5Password(val salt: ByteArray) : PgBackendMessage
    data class AuthenticationSASL(val mechanisms: List<String>) : PgBackendMessage
    data class AuthenticationSASLContinue(val data: String) : PgBackendMessage
    data class AuthenticationSASLFinal(val data: String) : PgBackendMessage
    data class ParameterStatus(val name: String, val value: String) : PgBackendMessage
    data class BackendKeyData(val processId: Int, val secretKey: Int) : PgBackendMessage
    data class ReadyForQuery(val status: Char) : PgBackendMessage
    data class RowDescription(val fields: List<PgFieldDescription>) : PgBackendMessage
    data class DataRow(val columns: List<ByteArray?>) : PgBackendMessage
    data class CommandComplete(val tag: String) : PgBackendMessage
    data object EmptyQueryResponse : PgBackendMessage
    data object ParseComplete : PgBackendMessage
    data object BindComplete : PgBackendMessage
    data object CloseComplete : PgBackendMessage
    data object NoData : PgBackendMessage
    data class ParameterDescription(val oids: IntArray) : PgBackendMessage
    data class ErrorResponse(val fields: Map<Char, String>) : PgBackendMessage {
        val severity: String get() = fields['S'] ?: fields['V'] ?: "ERROR"
        val sqlState: String get() = fields['C'].orEmpty()
        val message: String get() = fields['M'] ?: "PostgreSQL error"
        val detail: String? get() = fields['D']
        val hint: String? get() = fields['H']
    }
    data class NoticeResponse(val fields: Map<Char, String>) : PgBackendMessage
    data class Unknown(val type: Char, val payload: ByteArray) : PgBackendMessage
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
 */
internal object PgWireCodec {
    private const val PROTOCOL_VERSION_3_0 = 196608 // (3 << 16) | 0

    // --- Frontend Message Encoders ---

    fun encodeStartup(user: String, database: String, params: Map<String, String> = emptyMap()): ByteArray {
        val body = Buffer()
        body.writeInt(PROTOCOL_VERSION_3_0)
        body.writeCString("user")
        body.writeCString(user)
        body.writeCString("database")
        body.writeCString(database)
        for ((k, v) in params) {
            body.writeCString(k)
            body.writeCString(v)
        }
        body.writeByte(0)
        val bodyBytes = body.readByteArray()
        val frame = Buffer()
        frame.writeInt(bodyBytes.size + 4)
        frame.write(bodyBytes)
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

    fun encodeParse(statementName: String, sql: String, paramTypeOids: IntArray = IntArray(0)): ByteArray = framed('P') {
        writeCString(statementName)
        writeCString(sql)
        writeShort(paramTypeOids.size.toShort())
        for (oid in paramTypeOids) {
            writeInt(oid)
        }
    }

    fun encodeBind(
        portalName: String,
        statementName: String,
        params: List<ByteArray?>
    ): ByteArray = framed('B') {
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

    fun encodeDescribe(targetType: Char, name: String): ByteArray = framed('D') {
        writeByte(targetType.code.toByte())
        writeCString(name)
    }

    fun encodeExecute(portalName: String, maxRows: Int = 0): ByteArray = framed('E') {
        writeCString(portalName)
        writeInt(maxRows)
    }

    fun encodeClose(targetType: Char, name: String): ByteArray = framed('C') {
        writeByte(targetType.code.toByte())
        writeCString(name)
    }

    fun encodeSync(): ByteArray = framed('S') {}

    fun encodeTerminate(): ByteArray = framed('X') {}

    private inline fun framed(type: Char, buildBody: Buffer.() -> Unit): ByteArray {
        val body = Buffer().apply(buildBody)
        val bytes = body.readByteArray()
        val out = Buffer()
        out.writeByte(type.code.toByte())
        out.writeInt(bytes.size + 4)
        out.write(bytes)
        return out.readByteArray()
    }

    private fun Buffer.writeCString(value: String) {
        writeString(value)
        writeByte(0)
    }

    // --- Backend Message Decoder ---

    suspend fun readBackendMessage(transport: PgTransport): PgBackendMessage {
        val header = transport.readExact(5)
        val type = header[0].toInt().toChar()
        val length = readIntBE(header, 1)
        val payloadLen = (length - 4).coerceAtLeast(0)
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
                else -> PgBackendMessage.Unknown(type, payload)
            }
            'S' -> PgBackendMessage.ParameterStatus(reader.readCString(), reader.readCString())
            'K' -> PgBackendMessage.BackendKeyData(reader.readInt(), reader.readInt())
            'Z' -> PgBackendMessage.ReadyForQuery(reader.readByte().toInt().toChar())
            'T' -> {
                val count = reader.readShort().toInt()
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
                val count = reader.readShort().toInt()
                val cols = List(count) {
                    val len = reader.readInt()
                    if (len < 0) null else reader.readBytes(len)
                }
                PgBackendMessage.DataRow(cols)
            }
            'C' -> PgBackendMessage.CommandComplete(reader.readCString())
            'I' -> PgBackendMessage.EmptyQueryResponse
            '1' -> PgBackendMessage.ParseComplete
            '2' -> PgBackendMessage.BindComplete
            '3' -> PgBackendMessage.CloseComplete
            'n' -> PgBackendMessage.NoData
            't' -> {
                val count = reader.readShort().toInt()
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
            val code = reader.readByte().toInt().toChar()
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

        fun readByte(): Byte = data[pos++]

        fun readShort(): Short {
            val v = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 2
            return v.toShort()
        }

        fun readInt(): Int {
            val v = readIntBE(data, pos)
            pos += 4
            return v
        }

        fun readBytes(len: Int): ByteArray {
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
            val str = data.decodeToString(start, pos)
            if (pos < data.size) pos++ // skip NUL terminator
            return str
        }
    }
}

/**
 * Rewrites standard `?` SQL placeholders into PostgreSQL `$1, $2, ...` positional placeholders
 * while respecting single-quoted literals, double-quoted identifiers, dollar-quoted strings,
 * and SQL comments (`--` and `/* ... */`).
 */
internal fun rewriteQuestionMarksToDollarParams(sql: String): String {
    val sb = StringBuilder(sql.length + 16)
    var i = 0
    var paramIdx = 1
    var inSingleQuote = false
    var inDoubleQuote = false
    var dollarTag: String? = null

    while (i < sql.length) {
        val c = sql[i]
        when {
            dollarTag != null -> {
                if (sql.startsWith(dollarTag, i)) {
                    sb.append(dollarTag)
                    i += dollarTag.length
                    dollarTag = null
                } else {
                    sb.append(c)
                    i++
                }
            }
            inSingleQuote -> {
                sb.append(c)
                if (c == '\'' && i + 1 < sql.length && sql[i + 1] == '\'') {
                    sb.append('\'')
                    i += 2
                } else {
                    if (c == '\'') inSingleQuote = false
                    i++
                }
            }
            inDoubleQuote -> {
                sb.append(c)
                if (c == '"' && i + 1 < sql.length && sql[i + 1] == '"') {
                    sb.append('"')
                    i += 2
                } else {
                    if (c == '"') inDoubleQuote = false
                    i++
                }
            }
            c == '-' && i + 1 < sql.length && sql[i + 1] == '-' -> {
                val nl = sql.indexOf('\n', i + 2)
                if (nl < 0) {
                    sb.append(sql.substring(i))
                    i = sql.length
                } else {
                    sb.append(sql.substring(i, nl + 1))
                    i = nl + 1
                }
            }
            c == '/' && i + 1 < sql.length && sql[i + 1] == '*' -> {
                val end = sql.indexOf("*/", i + 2)
                if (end < 0) {
                    sb.append(sql.substring(i))
                    i = sql.length
                } else {
                    sb.append(sql.substring(i, end + 2))
                    i = end + 2
                }
            }
            c == '\'' -> {
                inSingleQuote = true
                sb.append(c)
                i++
            }
            c == '"' -> {
                inDoubleQuote = true
                sb.append(c)
                i++
            }
            c == '$' -> {
                val endDollar = sql.indexOf('$', i + 1)
                if (endDollar > i) {
                    val candidate = sql.substring(i + 1, endDollar)
                    if (candidate.isEmpty() || candidate.all { it.isLetterOrDigit() || it == '_' }) {
                        val tag = "$$candidate$"
                        dollarTag = tag
                        sb.append(tag)
                        i = endDollar + 1
                        continue
                    }
                }
                sb.append(c)
                i++
            }
            c == '?' -> {
                if (i + 1 < sql.length && sql[i + 1] == '?') {
                    sb.append('?')
                    i += 2
                } else {
                    sb.append('$').append(paramIdx++)
                    i++
                }
            }
            else -> {
                sb.append(c)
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

    fun encodeParam(value: Any?): ByteArray? {
        if (value == null) return null
        val text = when (value) {
            is Boolean -> if (value) "true" else "false"
            is ByteArray -> "\\x" + PgCrypto.toHex(value)
            is ExposedBlob -> "\\x" + PgCrypto.toHex(value.bytes)
            is BigDecimal -> value.toPlainString()
            is Uuid -> value.toString()
            is Instant -> value.toString()
            is OffsetDateTime -> value.toIsoString()
            is LocalDate -> value.toString()
            is LocalTime -> value.toString()
            is LocalDateTime -> value.toString()
            else -> value.toString()
        }
        return text.encodeToByteArray()
    }

    fun decodeColumn(bytes: ByteArray?, oid: Int): Any? {
        if (bytes == null) return null
        val text = bytes.decodeToString()
        return when (oid) {
            OID_BOOL -> text == "t" || text.equals("true", ignoreCase = true) || text == "1"
            OID_INT2 -> text.toShort()
            OID_INT4 -> text.toInt()
            OID_INT8, OID_OID -> text.toLong()
            OID_FLOAT4 -> text.toFloat()
            OID_FLOAT8 -> text.toDouble()
            OID_NUMERIC -> BigDecimal(text)
            OID_UUID -> Uuid.parse(text)
            OID_BYTEA -> decodeBytea(text)
            OID_DATE -> LocalDate.parse(text)
            OID_TIME -> LocalTime.parse(text)
            OID_TIMESTAMP -> LocalDateTime.parse(text.replace(' ', 'T'))
            OID_TIMESTAMPTZ -> OffsetDateTime.parse(text)
            else -> text
        }
    }

    fun decodeBytea(text: String): ByteArray {
        if (text.startsWith("\\x") || text.startsWith("\\X")) {
            val hex = text.substring(2)
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = hex[i * 2].digitToInt(16)
                val lo = hex[i * 2 + 1].digitToInt(16)
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
        return text.encodeToByteArray()
    }

    fun parseAffectedRows(commandTag: String): Int {
        // Examples: "INSERT 0 1", "UPDATE 3", "DELETE 2", "SELECT 5"
        val lastToken = commandTag.trim().substringAfterLast(' ', "")
        return lastToken.toIntOrNull() ?: 0
    }
}
