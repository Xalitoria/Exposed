package org.jetbrains.exposed.v1.driver.postgres

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.exceptions.SqlException
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds

private val sharedSelectorManager: SelectorManager by lazy { SelectorManager(Dispatchers.IO) }

private class KtorNativePgTransport(
    private val socket: Socket,
    private val input: ByteReadChannel,
    private val output: ByteWriteChannel
) : PgTransport {
    private val closed = AtomicBoolean(false)

    override suspend fun write(bytes: ByteArray) {
        check(!closed.load()) { "PostgreSQL transport is closed" }
        output.writeFully(bytes)
    }

    override suspend fun flush() {
        check(!closed.load()) { "PostgreSQL transport is closed" }
        output.flush()
    }

    override suspend fun readExact(count: Int): ByteArray {
        require(count >= 0) { "readExact count must be >= 0, got $count" }
        check(!closed.load()) { "PostgreSQL transport is closed" }
        if (count == 0) return ByteArray(0)
        val buf = ByteArray(count)
        input.readFully(buf, 0, count)
        return buf
    }

    override suspend fun upgradeToTls(host: String, sslMode: PgSslMode): PgTransport {
        throw UnsupportedOperationException(
            "In-place TLS upgrade (sslMode=$sslMode) is not yet supported by Ktor Native sockets. " +
                "Register a TLS-capable PgTransportFactory via PgTransportRegistry.factory, connect through a local TLS proxy, or use sslMode=DISABLE."
        )
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable) {
            // Do not call output.flushAndClose() concurrently with active I/O; do not close the shared selector.
            runCatching { socket.close() }
        }
    }
}

actual fun defaultPgTransportFactory(): PgTransportFactory = object : PgTransportFactory {
    override suspend fun connect(host: String, port: Int): PgTransport =
        connect(host, port, PgConnectOptions())

    override suspend fun connect(host: String, port: Int, options: PgConnectOptions): PgTransport {
        val selector = sharedSelectorManager
        var socket: Socket? = null
        try {
            val connectBlock: suspend () -> Socket = {
                aSocket(selector).tcp().connect(host, port) {
                    noDelay = true
                    if (options.socketTimeoutMs > 0L) {
                        socketTimeout = options.socketTimeoutMs
                    }
                }
            }
            val opened = if (options.connectTimeoutMs > 0L) {
                try {
                    withTimeout(options.connectTimeoutMs.milliseconds) {
                        connectBlock().also { s -> socket = s }
                    }
                } catch (e: TimeoutCancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                    throw SqlException("Connection to PostgreSQL timed out after ${options.connectTimeoutMs}ms", e)
                }
            } else {
                connectBlock().also { s -> socket = s }
            }
            return KtorNativePgTransport(
                socket = opened,
                input = opened.openReadChannel(),
                output = opened.openWriteChannel(autoFlush = false)
            )
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching { socket?.close() }
            }
            throw t
        }
    }
}
