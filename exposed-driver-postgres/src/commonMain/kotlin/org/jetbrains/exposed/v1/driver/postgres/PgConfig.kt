package org.jetbrains.exposed.v1.driver.postgres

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
    val extraParams: Map<String, String> = emptyMap()
) {
    val url: String
        get() = "postgresql://$host:$port/$database"

    companion object {
        /**
         * Parses a PostgreSQL connection URL of the form:
         * `postgresql://[user[:password]@]host[:port]/database[?key=value&...]`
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
            val (authority, pathPart) = mainPart.split('/', limit = 2).let {
                it[0] to it.getOrElse(1) { "postgres" }
            }
            val (userInfo, hostPort) = if ('@' in authority) {
                authority.substringBeforeLast('@') to authority.substringAfterLast('@')
            } else {
                null to authority
            }
            val user = userInfo?.substringBefore(':') ?: "postgres"
            val password = userInfo?.takeIf { ':' in it }?.substringAfter(':') ?: ""
            val host = hostPort.substringBefore(':').ifEmpty { "localhost" }
            val port = hostPort.takeIf { ':' in it }?.substringAfter(':')?.toInt() ?: 5432
            val database = pathPart.ifEmpty { "postgres" }
            val extra = queryPart?.split('&')
                ?.filter { it.isNotBlank() }
                ?.associate { kv ->
                    val parts = kv.split('=', limit = 2)
                    parts[0] to parts.getOrElse(1) { "" }
                }
                ?: emptyMap()
            return PgConfig(
                host = host,
                port = port,
                database = database,
                user = user,
                password = password,
                extraParams = extra
            )
        }
    }
}
