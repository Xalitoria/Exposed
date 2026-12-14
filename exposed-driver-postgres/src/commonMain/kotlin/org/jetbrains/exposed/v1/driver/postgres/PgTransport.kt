package org.jetbrains.exposed.v1.driver.postgres

/**
 * Platform-independent async bidirectional byte transport for the PostgreSQL Wire Protocol v3.0.
 *
 * Implementations use Ktor TCP sockets on JVM & Native, Node.js `net` sockets on JS,
 * and pluggable host transports on WebAssembly (`wasmJs` / `wasmWasi`).
 */
interface PgTransport {
    suspend fun write(bytes: ByteArray)
    suspend fun flush()
    suspend fun readExact(count: Int): ByteArray
    suspend fun close()
}

/**
 * Factory for establishing [PgTransport] connections to a PostgreSQL server.
 */
interface PgTransportFactory {
    suspend fun connect(host: String, port: Int): PgTransport
}

/**
 * Global transport override registry (primarily for WebAssembly host bridges or custom TLS/proxy transports).
 */
object PgTransportRegistry {
    var factory: PgTransportFactory? = null
}

/**
 * Returns the default platform [PgTransportFactory].
 */
expect fun defaultPgTransportFactory(): PgTransportFactory
