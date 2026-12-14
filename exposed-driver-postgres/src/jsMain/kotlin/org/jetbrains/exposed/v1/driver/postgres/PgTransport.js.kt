@file:Suppress("UnsafeCastFromDynamic")

package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.CompletableDeferred
import org.khronos.webgl.Uint8Array

private class NodeNetPgTransport(private val socket: dynamic) : PgTransport {
    private val buffer = ArrayDeque<Byte>()
    private var pendingRead: Pair<Int, CompletableDeferred<ByteArray>>? = null
    private var readError: Throwable? = null
    private var eof = false

    init {
        socket.on("data") { chunk: dynamic ->
            val len = chunk.length as Int
            for (i in 0 until len) {
                buffer.addLast((chunk[i] as Int).toByte())
            }
            tryCompletePending()
        }
        socket.on("error") { err: dynamic ->
            readError = RuntimeException(err?.message?.toString() ?: "Node TCP socket error")
            tryCompletePending()
        }
        socket.on("close") {
            eof = true
            tryCompletePending()
        }
    }

    private fun tryCompletePending() {
        val pending = pendingRead ?: return
        val (needed, deferred) = pending
        if (buffer.size >= needed) {
            pendingRead = null
            val out = ByteArray(needed) { buffer.removeFirst() }
            deferred.complete(out)
        } else if (readError != null) {
            pendingRead = null
            deferred.completeExceptionally(readError!!)
        } else if (eof) {
            pendingRead = null
            deferred.completeExceptionally(IllegalStateException("Unexpected EOF from PostgreSQL server"))
        }
    }

    override suspend fun write(bytes: ByteArray) {
        val arr = Uint8Array(bytes.size)
        val dyn: dynamic = arr
        for (i in bytes.indices) {
            dyn[i] = bytes[i].toInt() and 0xFF
        }
        val deferred = CompletableDeferred<Unit>()
        socket.write(arr) {
            deferred.complete(Unit)
        }
        deferred.await()
    }

    override suspend fun flush() {
        // Node.js net.Socket flushes on write
    }

    override suspend fun readExact(count: Int): ByteArray {
        if (count == 0) return ByteArray(0)
        if (buffer.size >= count) {
            return ByteArray(count) { buffer.removeFirst() }
        }
        readError?.let { throw it }
        if (eof) throw IllegalStateException("Unexpected EOF from PostgreSQL server")
        val deferred = CompletableDeferred<ByteArray>()
        pendingRead = count to deferred
        tryCompletePending()
        return deferred.await()
    }

    override suspend fun close() {
        socket.end()
        socket.destroy()
    }
}

actual fun defaultPgTransportFactory(): PgTransportFactory = object : PgTransportFactory {
    override suspend fun connect(host: String, port: Int): PgTransport {
        val net = js("eval(\"require('node:net')\")")
        val deferred = CompletableDeferred<PgTransport>()
        var socket: dynamic = null
        socket = net.createConnection(port, host) {
            deferred.complete(NodeNetPgTransport(socket))
        }
        socket.once("error") { err: dynamic ->
            if (!deferred.isCompleted) {
                deferred.completeExceptionally(
                    RuntimeException("Failed to connect to PostgreSQL at $host:$port: ${err?.message}")
                )
            }
        }
        return deferred.await()
    }
}
