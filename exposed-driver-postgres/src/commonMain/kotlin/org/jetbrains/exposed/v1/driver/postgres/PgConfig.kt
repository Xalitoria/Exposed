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
 * @property allowMd5Auth When `false` (default), [PostgresDriver] refuses `AuthenticationMD5Password`
 * challenges on non-TLS connections to reduce downgrade risk. Set to `true` (or pass `?allow_md5_auth=true`)
 * only for trusted local networks or legacy servers without TLS.
 * @property maxScramIterations Maximum accepted SCRAM-SHA-256 PBKDF2 iteration count in
 * `[MIN_SCRAM_ITERATIONS..MAX_SCRAM_ITERATIONS]` (default [DEFAULT_MAX_SCRAM_ITERATIONS]).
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
    val allowCleartextAuth: Boolean = false,
    val allowMd5Auth: Boolean = false,
    val maxScramIterations: Int = DEFAULT_MAX_SCRAM_ITERATIONS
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
        require(maxScramIterations in MIN_SCRAM_ITERATIONS..MAX_SCRAM_ITERATIONS) {
            "maxScramIterations must be in $MIN_SCRAM_ITERATIONS..$MAX_SCRAM_ITERATIONS, got $maxScramIterations"
        }
        for ((k, v) in extraParams) {
            require(k.isNotBlank()) { "PostgreSQL startup parameter key must not be blank" }
            require('\u0000' !in k && '\u0000' !in v) { "PostgreSQL startup parameter must not contain NUL byte" }
            val lower = k.lowercase()
            require(lower !in PROTECTED_STARTUP_PARAMS) {
                "PostgreSQL startup parameter '$k' is managed by the driver and cannot be overridden via extraParams"
            }
            if (lower == "options") {
                validatePgOptions(v)
            }
        }
    }

    val url: String
        get() {
            val formattedHost = if (':' in host) {
                val bare = if (host.startsWith('[') && host.endsWith(']')) {
                    host.substring(1, host.length - 1)
                } else {
                    host
                }
                "[${bare.replace("%", "%25")}]"
            } else {
                host
            }
            val encodedDb = percentEncodePathSegment(database)
            return "postgresql://$formattedHost:$port/$encodedDb"
        }

    override fun toString(): String {
        val redacted = if (password.isEmpty()) "" else "***"
        return "PgConfig(host=$host, port=$port, database=$database, user=$user, password=$redacted, " +
            "applicationName=$applicationName, maxConnections=$maxConnections, sslMode=$sslMode, " +
            "connectTimeoutMs=$connectTimeoutMs, socketTimeoutMs=$socketTimeoutMs, extraParams=$extraParams, " +
            "allowCleartextAuth=$allowCleartextAuth, allowMd5Auth=$allowMd5Auth, maxScramIterations=$maxScramIterations)"
    }

    companion object {
        private const val MAX_TIMEOUT_SECONDS = Long.MAX_VALUE / 1000L

        const val MIN_SCRAM_ITERATIONS: Int = 4096
        const val DEFAULT_MAX_SCRAM_ITERATIONS: Int = 100_000
        const val MAX_SCRAM_ITERATIONS: Int = 1_000_000

        internal val PROTECTED_STARTUP_PARAMS = setOf(
            "user",
            "database",
            "client_encoding",
            "datestyle",
            "bytea_output",
            "standard_conforming_strings"
        )

        private val UNSUPPORTED_URL_PARAMS = setOf(
            "hostaddr",
            "sslnegotiation",
            "target_session_attrs",
            "service",
            "passfile",
            "krbsrvname",
            "sslcompression",
            "sslcrldir",
            "require_auth",
            "requirepeer",
            "sslminprotocolversion",
            "sslmaxprotocolversion",
            "sslkeylogfile"
        )

        private val CLIENT_ONLY_URL_PARAMS = setOf(
            "sslmode",
            "ssl",
            "sslcert",
            "sslkey",
            "sslrootcert",
            "sslcrl",
            "sslpassword",
            "connect_timeout",
            "connecttimeout",
            "socket_timeout",
            "sockettimeout",
            "application_name",
            "applicationname",
            "allow_cleartext_auth",
            "allow_md5_auth",
            "max_scram_iterations",
            "channel_binding",
            "gssencmode",
            "host",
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
            val hasExplicitHost: Boolean,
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
         * - `ssl` and `sslmode` are reconciled once after parsing all query parameters (order-independent):
         *   `ssl=true` upgrades omitted/[PgSslMode.DISABLE]/[PgSslMode.PREFER] to [PgSslMode.REQUIRE] and never
         *   downgrades a stricter `sslmode`; `ssl=false` never downgrades an explicit `sslmode`.
         * - `allow_cleartext_auth=true` and `allow_md5_auth=true` enable cleartext / MD5 password auth over non-TLS connections.
         * - `max_scram_iterations` overrides [PgConfig.maxScramIterations].
         * - **Fail-closed security/routing parameters**: `sslrootcert`, `sslcert`, `sslkey`, `sslcrl`, `sslpassword`,
         *   `hostaddr`, `sslnegotiation`, `target_session_attrs`, `service`, `passfile`, `krbsrvname`, `sslcompression`,
         *   `sslcrldir`, `require_auth`, `requirepeer`, `sslminprotocolversion`, `sslmaxprotocolversion`, `sslkeylogfile`,
         *   `channel_binding` (other than `disable` or `prefer`), and `gssencmode` (other than `disable` or
         *   `prefer`) are unsupported and throw [IllegalArgumentException] without echoing parameter values.
         * - Other recognized `libpq` client-only parameters are stripped from [extraParams].
         * - Parse errors never echo raw URLs, credentials, or percent-encoded tokens.
         */
        fun fromUrl(url: String): PgConfig {
            val withoutScheme = when {
                url.startsWith("postgresql://", ignoreCase = true) -> url.substring("postgresql://".length)
                url.startsWith("postgres://", ignoreCase = true) -> url.substring("postgres://".length)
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

            val decodedUser = userInfo?.substringBefore(':')?.let { percentDecode(it) }?.ifEmpty { null }
            var user = decodedUser ?: "postgres"
            val hasExplicitPassword = userInfo != null && ':' in userInfo
            var password = if (userInfo != null && ':' in userInfo) {
                percentDecode(userInfo.substringAfter(':'))
            } else {
                ""
            }

            val parsedHostPort = parseHostPort(hostPort)
            var host = parsedHostPort.host
            var port = parsedHostPort.port
            val hasExplicitHost = parsedHostPort.hasExplicitHost
            val hasExplicitPort = parsedHostPort.hasExplicitPort
            var database = rawPathPart?.let { percentDecode(it) }?.ifEmpty { null } ?: "postgres"
            var parsedSslMode: PgSslMode? = null
            var sslFlag: Boolean? = null
            var applicationName = "exposed-kmp"
            var connectTimeoutMs = 10_000L
            var socketTimeoutMs = 0L
            var maxConnections = 10
            var allowCleartextAuth = false
            var allowMd5Auth = false
            var maxScramIterations = DEFAULT_MAX_SCRAM_ITERATIONS
            val extra = LinkedHashMap<String, String>()

            if (!queryPart.isNullOrEmpty()) {
                for (kv in queryPart.split('&')) {
                    if (kv.isBlank()) continue
                    val eqIdx = kv.indexOf('=')
                    val key = percentDecode(if (eqIdx >= 0) kv.substring(0, eqIdx) else kv)
                    val value = percentDecode(if (eqIdx >= 0) kv.substring(eqIdx + 1) else "")
                    val lowerKey = key.lowercase()
                    when (lowerKey) {
                        "sslmode" -> parsedSslMode = PgSslMode.parse(value)
                        "ssl" -> sslFlag = parseBooleanParam(value, "ssl")
                        "sslrootcert", "sslcert", "sslkey", "sslcrl", "sslpassword" -> {
                            throw IllegalArgumentException(
                                "Unsupported PostgreSQL security URL parameter '$lowerKey': " +
                                    "custom TLS certificate, key, and CRL configuration is not supported"
                            )
                        }
                        in UNSUPPORTED_URL_PARAMS -> {
                            throw IllegalArgumentException(
                                "Unsupported PostgreSQL security/routing URL parameter '$lowerKey'"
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
                        "allow_cleartext_auth" -> allowCleartextAuth = parseBooleanParam(value, "allow_cleartext_auth")
                        "allow_md5_auth" -> allowMd5Auth = parseBooleanParam(value, "allow_md5_auth")
                        "max_scram_iterations" -> {
                            maxScramIterations = value.toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid max_scram_iterations parameter")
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
                        "user" -> if (decodedUser == null && value.isNotEmpty()) user = value
                        "password" -> if (!hasExplicitPassword) password = value
                        "dbname" -> if (rawPathPart.isNullOrEmpty() && value.isNotEmpty()) database = value
                        "host" -> if (!hasExplicitHost && value.isNotEmpty()) {
                            require(',' !in value) { "Multiple hosts in PostgreSQL URL are not supported" }
                            host = if (value.startsWith('[')) {
                                require(value.endsWith(']') && value.length > 2) {
                                    "Malformed IPv6 host literal in PostgreSQL URL"
                                }
                                value.substring(1, value.length - 1)
                            } else {
                                value
                            }
                        }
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

            val sslMode = when {
                sslFlag == true -> when (parsedSslMode) {
                    null, PgSslMode.DISABLE, PgSslMode.PREFER -> PgSslMode.REQUIRE
                    PgSslMode.REQUIRE, PgSslMode.VERIFY_CA, PgSslMode.VERIFY_FULL -> parsedSslMode
                }
                parsedSslMode != null -> parsedSslMode
                else -> PgSslMode.DISABLE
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
                allowCleartextAuth = allowCleartextAuth,
                allowMd5Auth = allowMd5Auth,
                maxScramIterations = maxScramIterations
            )
        }

        private fun parseBooleanParam(value: String, paramName: String): Boolean = when (value.trim().lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> throw IllegalArgumentException("Invalid boolean value for $paramName parameter")
        }

        private fun validatePgOptions(raw: String) {
            val tokens = splitPgOptions(raw)
            var i = 0
            while (i < tokens.size) {
                val token = tokens[i]
                when {
                    token.startsWith("--") && token.length > 2 -> {
                        checkOptionAssignment(token.substring(2))
                    }
                    token.startsWith("-") && !token.startsWith("--") && token.length >= 2 -> {
                        var j = 1
                        while (j < token.length) {
                            val flag = token[j]
                            if (flag == 'c') {
                                val assignment = if (j + 1 < token.length) {
                                    token.substring(j + 1)
                                } else if (i + 1 < tokens.size) {
                                    tokens[++i]
                                } else {
                                    break
                                }
                                checkOptionAssignment(assignment)
                                break
                            }
                            if (flag in POSTGRES_FLAGS_WITH_ARG) {
                                if (j + 1 == token.length && i + 1 < tokens.size) {
                                    i++
                                }
                                break
                            }
                            j++
                        }
                    }
                }
                i++
            }
        }

        private val POSTGRES_FLAGS_WITH_ARG = setOf(
            'B', 'C', 'D', 'd', 'f', 'h', 'k', 'N', 'p', 'r', 'S', 'T', 't', 'W'
        )

        private fun checkOptionAssignment(assignment: String) {
            val key = assignment.substringBefore('=').trim().lowercase()
            require(key !in PROTECTED_STARTUP_PARAMS) {
                "PostgreSQL startup parameter '$key' is managed by the driver and cannot be overridden via options"
            }
        }

        private fun splitPgOptions(raw: String): List<String> {
            val tokens = mutableListOf<String>()
            val current = StringBuilder()
            var inToken = false
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                when {
                    ch == '\\' -> {
                        inToken = true
                        if (i + 1 < raw.length) {
                            current.append(raw[i + 1])
                            i += 2
                        } else {
                            i++
                        }
                    }
                    ch.isWhitespace() -> {
                        if (inToken) {
                            tokens.add(current.toString())
                            current.setLength(0)
                            inToken = false
                        }
                        i++
                    }
                    else -> {
                        inToken = true
                        current.append(ch)
                        i++
                    }
                }
            }
            if (inToken) {
                tokens.add(current.toString())
            }
            return tokens
        }

        private fun parseHostPort(hostPort: String): ParsedHostPort {
            if (hostPort.isEmpty()) {
                return ParsedHostPort("localhost", 5432, hasExplicitHost = false, hasExplicitPort = false)
            }
            require(',' !in hostPort) { "Multiple hosts in PostgreSQL URL are not supported" }
            if (hostPort.startsWith('[')) {
                val closeBracket = hostPort.indexOf(']')
                require(closeBracket > 1) { "Malformed IPv6 host literal in PostgreSQL URL" }
                val ipv6Host = percentDecode(hostPort.substring(1, closeBracket))
                require(',' !in ipv6Host) { "Multiple hosts in PostgreSQL URL are not supported" }
                val remainder = hostPort.substring(closeBracket + 1)
                return when {
                    remainder.isEmpty() -> {
                        ParsedHostPort(ipv6Host, 5432, hasExplicitHost = true, hasExplicitPort = false)
                    }
                    remainder.startsWith(':') -> {
                        val portStr = remainder.substring(1)
                        require(portStr.isNotEmpty()) { "Empty port in PostgreSQL URL" }
                        val port = portStr.toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid port in PostgreSQL URL")
                        ParsedHostPort(ipv6Host, port, hasExplicitHost = true, hasExplicitPort = true)
                    }
                    else -> throw IllegalArgumentException("Unexpected characters after IPv6 host in PostgreSQL URL")
                }
            }
            val colonIdx = hostPort.indexOf(':')
            if (colonIdx < 0) {
                val decoded = percentDecode(hostPort)
                require(',' !in decoded) { "Multiple hosts in PostgreSQL URL are not supported" }
                return ParsedHostPort(
                    host = decoded.ifEmpty { "localhost" },
                    port = 5432,
                    hasExplicitHost = decoded.isNotEmpty(),
                    hasExplicitPort = false
                )
            }
            require(hostPort.indexOf(':', colonIdx + 1) < 0) {
                "Unbracketed IPv6 address or multiple ':' in PostgreSQL URL host"
            }
            val decodedHost = percentDecode(hostPort.substring(0, colonIdx))
            require(',' !in decodedHost) { "Multiple hosts in PostgreSQL URL are not supported" }
            val portStr = hostPort.substring(colonIdx + 1)
            require(portStr.isNotEmpty()) { "Empty port in PostgreSQL URL" }
            val port = portStr.toIntOrNull()
                ?: throw IllegalArgumentException("Invalid port in PostgreSQL URL")
            return ParsedHostPort(
                host = decodedHost.ifEmpty { "localhost" },
                port = port,
                hasExplicitHost = decodedHost.isNotEmpty(),
                hasExplicitPort = true
            )
        }

        private fun percentEncodePathSegment(input: String): String {
            var needsEncoding = false
            for (ch in input) {
                if (!isUnreservedUriChar(ch)) {
                    needsEncoding = true
                    break
                }
            }
            if (!needsEncoding) return input
            val bytes = input.encodeToByteArray()
            val hex = "0123456789ABCDEF"
            val sb = StringBuilder(bytes.size + 16)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                val ch = v.toChar()
                if (v < 0x80 && isUnreservedUriChar(ch)) {
                    sb.append(ch)
                } else {
                    sb.append('%').append(hex[v ushr 4]).append(hex[v and 0x0F])
                }
            }
            return sb.toString()
        }

        private fun isUnreservedUriChar(ch: Char): Boolean =
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~'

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
