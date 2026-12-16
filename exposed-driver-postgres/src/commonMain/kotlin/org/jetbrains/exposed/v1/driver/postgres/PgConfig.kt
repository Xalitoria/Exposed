package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.io.Buffer
import kotlinx.io.readByteArray

/**
 * SSL/TLS negotiation mode modeled on PostgreSQL `libpq` `sslmode` semantics.
 *
 * The default mode in [PgConfig] is [DISABLE] (unlike `libpq`, which defaults to `prefer`).
 *
 * ### Notable `libpq` deviations
 * - `allow` is parsed as [PREFER] (always sends `SSLRequest` first rather than trying plaintext first).
 * - [PREFER] and [REQUIRE] encrypt the connection without verifying the server certificate chain or hostname
 *   (custom `sslrootcert`, `sslcert`, `sslkey`, `sslcrl`, and `sslpassword` parameters are not supported and
 *   fail closed in [PgConfig.fromUrl]).
 *
 * ### Platform TLS support matrix
 * - **JVM**: Supported via JDK `SSLSocket` (TLS 1.2 and TLS 1.3; [VERIFY_CA] and [VERIFY_FULL] use the default JVM truststore).
 * - **JS (Node.js)**: Supported via `node:tls` (minimum TLS 1.2; uses Node.js's default CA bundle).
 * - **Native**: Ktor TCP sockets do **not** yet support in-place `SSLRequest` TLS upgrade. Use [DISABLE] or
 *   register a TLS-capable [PgTransportFactory] via [PgTransportRegistry.factory].
 * - **WasmJS / WasmWasi**: Delegated entirely to the host [PgTransportFactory] registered in [PgTransportRegistry.factory].
 */
enum class PgSslMode {
    /** Do not negotiate TLS (`SSLRequest` is not sent). */
    DISABLE,

    /** Send `SSLRequest`; upgrade to TLS if the server replies `'S'`, otherwise continue in plaintext. */
    PREFER,

    /** Require TLS encryption; fail if the server rejects `SSLRequest`. Does not verify CA chain. */
    REQUIRE,

    /** Require TLS encryption and verify the server certificate against trusted CAs. */
    VERIFY_CA,

    /** Require TLS encryption, verify the server certificate against trusted CAs, and verify the hostname. */
    VERIFY_FULL;

    companion object {
        fun parse(value: String): PgSslMode = when (value.trim().lowercase()) {
            "disable" -> DISABLE
            "allow", "prefer" -> PREFER
            "require" -> REQUIRE
            "verify-ca", "verify_ca" -> VERIFY_CA
            "verify-full", "verify_full" -> VERIFY_FULL
            else -> throw IllegalArgumentException("Unsupported PostgreSQL sslmode: '$value'")
        }
    }
}

/**
 * Connection configuration for the pure Kotlin Multiplatform PostgreSQL Wire Protocol v3.0 driver.
 *
 * [PostgresDriver] itself is **unpooled** (each [PostgresDriver.openConnection] opens a new TCP socket);
 * wrap it in `PooledSqlDriver` to reuse connections.
 *
 * @property host Hostname or IP literal (without surrounding brackets for IPv6) of the PostgreSQL server.
 * Must be non-blank and free of NUL (`\u0000`), CR (`\r`), and LF (`\n`) characters.
 * @property port TCP port in `1..65535` (default `5432`).
 * @property database Target database name (default `"postgres"`). Must not contain NUL bytes.
 * @property user PostgreSQL role/username (default `"postgres"`). Must not contain NUL bytes.
 * @property password Password used for authentication (default `""`). Must not contain NUL bytes. Redacted in [toString].
 * @property applicationName Value sent for PostgreSQL's `application_name` startup parameter (default `"exposed-kmp"`).
 * @property maxConnections Advisory pool size hint (`>= 1`, default `10`) for callers configuring `PooledSqlDriver`;
 * ignored by [PostgresDriver] directly because it does not manage a connection pool.
 * @property sslMode TLS negotiation mode (default [PgSslMode.DISABLE]). See [PgSslMode] for platform support.
 * @property connectTimeoutMs TCP connect (and TLS handshake, where supported) timeout in **milliseconds** (`>= 0`, default `10_000`; `0` disables the timeout).
 * Note that the corresponding URL parameter `connect_timeout` is specified in **seconds**.
 * @property socketTimeoutMs Socket read/idle timeout in **milliseconds** (`>= 0`, default `0`; `0` disables the timeout).
 * Note that the corresponding URL parameter `socket_timeout` is specified in **seconds**.
 * @property extraParams Additional PostgreSQL server startup GUC parameters. Keys must be non-blank, keys and values
 * must not contain NUL bytes, and driver-managed parameters (`user`, `database`, `client_encoding`, `datestyle`,
 * `bytea_output`, `standard_conforming_strings`, case-insensitive) are rejected.
 * @property allowCleartextAuth When `false` (default), [PostgresDriver] refuses `AuthenticationCleartextPassword`
 * challenges on non-TLS connections. Set to `true` (or pass `?allow_cleartext_auth=true`) only on trusted local networks.
 */
