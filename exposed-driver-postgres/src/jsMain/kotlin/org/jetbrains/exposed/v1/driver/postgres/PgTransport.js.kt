@file:Suppress("UnsafeCastFromDynamic")

package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import org.khronos.webgl.Uint8Array
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private fun loadNodeBuiltin(moduleName: String): dynamic {
    val mod = js(
        """(function(name) {
            if (typeof process !== 'undefined' && typeof process.getBuiltinModule === 'function') {
                return process.getBuiltinModule(name);
            }
            if (typeof require === 'function') {
                return require(name);
            }
            return null;
        })(moduleName)"""
    )
    return mod ?: throw UnsupportedOperationException(
        "Node.js built-in module '$moduleName' is unavailable in this JavaScript runtime. " +
            "Provide a custom PgTransportFactory via PgTransportRegistry.factory."
    )
}

private fun isIpAddressLiteral(host: String): Boolean {
    if (':' in host) return true
    val parts = host.split('.')
    return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
}

private class NodeNetPgTransport(private val socket: dynamic) : PgTransport {
    private class PendingRead(
        val needed: Int,
        val continuation: CancellableContinuation<ByteArray>
    )

    private val chunks = ArrayDeque<Uint8Array>()
    private var headOffset: Int = 0
    private var bufferedBytes: Int = 0
    private var paused: Boolean = false

    private var pendingRead: PendingRead? = null
    private val pendingWrites = mutableListOf<CancellableContinuation<Unit>>()
    private var socketError: Throwable? = null
    private var eof: Boolean = false
    private var closed: Boolean = false

    private val onData: (dynamic) -> Unit = { chunk: dynamic ->
        val len = (chunk.length as Int)
        if (len > 0) {
            val view: Uint8Array = js("new Uint8Array(chunk.buffer, chunk.byteOffset, chunk.byteLength)")
            chunks.addLast(view)
            bufferedBytes += len
            if (!paused && bufferedBytes >= HIGH_WATER_MARK) {
                paused = true
                socket.pause()
            }
            tryCompletePendingRead()
        }
    }

    private val onError: (dynamic) -> Unit = { err: dynamic ->
        val ex = RuntimeException(err?.message?.toString() ?: "Node TCP socket error")
        if (socketError == null) socketError = ex
        failAllPendingWrites(ex)
        tryCompletePendingRead()
    }

    private val onEnd: () -> Unit = {
        eof = true
        tryCompletePendingRead()
    }

    private val onClose: () -> Unit = {
        eof = true
        val closeEx = socketError ?: IllegalStateException("PostgreSQL socket closed unexpectedly")
        failAllPendingWrites(closeEx)
        tryCompletePendingRead()
    }

    private val onTimeout: () -> Unit = {
        val ex = RuntimeException("PostgreSQL socket read/write timed out")
        if (socketError == null) socketError = ex
        failAllPendingWrites(ex)
        tryCompletePendingRead()
        runCatching { socket.destroy(ex) }
    }

    init {
        socket.on("data", onData)
        socket.on("error", onError)
        socket.on("end", onEnd)
        socket.on("close", onClose)
        socket.on("timeout", onTimeout)
    }

    private fun detachListeners() {
        socket.off("data", onData)
        socket.off("error", onError)
        socket.off("end", onEnd)
        socket.off("close", onClose)
        socket.off("timeout", onTimeout)
    }

    private fun failAllPendingWrites(cause: Throwable) {
        if (pendingWrites.isEmpty()) return
        val snapshot = pendingWrites.toList()
        pendingWrites.clear()
        for (cont in snapshot) {
            if (cont.isActive) {
                cont.resumeWithException(cause)
            }
        }
    }

    private fun drainBytes(count: Int): ByteArray {
        val out = ByteArray(count)
        var written = 0
        while (written < count) {
            val head = chunks.first()
            val headDyn: dynamic = head
            val available = head.length - headOffset
            val toCopy = minOf(count - written, available)
            for (i in 0 until toCopy) {
                out[written + i] = (headDyn[headOffset + i] as Int).toByte()
            }
            written += toCopy
            headOffset += toCopy
            bufferedBytes -= toCopy
            if (headOffset >= head.length) {
                chunks.removeFirst()
                headOffset = 0
            }
        }
        if (paused && bufferedBytes <= LOW_WATER_MARK && !closed && !eof) {
            paused = false
            socket.resume()
        }
        return out
    }

