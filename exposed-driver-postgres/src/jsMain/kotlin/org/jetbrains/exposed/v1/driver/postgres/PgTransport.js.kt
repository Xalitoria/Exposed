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

private fun jsGlobal(): dynamic = js("globalThis")

private fun coerceNodeTimeout(ms: Long): Int = ms.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()

private fun byteArrayAsUint8View(bytes: ByteArray): Uint8Array {
    val view: Uint8Array = js("new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength)")
    return view
}

private val noopErrorListener: (dynamic) -> Unit = { _: dynamic -> }

private fun attachErrorAbsorber(socket: dynamic) {
    if (socket == null || socket == undefined) return
    try {
        socket.off("error", noopErrorListener)
        socket.on("error", noopErrorListener)
    } catch (_: Throwable) {
    }
}

private fun destroySocketSafely(socket: dynamic, error: dynamic = undefined) {
    if (socket == null || socket == undefined) return
    attachErrorAbsorber(socket)
    try {
        if (error != null && error != undefined) {
            socket.destroy(error)
        } else {
            socket.destroy()
        }
    } catch (_: Throwable) {
    }
}

private fun isIpAddressLiteral(host: String): Boolean {
    if (':' in host) return true
    val parts = host.split('.')
    return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
}

private class NodeNetPgTransport(
    private val socket: dynamic,
    private val options: PgConnectOptions
) : PgTransport {
    private class PendingRead(
        val needed: Int,
        val continuation: CancellableContinuation<ByteArray>
    )

    private val chunks = ArrayDeque<Uint8Array>()
    private val writeQueue = mutableListOf<Uint8Array>()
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
        destroySocketSafely(socket, ex)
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
        val outView = byteArrayAsUint8View(out)
        var written = 0
        while (written < count) {
            val head = chunks.first()
            val available = head.length - headOffset
            val toCopy = minOf(count - written, available)
            val slice = if (headOffset == 0 && toCopy == head.length) {
                head
            } else {
                head.subarray(headOffset, headOffset + toCopy)
            }
            outView.set(slice, written)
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

        val copy = Uint8Array(bytes.size)
        copy.set(byteArrayAsUint8View(bytes), 0)
        writeQueue.add(copy)
    }

    override suspend fun flush() {
        check(!closed) { "PostgreSQL transport is closed" }
        socketError?.let { throw it }
        if (eof || socket.destroyed == true) {
            throw IllegalStateException("PostgreSQL socket is closed")
        }
        if (writeQueue.isEmpty()) return

        val queued = writeQueue.toList()
        writeQueue.clear()
        val payload = if (queued.size == 1) {
            queued[0]
        } else {
            var total = 0
            for (chunk in queued) {
                val len = chunk.length
                check(len <= Int.MAX_VALUE - total) { "PostgreSQL write buffer size overflow" }
                total += len
            }
            val merged = Uint8Array(total)
            var offset = 0
            for (chunk in queued) {
                merged.set(chunk, offset)
                offset += chunk.length
            }
            merged
        }

        suspendCancellableCoroutine { cont ->
            pendingWrites.add(cont)
            cont.invokeOnCancellation {
                pendingWrites.remove(cont)
            }
            socket.write(payload) { err: dynamic ->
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

    override suspend fun readExact(count: Int): ByteArray {
        require(count >= 0) { "readExact count must be >= 0, got $count" }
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
        flush()
        // Guard against STARTTLS plaintext injection (CVE-2021-23222)
        if (bufferedBytes > 0) {
            throw PgProtocolException("Unexpected buffered plaintext data received before PostgreSQL TLS handshake")
        }
        val tls = loadNodeBuiltin("node:tls")
        attachErrorAbsorber(socket)
        detachListeners()
        if (paused) {
            paused = false
            socket.resume()
        }
        socket.setTimeout(0)

        val tlsOpts: dynamic = js("({})")
        tlsOpts.socket = socket
        tlsOpts.host = host
        tlsOpts.minVersion = "TLSv1.2"
        if (!isIpAddressLiteral(host)) {
            tlsOpts.servername = host
        }
        tlsOpts.rejectUnauthorized = (sslMode == PgSslMode.VERIFY_CA || sslMode == PgSslMode.VERIFY_FULL)
        if (sslMode == PgSslMode.VERIFY_CA) {
            // Verify CA chain only without hostname verification (matching libpq verify-ca)
            tlsOpts.checkServerIdentity = { _: dynamic, _: dynamic -> undefined }
        }

        val handshakeTimeoutMs = coerceNodeTimeout(options.connectTimeoutMs)
        val socketTimeoutMs = coerceNodeTimeout(options.socketTimeoutMs)
        val global = jsGlobal()

        return suspendCancellableCoroutine { cont ->
            var tlsSocket: dynamic = null
            var timerId: dynamic = null
            lateinit var onSecure: () -> Unit
            lateinit var onTlsErr: (dynamic) -> Unit
            lateinit var onTlsClose: () -> Unit

            fun cleanup() {
                if (timerId != null) {
                    val id = timerId
                    timerId = null
                    global.clearTimeout(id)
                }
                if (tlsSocket != null) {
                    tlsSocket.off("secureConnect", onSecure)
                    tlsSocket.off("error", onTlsErr)
                    tlsSocket.off("close", onTlsClose)
                }
            }

            onSecure = {
                cleanup()
                tlsSocket.setTimeout(socketTimeoutMs)
                if (cont.isActive) {
                    closed = true
                    cont.resume(NodeNetPgTransport(tlsSocket, options))
                } else {
                    destroySocketSafely(tlsSocket)
                }
            }
            onTlsErr = { err: dynamic ->
                cleanup()
                destroySocketSafely(tlsSocket)
                if (cont.isActive) {
                    cont.resumeWithException(
                        RuntimeException("PostgreSQL TLS handshake failed: ${err?.message ?: err}")
                    )
                }
            }
            onTlsClose = {
                cleanup()
                destroySocketSafely(tlsSocket)
                if (cont.isActive) {
                    cont.resumeWithException(
                        IllegalStateException("PostgreSQL socket closed during TLS handshake")
                    )
                }
            }
            val onTlsTimeout: () -> Unit = {
                cleanup()
                destroySocketSafely(tlsSocket)
                if (cont.isActive) {
                    cont.resumeWithException(
                        RuntimeException("PostgreSQL TLS handshake timed out after ${options.connectTimeoutMs}ms")
                    )
                }
            }

            tlsSocket = try {
                tls.connect(tlsOpts)
            } catch (t: Throwable) {
                destroySocketSafely(socket)
                throw t
            }
            if (handshakeTimeoutMs > 0) {
                timerId = global.setTimeout(onTlsTimeout, handshakeTimeoutMs)
            }
            tlsSocket.once("secureConnect", onSecure)
            tlsSocket.once("error", onTlsErr)
            tlsSocket.once("close", onTlsClose)
            cont.invokeOnCancellation {
                cleanup()
                destroySocketSafely(tlsSocket)
                destroySocketSafely(socket)
            }
        }
    }

    override suspend fun close() {
        if (closed) return
        closed = true
        chunks.clear()
        headOffset = 0
        bufferedBytes = 0
        writeQueue.clear()
        val closeEx = IllegalStateException("PostgreSQL transport closed")
        failAllPendingWrites(closeEx)
        pendingRead?.let { pending ->
            pendingRead = null
            if (pending.continuation.isActive) {
                pending.continuation.resumeWithException(closeEx)
            }
        }
        if (socket.destroyed == true) {
            attachErrorAbsorber(socket)
            detachListeners()
            return
        }
        val global = jsGlobal()
        // Gracefully flush pending Terminate message via socket.end() with a bounded timeout so zero-window peers cannot stall shutdown.
        try {
            suspendCancellableCoroutine { cont ->
                var finished = false
                var timerId: dynamic = null
                val done: () -> Unit = {
                    if (!finished) {
                        finished = true
                        if (timerId != null) {
                            val id = timerId
                            timerId = null
                            global.clearTimeout(id)
                        }
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
                val onEndTimeout: () -> Unit = {
                    destroySocketSafely(socket)
                    done()
                }
                timerId = global.setTimeout(onEndTimeout, CLOSE_TIMEOUT_MS)
                socket.once("close", done)
                socket.once("error") { _: dynamic -> done() }
                socket.end { done() }
                cont.invokeOnCancellation {
                    if (timerId != null) {
                        val id = timerId
                        timerId = null
                        global.clearTimeout(id)
                    }
                    destroySocketSafely(socket)
                }
            }
        } finally {
            attachErrorAbsorber(socket)
            detachListeners()
            destroySocketSafely(socket)
        }
    }

    private companion object {
        const val HIGH_WATER_MARK = 1024 * 1024 // 1 MiB
        const val LOW_WATER_MARK = 256 * 1024 // 256 KiB
        const val CLOSE_TIMEOUT_MS = 1000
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
            lateinit var onClose: () -> Unit

            fun cleanupConnectListeners() {
                if (socket != null) {
                    socket.off("connect", onConnect)
                    socket.off("error", onError)
                    socket.off("timeout", onTimeout)
                    socket.off("close", onClose)
                }
            }

            onConnect = {
                cleanupConnectListeners()
                socket.setNoDelay(true)
                socket.setTimeout(coerceNodeTimeout(options.socketTimeoutMs))
                if (cont.isActive) {
                    cont.resume(NodeNetPgTransport(socket, options))
                } else {
                    destroySocketSafely(socket)
                }
            }
            onError = { err: dynamic ->
                cleanupConnectListeners()
                destroySocketSafely(socket)
                if (cont.isActive) {
                    cont.resumeWithException(
                        RuntimeException("Failed to connect to PostgreSQL at $host:$port: ${err?.message ?: err}")
                    )
                }
            }
            onTimeout = {
                cleanupConnectListeners()
                destroySocketSafely(socket)
                if (cont.isActive) {
                    cont.resumeWithException(
                        RuntimeException("Timed out connecting to PostgreSQL at $host:$port after ${options.connectTimeoutMs}ms")
                    )
                }
            }
            onClose = {
                cleanupConnectListeners()
                destroySocketSafely(socket)
                if (cont.isActive) {
                    cont.resumeWithException(
                        IllegalStateException("PostgreSQL socket closed while connecting to $host:$port")
                    )
                }
            }

            socket = net.createConnection(port, host)
            if (options.connectTimeoutMs > 0L) {
                socket.setTimeout(coerceNodeTimeout(options.connectTimeoutMs))
            }
            socket.once("connect", onConnect)
            socket.once("error", onError)
            socket.once("timeout", onTimeout)
            socket.once("close", onClose)

            cont.invokeOnCancellation {
                cleanupConnectListeners()
                destroySocketSafely(socket)
            }
        }
    }
}
