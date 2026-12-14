package org.jetbrains.exposed.v1.driver.postgres

/**
 * SSL/TLS negotiation mode matching PostgreSQL `libpq` `sslmode` semantics.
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
    val extraParams: Map<String, String> = emptyMap()
) {
    init {
        require(port in 1..65535) { "PostgreSQL port must be in 1..65535, got $port" }
        require(maxConnections >= 1) { "maxConnections must be >= 1, got $maxConnections" }
        require(connectTimeoutMs >= 0L) { "connectTimeoutMs must be >= 0, got $connectTimeoutMs" }
        require(socketTimeoutMs >= 0L) { "socketTimeoutMs must be >= 0, got $socketTimeoutMs" }
        require('\u0000' !in user) { "PostgreSQL user must not contain NUL byte" }
        require('\u0000' !in database) { "PostgreSQL database must not contain NUL byte" }
        require('\u0000' !in applicationName) { "PostgreSQL applicationName must not contain NUL byte" }
        for ((k, v) in extraParams) {
            require('\u0000' !in k && '\u0000' !in v) { "PostgreSQL startup parameter must not contain NUL byte" }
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
            "connectTimeoutMs=$connectTimeoutMs, socketTimeoutMs=$socketTimeoutMs, extraParams=$extraParams)"
    }

    companion object {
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
            "user",
            "password",
            "max_connections"
        )

        /**
         * Parses a PostgreSQL connection URL of the form:
         * `postgresql://[user[:password]@][host|:port|\[ipv6\]:port][/database][?key=value&...]`
         *
         * Supports RFC 3986 percent-encoding, IPv6 bracketed host literals, and standard `libpq`
         * client options (`sslmode`, `ssl`, `connect_timeout`, `socket_timeout`, `application_name`, etc.),
         * which are stripped from PostgreSQL server startup GUC parameters (`extraParams`).
         */
        fun fromUrl(url: String): PgConfig {
            val withoutScheme = when {
                url.startsWith("postgresql://") -> url.removePrefix("postgresql://")
                url.startsWith("postgres://") -> url.removePrefix("postgres://")
                else -> throw IllegalArgumentException("Invalid PostgreSQL URL scheme: $url")
            }
            val (mainPart, queryPart) = withoutScheme.split('?', limit = 2).let {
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

            val (parsedHost, parsedPort) = parseHostPort(hostPort)
            var host = parsedHost
            var port = parsedPort
            var database = rawPathPart?.let { percentDecode(it) }?.ifEmpty { null } ?: "postgres"
            var sslMode = PgSslMode.DISABLE
            var applicationName = "exposed-kmp"
            var connectTimeoutMs = 10_000L
            var socketTimeoutMs = 0L
            var maxConnections = 10
            val extra = LinkedHashMap<String, String>()

            if (!queryPart.isNullOrEmpty()) {
                for (kv in queryPart.split('&')) {
                    if (kv.isBlank()) continue
                    val eqIdx = kv.indexOf('=')
                    val key = percentDecode(if (eqIdx >= 0) kv.substring(0, eqIdx) else kv)
                    val value = percentDecode(if (eqIdx >= 0) kv.substring(eqIdx + 1) else "")
                    val lowerKey = key.lowercase()
                    when (lowerKey) {
                        "sslmode" -> sslMode = PgSslMode.parse(value)
                        "ssl" -> sslMode = when (value.lowercase()) {
                            "true", "1", "yes", "on" -> PgSslMode.REQUIRE
                            "false", "0", "no", "off" -> PgSslMode.DISABLE
                            else -> throw IllegalArgumentException("Invalid boolean value for ssl parameter: '$value'")
                        }
                        "connect_timeout", "connecttimeout" -> {
                            val sec = value.toLongOrNull()
                                ?: throw IllegalArgumentException("Invalid connect_timeout: '$value'")
                            require(sec >= 0L) { "connect_timeout must be >= 0, got $sec" }
                            connectTimeoutMs = sec * 1000L
                        }
                        "socket_timeout", "sockettimeout" -> {
                            val sec = value.toLongOrNull()
                                ?: throw IllegalArgumentException("Invalid socket_timeout: '$value'")
                            require(sec >= 0L) { "socket_timeout must be >= 0, got $sec" }
                            socketTimeoutMs = sec * 1000L
                        }
                        "application_name", "applicationname" -> if (value.isNotEmpty()) applicationName = value
                        "user" -> if (userInfo == null && value.isNotEmpty()) user = value
                        "password" -> if (userInfo == null || ':' !in userInfo) password = value
                        "dbname" -> if (rawPathPart.isNullOrEmpty() && value.isNotEmpty()) database = value
                        "host" -> if (hostPort.isEmpty() && value.isNotEmpty()) host = value
                        "port" -> if (':' !in hostPort && value.isNotEmpty()) {
                            port = value.toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid PostgreSQL port: '$value'")
                        }
                        "max_connections" -> {
                            maxConnections = value.toIntOrNull()
                                ?: throw IllegalArgumentException("Invalid max_connections: '$value'")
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
                extraParams = extra
            )
        }

        private fun parseHostPort(hostPort: String): Pair<String, Int> {
            if (hostPort.isEmpty()) return "localhost" to 5432
            if (hostPort.startsWith('[')) {
                val closeBracket = hostPort.indexOf(']')
                require(closeBracket > 1) { "Malformed IPv6 host literal in PostgreSQL URL: '$hostPort'" }
                val ipv6Host = hostPort.substring(1, closeBracket)
                val remainder = hostPort.substring(closeBracket + 1)
                val port = when {
                    remainder.isEmpty() -> 5432
                    remainder.startsWith(':') -> {
                        val portStr = remainder.substring(1)
                        require(portStr.isNotEmpty()) { "Empty port in PostgreSQL URL: '$hostPort'" }
                        portStr.toIntOrNull() ?: throw IllegalArgumentException("Invalid port in PostgreSQL URL: '$portStr'")
                    }
                    else -> throw IllegalArgumentException("Unexpected characters after IPv6 host in PostgreSQL URL: '$hostPort'")
                }
                return ipv6Host to port
            }
            val colonIdx = hostPort.indexOf(':')
            if (colonIdx < 0) {
                return percentDecode(hostPort).ifEmpty { "localhost" } to 5432
            }
            require(hostPort.indexOf(':', colonIdx + 1) < 0) {
                "Unbracketed IPv6 address or multiple ':' in PostgreSQL URL host: '$hostPort'"
            }
            val host = percentDecode(hostPort.substring(0, colonIdx)).ifEmpty { "localhost" }
            val portStr = hostPort.substring(colonIdx + 1)
            require(portStr.isNotEmpty()) { "Empty port in PostgreSQL URL: '$hostPort'" }
            val port = portStr.toIntOrNull()
                ?: throw IllegalArgumentException("Invalid port in PostgreSQL URL: '$portStr'")
            return host to port
        }

        internal fun percentDecode(input: String): String {
            if ('%' !in input) return input
            val bytes = ByteArray(input.length)
            var outLen = 0
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '%') {
                    require(i + 2 < input.length) { "Truncated percent-encoding in PostgreSQL URL: '$input'" }
                    val hi = input[i + 1].digitToIntOrNull(16)
                        ?: throw IllegalArgumentException("Invalid hex digit in percent-encoding: '$input'")
                    val lo = input[i + 2].digitToIntOrNull(16)
                        ?: throw IllegalArgumentException("Invalid hex digit in percent-encoding: '$input'")
                    bytes[outLen++] = ((hi shl 4) or lo).toByte()
                    i += 3
                } else {
                    val encoded = c.toString().encodeToByteArray()
                    for (b in encoded) {
                        if (outLen == bytes.size) {
                            // Unreachable since encoded ASCII is 1 byte and non-ASCII grows only if mixed; fallback below
                            return percentDecodeGeneral(input)
                        }
                        bytes[outLen++] = b
                    }
                    i++
                }
            }
            return bytes.decodeToString(0, outLen)
        }

        private fun percentDecodeGeneral(input: String): String {
            val out = mutableListOf<Byte>()
            var i = 0
            while (i < input.length) {
                val c = input[i]
                if (c == '%') {
                    require(i + 2 < input.length) { "Truncated percent-encoding in PostgreSQL URL: '$input'" }
                    val hi = input[i + 1].digitToIntOrNull(16)
                        ?: throw IllegalArgumentException("Invalid hex digit in percent-encoding: '$input'")
                    val lo = input[i + 2].digitToIntOrNull(16)
                        ?: throw IllegalArgumentException("Invalid hex digit in percent-encoding: '$input'")
                    out.add(((hi shl 4) or lo).toByte())
                    i += 3
                } else {
                    for (b in c.toString().encodeToByteArray()) out.add(b)
                    i++
                }
            }
            return out.toByteArray().decodeToString()
        }
    }
}