    private fun tryCompletePendingRead() {
        val pending = pendingRead ?: return
        if (!pending.continuation.isActive) {
            pendingRead = null
            return
        }
        when {
            bufferedBytes >= pending.needed -> {
                pendingRead = null
                pending.continuation.resume(drainBytes(pending.needed))
            }
            socketError != null -> {
                pendingRead = null
                pending.continuation.resumeWithException(socketError!!)
            }
            eof -> {
                pendingRead = null
                pending.continuation.resumeWithException(
                    IllegalStateException("Unexpected EOF from PostgreSQL server (needed ${pending.needed} bytes, buffered $bufferedBytes)")
                )
            }
        }
    }

    override suspend fun write(bytes: ByteArray) {
        check(!closed) { "PostgreSQL transport is closed" }
        socketError?.let { throw it }
        if (eof || socket.destroyed == true) {
            throw IllegalStateException("PostgreSQL socket is closed")
        }
        if (bytes.isEmpty()) return

        val arr = Uint8Array(bytes.size)
        val dyn: dynamic = arr
        for (i in bytes.indices) {
            dyn[i] = bytes[i].toInt() and 0xFF
        }

        suspendCancellableCoroutine<Unit> { cont ->
            pendingWrites.add(cont)
            cont.invokeOnCancellation {
                pendingWrites.remove(cont)
            }
            socket.write(arr) { err: dynamic ->
                pendingWrites.remove(cont)
                if (!cont.isActive) return@write
                if (err != null && err != undefined) {
                    val errDyn: dynamic = err
                    cont.resumeWithException(RuntimeException(errDyn?.message?.toString() ?: "Node TCP socket write error"))
                } else {
                    cont.resume(Unit)
                }
            }
        }
    }

    override suspend fun flush() {
        // Node.js net.Socket writes directly to the kernel socket buffer
    }

    override suspend fun readExact(count: Int): ByteArray {
        check(!closed) { "PostgreSQL transport is closed" }
        if (count == 0) return ByteArray(0)
        if (bufferedBytes >= count) {
            return drainBytes(count)
        }
        socketError?.let { throw it }
        if (eof) {
            throw IllegalStateException("Unexpected EOF from PostgreSQL server (needed $count bytes, buffered $bufferedBytes)")
        }
        check(pendingRead == null) { "Concurrent readExact() calls are not permitted on a single PgTransport" }

        return suspendCancellableCoroutine { cont ->
            val pending = PendingRead(count, cont)
            pendingRead = pending
            cont.invokeOnCancellation {
                if (pendingRead === pending) {
                    pendingRead = null
                }
            }
            tryCompletePendingRead()
        }
    }

