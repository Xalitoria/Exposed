package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.atomics.AtomicBoolean

private class JvmSocketPgTransport(
    private val socket: Socket
) : PgTransport {
    private val input: InputStream = socket.getInputStream()
    private val output: BufferedOutputStream = BufferedOutputStream(socket.getOutputStream(), 8192)
    private val closed = AtomicBoolean(false)

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        check(!closed.load()) { "PostgreSQL transport is closed" }
        output.write(bytes)
    }

    override suspend fun flush() = withContext(Dispatchers.IO) {
        check(!closed.load()) { "PostgreSQL transport is closed" }
        output.flush()
    }

    override suspend fun readExact(count: Int): ByteArray = withContext(Dispatchers.IO) {
        check(!closed.load()) { "PostgreSQL transport is closed" }
        if (count == 0) return@withContext ByteArray(0)
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buf, offset, count - offset)
            if (read < 0) {
                throw EOFException("Unexpected EOF from PostgreSQL server (expected $count bytes, got $offset)")
            }
            offset += read
        }
        buf
    }

    override suspend fun upgradeToTls(host: String, sslMode: PgSslMode): PgTransport = withContext(Dispatchers.IO) {
        check(!closed.load()) { "PostgreSQL transport is closed" }
        output.flush()
        // Guard against STARTTLS plaintext injection (CVE-2021-23222)
        if (input.available() > 0) {
            throw PgProtocolException("Unexpected buffered plaintext data received before PostgreSQL TLS handshake")
        }
        val sslFactory = createSslSocketFactory(sslMode)
        val sslSocket = sslFactory.createSocket(socket, host, socket.port, true) as SSLSocket
        try {
            val sslParams = sslSocket.sslParameters
            if (!isIpAddressLiteral(host)) {
                sslParams.serverNames = listOf(SNIHostName(host))
            }
            sslParams.endpointIdentificationAlgorithm = if (sslMode == PgSslMode.VERIFY_FULL) "HTTPS" else null
            sslSocket.sslParameters = sslParams
            sslSocket.startHandshake()
            // Ownership of underlying socket transferred to sslSocket
            closed.store(true)
            JvmSocketPgTransport(sslSocket)
        } catch (t: Throwable) {
            runCatching { sslSocket.close() }
            closed.store(true)
            throw t
        }
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable + Dispatchers.IO) {
            runCatching { output.flush() }
            runCatching { socket.close() }
        }
    }

    private companion object {
        private fun createSslSocketFactory(sslMode: PgSslMode): SSLSocketFactory = when (sslMode) {
            PgSslMode.PREFER, PgSslMode.REQUIRE -> {
                val trustAll = arrayOf<TrustManager>(
                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }
                )
                SSLContext.getInstance("TLS").apply {
                    init(null, trustAll, SecureRandom())
                }.socketFactory
            }
            PgSslMode.VERIFY_CA, PgSslMode.VERIFY_FULL -> {
                SSLSocketFactory.getDefault() as SSLSocketFactory
            }
            PgSslMode.DISABLE -> error("upgradeToTls called with sslMode=DISABLE")
        }

        private fun isIpAddressLiteral(host: String): Boolean {
            if (':' in host) return true // IPv6 literal
            val parts = host.split('.')
            return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
        }
    }
}

actual fun defaultPgTransportFactory(): PgTransportFactory = object : PgTransportFactory {
    override suspend fun connect(host: String, port: Int): PgTransport =
        connect(host, port, PgConnectOptions())

    override suspend fun connect(host: String, port: Int, options: PgConnectOptions): PgTransport =
        withContext(Dispatchers.IO) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                if (options.socketTimeoutMs > 0L) {
                    socket.soTimeout = options.socketTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                }
                val connectTimeout = options.connectTimeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                socket.connect(InetSocketAddress(host, port), connectTimeout)
                JvmSocketPgTransport(socket)
            } catch (t: Throwable) {
                runCatching { socket.close() }
                throw t
            }
        }
}