data class PgConfig(
    val host: String = "localhost",
    val port: Int = 5432,
    val database: String = "postgres",
    val user: String = "postgres",
    val password: String = "",
    val applicationName: String = "exposed-kmp",
    val maxConnections: Int = 10,
    val sslMode: PgSslMode = PgSslMode.DISABLE,
    val connectTimeoutMs: Long = 10_000L,
    val socketTimeoutMs: Long = 0L,
    val extraParams: Map<String, String> = emptyMap(),
    val allowCleartextAuth: Boolean = false
) {
    init {
        require(host.isNotBlank()) { "PostgreSQL host must not be blank" }
        require('\u0000' !in host && '\r' !in host && '\n' !in host) {
            "PostgreSQL host must not contain NUL or CR/LF control characters"
        }
        require(port in 1..65535) { "PostgreSQL port must be in 1..65535, got $port" }
        require(maxConnections >= 1) { "maxConnections must be >= 1, got $maxConnections" }
        require(connectTimeoutMs >= 0L) { "connectTimeoutMs must be >= 0, got $connectTimeoutMs" }
        require(socketTimeoutMs >= 0L) { "socketTimeoutMs must be >= 0, got $socketTimeoutMs" }
        require('\u0000' !in user) { "PostgreSQL user must not contain NUL byte" }
        require('\u0000' !in password) { "PostgreSQL password must not contain NUL byte" }
        require('\u0000' !in database) { "PostgreSQL database must not contain NUL byte" }
        require('\u0000' !in applicationName) { "PostgreSQL applicationName must not contain NUL byte" }
        for ((k, v) in extraParams) {
            require(k.isNotBlank()) { "PostgreSQL startup parameter key must not be blank" }
            require('\u0000' !in k && '\u0000' !in v) { "PostgreSQL startup parameter must not contain NUL byte" }
            require(k.lowercase() !in PROTECTED_STARTUP_PARAMS) {
                "PostgreSQL startup parameter '$k' is managed by the driver and cannot be overridden via extraParams"
            }
        }
    }

    val url: String
        get() {
            val formattedHost = if (':' in host && !host.startsWith('[')) "[$host]" else host
            return "postgresql://$formattedHost:$port/$database"
        }

    override fun toString(): String {
        val redacted = if (password.isEmpty()) "" else "***"
        return "PgConfig(host=$host, port=$port, database=$database, user=$user, password=$redacted, " +
            "applicationName=$applicationName, maxConnections=$maxConnections, sslMode=$sslMode, " +
            "connectTimeoutMs=$connectTimeoutMs, socketTimeoutMs=$socketTimeoutMs, extraParams=$extraParams, " +
            "allowCleartextAuth=$allowCleartextAuth)"
    }

    companion object {
        private const val MAX_TIMEOUT_SECONDS = Long.MAX_VALUE / 1000L

        internal val PROTECTED_STARTUP_PARAMS = setOf(
            "user",
            "database",
            "client_encoding",
            "datestyle",
            "bytea_output",
            "standard_conforming_strings"
        )

        private val CLIENT_ONLY_URL_PARAMS = setOf(
            "sslmode",
            "ssl",
            "sslcert",
            "sslkey",
            "sslrootcert",
            "sslcrl",
            "sslpassword",
            "sslcompression",
            "sslnegotiation",
            "connect_timeout",
            "connecttimeout",
            "socket_timeout",
            "sockettimeout",
            "application_name",
            "applicationname",
            "allow_cleartext_auth",
            "target_session_attrs",
            "channel_binding",
            "gssencmode",
            "krbsrvname",
            "service",
            "passfile",
            "host",
            "hostaddr",
            "port",
            "dbname",
            "database",
            "user",
            "password",
            "max_connections"
        )

        private data class ParsedHostPort(
            val host: String,
            val port: Int,
            val hasExplicitPort: Boolean
        )

        /**
         * Parses a PostgreSQL connection URL of the form:
         * `postgresql://[user[:password]@][host[:port]|\[ipv6\][:port]][/database][?key=value&...][#fragment]`
         * (the `postgres://` scheme alias is also accepted).
         *
         * ### Supported options and `libpq` deviations
         * - Supports RFC 3986 percent-encoding (strict UTF-8 validation), IPv6 bracketed host literals
         *   (including RFC 6874 percent-encoded zone IDs such as `[fe80::1%25eth0]`), and `#fragment` stripping.
         * - `connect_timeout` and `socket_timeout` (and camelCase aliases) are specified in **seconds** and
         *   converted to milliseconds (rejected if negative or exceeding `Long.MAX_VALUE / 1000`).
         * - `ssl=true` upgrades [PgSslMode.DISABLE] or [PgSslMode.PREFER] to [PgSslMode.REQUIRE] and never
         *   downgrades a stricter `sslmode`.
         * - `allow_cleartext_auth=true` enables cleartext password auth over non-TLS connections.
         * - **Fail-closed security parameters**: `sslrootcert`, `sslcert`, `sslkey`, `sslcrl`, `sslpassword`,
         *   `channel_binding` (other than `disable` or `prefer`), and `gssencmode` (other than `disable` or
         *   `prefer`) are unsupported and throw [IllegalArgumentException].
         * - Other recognized `libpq` client-only parameters are stripped from [extraParams].
         * - Parse errors never echo raw URLs, credentials, or percent-encoded tokens.
         */
        fun fromUrl(url: String): PgConfig {
            val withoutScheme = when {
                url.startsWith("postgresql://") -> url.removePrefix("postgresql://")
                url.startsWith("postgres://") -> url.removePrefix("postgres://")
                else -> {
                    val sepIdx = url.indexOf("://")
                    val schemePrefix = if (sepIdx in 1..32) url.substring(0, sepIdx) else null
                    val safeScheme = schemePrefix?.takeIf { s ->
                        s.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }
                    }
                    val message = if (safeScheme != null) {
                        "Invalid PostgreSQL URL scheme '$safeScheme' (expected 'postgresql' or 'postgres')"
                    } else {
                        "Invalid PostgreSQL URL: missing or unsupported scheme (expected 'postgresql://' or 'postgres://')"
                    }
                    throw IllegalArgumentException(message)
                }
            }
            val withoutFragment = withoutScheme.substringBefore('#')
            val (mainPart, queryPart) = withoutFragment.split('?', limit = 2).let {
                it[0] to it.getOrNull(1)
            }
            val (authority, rawPathPart) = mainPart.split('/', limit = 2).let {
                it[0] to it.getOrNull(1)
            }
            val (userInfo, hostPort) = if ('@' in authority) {
                authority.substringBeforeLast('@') to authority.substringAfterLast('@')
            } else {
                null to authority
            }

            var user = if (userInfo != null) {
                percentDecode(userInfo.substringBefore(':')).ifEmpty { "postgres" }
            } else {
                "postgres"
            }
            var password = if (userInfo != null && ':' in userInfo) {
                percentDecode(userInfo.substringAfter(':'))
            } else {
                ""
            }

            val parsedHostPort = parseHostPort(hostPort)
            var host = parsedHostPort.host
            var port = parsedHostPort.port
            val hasExplicitPort = parsedHostPort.hasExplicitPort
            var database = rawPathPart?.let { percentDecode(it) }?.ifEmpty { null } ?: "postgres"
            var sslMode = PgSslMode.DISABLE
            var explicitSslMode = false
            var applicationName = "exposed-kmp"
            var connectTimeoutMs = 10_000L
            var socketTimeoutMs = 0L
            var maxConnections = 10
            var allowCleartextAuth = false
            val extra = LinkedHashMap<String, String>()

            if (!queryPart.isNullOrEmpty()) {
                for (kv in queryPart.split('&')) {
                    if (kv.isBlank()) continue
                    val eqIdx = kv.indexOf('=')
                    val key = percentDecode(if (eqIdx >= 0) kv.substring(0, eqIdx) else kv)
                    val value = percentDecode(if (eqIdx >= 0) kv.substring(eqIdx + 1) else "")
                    val lowerKey = key.lowercase()
                    when (lowerKey) {
                        "sslmode" -> {
                            sslMode = PgSslMode.parse(value)
                            explicitSslMode = true
                        }
                        "ssl" -> when (value.trim().lowercase()) {
                            "true", "1", "yes", "on" -> {
                                if (sslMode == PgSslMode.DISABLE || sslMode == PgSslMode.PREFER) {
                                    sslMode = PgSslMode.REQUIRE
                                }
                            }
                            "false", "0", "no", "off" -> {
                                if (!explicitSslMode) {
                                    sslMode = PgSslMode.DISABLE
                                }
                            }
                            else -> throw IllegalArgumentException("Invalid boolean value for ssl parameter")
                        }
                        "sslrootcert", "sslcert", "sslkey", "sslcrl", "sslpassword" -> {
                            throw IllegalArgumentException(
                                "Unsupported PostgreSQL security URL parameter '$lowerKey': " +
                                    "custom TLS certificate, key, and CRL configuration is not supported"
                            )
                        }
                        "channel_binding" -> {
                            val normalized = value.trim().lowercase()
                            if (normalized != "disable" && normalized != "prefer") {
                                throw IllegalArgumentException(
                                    "Unsupported PostgreSQL channel_binding mode: only 'disable' and 'prefer' are supported"
                                )
                            }
                        }
                        "gssencmode" -> {
                            val normalized = value.trim().lowercase()
                            if (normalized != "disable" && normalized != "prefer") {
                                throw IllegalArgumentException(
                                    "Unsupported PostgreSQL gssencmode: only 'disable' and 'prefer' are supported"
                                )
                            }
                        }
                        "allow_cleartext_auth" -> allowCleartextAuth = when (value.trim().lowercase()) {
                            "true", "1", "yes", "on" -> true
                            "false", "0", "no", "off" -> false
                            else -> throw IllegalArgumentException("Invalid boolean value for allow_cleartext_auth parameter")
                        }
                        "connect_timeout", "connecttimeout" -> {
                            val sec = value.toLongOrNull()
                                ?: throw IllegalArgumentException("Invalid connect_timeout parameter")
                            require(sec in 0L..MAX_TIMEOUT_SECONDS) {
                                "connect_timeout must be in 0..$MAX_TIMEOUT_SECONDS seconds"
                            }
                            connectTimeoutMs = sec * 1000L
                        }
                        "socket_timeout", "sockettimeout" -> {
                            val sec = value.toLongOrNull()
                                ?: throw IllegalArgumentException("Invalid socket_timeout parameter")
                            require(sec in 0L..MAX_TIMEOUT_SECONDS) {
                                "socket_timeout must be in 0..$MAX_TIMEOUT_SECONDS seconds"
                            }
                            socketTimeoutMs = sec * 1000L
                        }
                        "application_name", "applicationname" -> if (value.isNotEmpty()) applicationName = value
                        "user" -> if (userInfo == null && value.isNotEmpty()) user = value
                        "password" -> if (userInfo == null || ':' !in userInfo) password = value
                        "dbname" -> if (rawPathPart.isNullOrEmpty() && value.isNotEmpty()) database = value
                        "host" -> if (hostPort.isEmpty() && value.isNotEmpty()) host = value
                        "port" -> if (!hasExplicitPort && value.isNotEmpty()) {
                            port = value.toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid PostgreSQL port parameter")
                        }
                        "max_connections" -> {
                            maxConnections = value.toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid max_connections parameter")
                        }
                        else -> if (lowerKey !in CLIENT_ONLY_URL_PARAMS) {
                            extra[key] = value
                        }
                    }
                }
            }

            return PgConfig(
                host = host,
                port = port,
                database = database,
                user = user,
                password = password,
                applicationName = applicationName,
                maxConnections = maxConnections,
                sslMode = sslMode,
                connectTimeoutMs = connectTimeoutMs,
                socketTimeoutMs = socketTimeoutMs,
                extraParams = extra,
                allowCleartextAuth = allowCleartextAuth
            )
        }

        private fun parseHostPort(hostPort: String): ParsedHostPort {
            if (hostPort.isEmpty()) return ParsedHostPort("localhost", 5432, hasExplicitPort = false)
            if (hostPort.startsWith('[')) {
                val closeBracket = hostPort.indexOf(']')
                require(closeBracket > 1) { "Malformed IPv6 host literal in PostgreSQL URL" }
                val ipv6Host = percentDecode(hostPort.substring(1, closeBracket))
                val remainder = hostPort.substring(closeBracket + 1)
                return when {
                    remainder.isEmpty() -> ParsedHostPort(ipv6Host, 5432, hasExplicitPort = false)
                    remainder.startsWith(':') -> {
                        val portStr = remainder.substring(1)
                        require(portStr.isNotEmpty()) { "Empty port in PostgreSQL URL" }
                        val port = portStr.toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid port in PostgreSQL URL")
                        ParsedHostPort(ipv6Host, port, hasExplicitPort = true)
                    }
                    else -> throw IllegalArgumentException("Unexpected characters after IPv6 host in PostgreSQL URL")
                }
            }
            val colonIdx = hostPort.indexOf(':')
            if (colonIdx < 0) {
                return ParsedHostPort(
                    host = percentDecode(hostPort).ifEmpty { "localhost" },
                    port = 5432,
                    hasExplicitPort = false
                )
            }
            require(hostPort.indexOf(':', colonIdx + 1) < 0) {
                "Unbracketed IPv6 address or multiple ':' in PostgreSQL URL host"
            }
            val host = percentDecode(hostPort.substring(0, colonIdx)).ifEmpty { "localhost" }
            val portStr = hostPort.substring(colonIdx + 1)
            require(portStr.isNotEmpty()) { "Empty port in PostgreSQL URL" }
            val port = portStr.toIntOrNull()
                ?: throw IllegalArgumentException("Invalid port in PostgreSQL URL")
            return ParsedHostPort(host, port, hasExplicitPort = true)
        }

        internal fun percentDecode(input: String): String {
            if ('%' !in input) return input
            val bytes = ByteArray(input.length)
            var outLen = 0
            var i = 0
            try {
                while (i < input.length) {
                    val c = input[i]
                    if (c == '%') {
                        require(i + 2 < input.length) { "Truncated percent-encoding in PostgreSQL URL at offset $i" }
                        val hi = input[i + 1].digitToIntOrNull(16)
                            ?: throw IllegalArgumentException("Invalid hex digit in percent-encoding at offset $i")
                        val lo = input[i + 2].digitToIntOrNull(16)
                            ?: throw IllegalArgumentException("Invalid hex digit in percent-encoding at offset $i")
                        bytes[outLen++] = ((hi shl 4) or lo).toByte()
                        i += 3
                    } else if (c.code < 0x80) {
                        bytes[outLen++] = c.code.toByte()
                        i++
                    } else {
                        return percentDecodeGeneral(input)
                    }
                }
                return try {
                    bytes.decodeToString(0, outLen, throwOnInvalidSequence = true)
                } catch (e: CharacterCodingException) {
                    throw IllegalArgumentException("Invalid UTF-8 byte sequence in PostgreSQL URL component", e)
                }
            } finally {
                bytes.fill(0)
            }
        }

        private fun percentDecodeGeneral(input: String): String {
            val out = Buffer()
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '%') {
                    require(i + 2 < input.length) { "Truncated percent-encoding in PostgreSQL URL at offset $i" }
                    val hi = input[i + 1].digitToIntOrNull(16)
                        ?: throw IllegalArgumentException("Invalid hex digit in percent-encoding at offset $i")
                    val lo = input[i + 2].digitToIntOrNull(16)
                        ?: throw IllegalArgumentException("Invalid hex digit in percent-encoding at offset $i")
                    out.writeByte(((hi shl 4) or lo).toByte())
                    i += 3
                } else if (c.code < 0x80) {
                    out.writeByte(c.code.toByte())
                    i++
                } else {
                    val start = i
                    while (i < input.length && input[i] != '%' && input[i].code >= 0x80) {
                        i++
                    }
                    val chunk = try {
                        input.encodeToByteArray(start, i, throwOnInvalidSequence = true)
                    } catch (e: CharacterCodingException) {
                        throw IllegalArgumentException("Invalid Unicode sequence in PostgreSQL URL component", e)
                    }
                    try {
                        out.write(chunk)
                    } finally {
                        chunk.fill(0)
                    }
                }
            }
            val bytes = out.readByteArray()
            return try {
                bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (e: CharacterCodingException) {
                throw IllegalArgumentException("Invalid UTF-8 byte sequence in PostgreSQL URL component", e)
            } finally {
                bytes.fill(0)
            }
        }
    }
}
