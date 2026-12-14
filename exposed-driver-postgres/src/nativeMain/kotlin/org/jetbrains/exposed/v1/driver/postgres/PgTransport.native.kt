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

private class KtorNativePgTransport(
    private val selector: SelectorManager,
    private val socket: Socket,
    private val input: ByteReadChannel,
    private val output: ByteWriteChannel
) : PgTransport {
    override suspend fun write(bytes: ByteArray) {
        output.writeFully(bytes)
    }

    override suspend fun flush() {
        output.flush()
    }

    override suspend fun readExact(count: Int): ByteArray {
        val buf = ByteArray(count)
        input.readFully(buf, 0, count)
        return buf
    }

    override suspend fun close() {
        runCatching { socket.close() }
        runCatching { selector.close() }
    }
}

actual fun defaultPgTransportFactory(): PgTransportFactory = object : PgTransportFactory {
    override suspend fun connect(host: String, port: Int): PgTransport {
        val selector = SelectorManager(Dispatchers.IO)
        val socket = aSocket(selector).tcp().connect(host, port)
        return KtorNativePgTransport(
            selector = selector,
            socket = socket,
            input = socket.openReadChannel(),
            output = socket.openWriteChannel(autoFlush = false)
        )
    }
}
