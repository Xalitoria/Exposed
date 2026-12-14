package org.jetbrains.exposed.v1.driver.postgres

import kotlin.concurrent.atomics.AtomicReference

/**
 * Socket timeout and connection tuning options passed to [PgTransportFactory.connect].
 */
data class PgConnectOptions(
    val connectTimeoutMs: Long = 10_000L,
    val socketTimeoutMs: Long = 0L
)

/**
 * Platform-independent async bidirectional byte transport for the PostgreSQL Wire Protocol v3.0.
 *
 * Implementations use JDK sockets + `SSLSocket` on JVM, Ktor TCP sockets on Native,
 * Node.js `node:net` + `node:tls` sockets on JS, and pluggable host transports on WebAssembly (`wasmJs` / `wasmWasi`).
 */
interface PgTransport {
    suspend fun write(bytes: ByteArray)
    suspend fun flush()
    suspend fun readExact(count: Int): ByteArray
    suspend fun close()

    /**
     * Upgrades this plaintext TCP transport in-place to TLS after PostgreSQL responds `'S'` to an `SSLRequest`.
     *
     * Returns the TLS-wrapped [PgTransport] that replaces this transport for the rest of the connection lifecycle.
     */
    suspend fun upgradeToTls(host: String, sslMode: PgSslMode): PgTransport {
        throw UnsupportedOperationException(
            "TLS upgrade (sslMode=$sslMode) is not supported by ${this::class.simpleName}. " +
                "Configure a TLS-capable PgTransportFactory via PgTransportRegistry or use sslMode=DISABLE."
        )
    }
}

/**
 * Factory for establishing [PgTransport] connections to a PostgreSQL server.
 */
interface PgTransportFactory {
    suspend fun connect(host: String, port: Int): PgTransport

    suspend fun connect(host: String, port: Int, options: PgConnectOptions): PgTransport =
        connect(host, port)
}

/**
 * Thread-safe global transport override registry (primarily for WebAssembly host bridges or custom TLS/proxy transports).
 */
object PgTransportRegistry {
    private val factoryRef = AtomicReference<PgTransportFactory?>(null)

    var factory: PgTransportFactory?
        get() = factoryRef.load()
        set(value) {
            factoryRef.store(value)
        }
}

/**
 * Returns the default platform [PgTransportFactory].
 */
expect fun defaultPgTransportFactory(): PgTransportFactory
