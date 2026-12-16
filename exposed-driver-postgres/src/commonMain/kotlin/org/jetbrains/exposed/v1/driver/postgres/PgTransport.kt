package org.jetbrains.exposed.v1.driver.postgres

import kotlin.concurrent.atomics.AtomicReference

/**
 * Socket timeout and connection tuning options passed to [PgTransportFactory.connect].
 *
 * @property connectTimeoutMs Maximum time in milliseconds to establish the TCP connection (and complete the TLS
 * handshake on JVM and Node.js). `0` disables the timeout.
 * @property socketTimeoutMs Socket read/idle timeout in milliseconds after connection setup. `0` disables the timeout.
 */
data class PgConnectOptions(
    val connectTimeoutMs: Long = 10_000L,
    val socketTimeoutMs: Long = 0L
)

/**
 * Platform-independent async bidirectional byte transport for the PostgreSQL Wire Protocol v3.0.
 *
 * Default platform implementations:
 * - **JVM**: JDK `Socket` + `SSLSocket` (TLS 1.2/1.3).
 * - **Native**: Ktor TCP sockets (in-place TLS upgrade is **not** yet supported).
 * - **JS (Node.js)**: `node:net` + `node:tls` (TLS 1.2+).
 * - **WasmJS / WasmWasi**: No built-in socket backend; requires registering a [PgTransportFactory] in [PgTransportRegistry].
 */
interface PgTransport {
    suspend fun write(bytes: ByteArray)
    suspend fun flush()
    suspend fun readExact(count: Int): ByteArray
    suspend fun close()

    /**
     * Enables internal read buffering once `SSLRequest` negotiation has completed (or been skipped when
     * TLS is disabled). Transports should refrain from read-ahead buffering before this call to prevent
     * STARTTLS plaintext injection (CVE-2021-23222). Defaults to a no-op.
     */
    fun enableReadBuffering() = Unit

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
 *
 * **Capture timing:** [PostgresDriver] resolves its default [PgTransportFactory] as `PgTransportRegistry.factory ?: defaultPgTransportFactory()`
 * when constructed (so JVM, Native, and JS capture the value at driver creation time). On `wasmJs` and `wasmWasi`,
 * `defaultPgTransportFactory()` delegates dynamically to [PgTransportRegistry.factory] on each `connect` call.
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