    override suspend fun upgradeToTls(host: String, sslMode: PgSslMode): PgTransport {
        check(!closed) { "PostgreSQL transport is closed" }
        check(pendingRead == null) { "Cannot upgrade to TLS while a read is pending" }
        // Guard against STARTTLS plaintext injection (CVE-2021-23222)
        if (bufferedBytes > 0) {
            throw PgProtocolException("Unexpected buffered plaintext data received before PostgreSQL TLS handshake")
        }
        val tls = loadNodeBuiltin("node:tls")
        detachListeners()
        if (paused) {
            paused = false
            socket.resume()
        }

        val tlsOpts: dynamic = js("({})")
        tlsOpts.socket = socket
        if (!isIpAddressLiteral(host)) {
            tlsOpts.servername = host
        }
        tlsOpts.rejectUnauthorized = (sslMode == PgSslMode.VERIFY_CA || sslMode == PgSslMode.VERIFY_FULL)
        if (sslMode == PgSslMode.VERIFY_CA) {
            // Verify CA chain only without hostname verification (matching libpq verify-ca)
            tlsOpts.checkServerIdentity = { _: dynamic, _: dynamic -> undefined }
        }

        return suspendCancellableCoroutine { cont ->
            var tlsSocket: dynamic = null
            lateinit var onTlsErr: (dynamic) -> Unit
            lateinit var onTlsClose: () -> Unit
            val onSecure: () -> Unit = {
                tlsSocket.off("error", onTlsErr)
                tlsSocket.off("close", onTlsClose)
                if (cont.isActive) {
                    closed = true
                    cont.resume(NodeNetPgTransport(tlsSocket))
                } else {
                    runCatching { tlsSocket.destroy() }
                }
            }
            onTlsErr = { err: dynamic ->
                tlsSocket.off("secureConnect", onSecure)
                tlsSocket.off("close", onTlsClose)
                runCatching { tlsSocket.destroy() }
                if (cont.isActive) {
                    cont.resumeWithException(
                        RuntimeException("PostgreSQL TLS handshake failed: ${err?.message ?: err}")
                    )
                }
            }
            onTlsClose = {
                tlsSocket.off("secureConnect", onSecure)
                tlsSocket.off("error", onTlsErr)
                if (cont.isActive) {
                    cont.resumeWithException(
                        IllegalStateException("PostgreSQL socket closed during TLS handshake")
                    )
                }
            }
            tlsSocket = tls.connect(tlsOpts)
            tlsSocket.once("secureConnect", onSecure)
            tlsSocket.once("error", onTlsErr)
            tlsSocket.once("close", onTlsClose)
            cont.invokeOnCancellation {
                runCatching { tlsSocket.destroy() }
            }
        }
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        val closeEx = IllegalStateException("PostgreSQL transport closed")
        failAllPendingWrites(closeEx)
        pendingRead?.let { pending ->
            pendingRead = null
            if (pending.continuation.isActive) {
                pending.continuation.resumeWithException(closeEx)
            }
        }
        if (socket.destroyed == true) {
            detachListeners()
            return
        }
        // Gracefully flush pending Terminate message via socket.end() before destroying
        try {
            suspendCancellableCoroutine<Unit> { cont ->
                var finished = false
                val done: () -> Unit = {
                    if (!finished) {
                        finished = true
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
                socket.once("close", done)
                socket.once("error") { _: dynamic -> done() }
                socket.end { done() }
                cont.invokeOnCancellation {
                    runCatching { socket.destroy() }
                }
            }
        } finally {
            detachListeners()
            runCatching { socket.destroy() }
        }
    }

    private companion object {
        const val HIGH_WATER_MARK = 1024 * 1024 // 1 MiB
        const val LOW_WATER_MARK = 256 * 1024 // 256 KiB
    }
}

actual fun defaultPgTransportFactory(): PgTransportFactory = object : PgTransportFactory {
    override suspend fun connect(host: String, port: Int): PgTransport =
        connect(host, port, PgConnectOptions())

    override suspend fun connect(host: String, port: Int, options: PgConnectOptions): PgTransport {
        val net = loadNodeBuiltin("node:net")
        return suspendCancellableCoroutine { cont ->
            var socket: dynamic = null
            lateinit var onConnect: () -> Unit
            lateinit var onError: (dynamic) -> Unit
            lateinit var onTimeout: () -> Unit

            fun cleanupConnectListeners() {
                socket.off("connect", onConnect)
                socket.off("error", onError)
                socket.off("timeout", onTimeout)
            }

            onConnect = {
                cleanupConnectListeners()
                socket.setNoDelay(true)
                socket.setTimeout(options.socketTimeoutMs.toDouble())
                if (cont.isActive) {
                    cont.resume(NodeNetPgTransport(socket))
                } else {
                    runCatching { socket.destroy() }
                }
            }
            onError = { err: dynamic ->
                cleanupConnectListeners()
                runCatching { socket.destroy() }
                if (cont.isActive) {
                    cont.resumeWithException(
                        RuntimeException("Failed to connect to PostgreSQL at $host:$port: ${err?.message ?: err}")
                    )
                }
            }
            onTimeout = {
                cleanupConnectListeners()
                runCatching { socket.destroy() }
                if (cont.isActive) {
                    cont.resumeWithException(
                        RuntimeException("Timed out connecting to PostgreSQL at $host:$port after ${options.connectTimeoutMs}ms")
                    )
                }
            }

            socket = net.createConnection(port, host)
            if (options.connectTimeoutMs > 0L) {
                socket.setTimeout(options.connectTimeoutMs.toDouble())
            }
            socket.once("connect", onConnect)
            socket.once("error", onError)
            socket.once("timeout", onTimeout)

            cont.invokeOnCancellation {
                cleanupConnectListeners()
                runCatching { socket.destroy() }
            }
        }
    }
}
