package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.exceptions.SqlException
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.IDN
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
import kotlin.coroutines.CoroutineContext

@OptIn(InternalCoroutinesApi::class)
private inline fun <T> withSocketCancellation(
    context: CoroutineContext,
    socket: Socket,
    crossinline onCancel: () -> Unit = {},
    block: () -> T
): T {
    context.ensureActive()
    val handle = context[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
        if (cause is CancellationException) {
            onCancel()
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }
    return try {
        block()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        context.ensureActive()
        throw t
    } finally {
        handle?.dispose()
    }
}

private class JvmSocketPgTransport(
    private val socket: Socket,
    private val options: PgConnectOptions
) : PgTransport {
    private val rawInput: InputStream = socket.getInputStream()
    @Volatile
    private var input: InputStream = rawInput
    private val output: BufferedOutputStream = BufferedOutputStream(socket.getOutputStream(), 8192)
    private val closed = AtomicBoolean(false)

    override fun enableReadBuffering() {
        if (input === rawInput) {
            input = BufferedInputStream(rawInput, 8192)
        }
    }

    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) {
        check(!closed.load()) { "PostgreSQL transport is closed" }
        withSocketCancellation(coroutineContext, socket, onCancel = { closed.store(true) }) {
            output.write(bytes)
        }
    }

    override suspend fun flush() = withContext(Dispatchers.IO) {
        check(!closed.load()) { "PostgreSQL transport is closed" }
        withSocketCancellation(coroutineContext, socket, onCancel = { closed.store(true) }) {
            output.flush()
        }
    }

    override suspend fun readExact(count: Int): ByteArray {
        require(count >= 0) { "readExact count must be >= 0, got $count" }
        return withContext(Dispatchers.IO) {
            check(!closed.load()) { "PostgreSQL transport is closed" }
            if (count == 0) return@withContext ByteArray(0)
            val stream = input
            val buf = ByteArray(count)
            withSocketCancellation(coroutineContext, socket, onCancel = { closed.store(true) }) {
                var offset = 0
                while (offset < count) {
                    val read = stream.read(buf, offset, count - offset)
                    if (read < 0) {
                        throw EOFException("Unexpected EOF from PostgreSQL server (expected $count bytes, got $offset)")
                    }
                    offset += read
                }
                buf
            }
        }
    }

    override suspend fun upgradeToTls(host: String, sslMode: PgSslMode): PgTransport = withContext(Dispatchers.IO) {
        check(!closed.load()) { "PostgreSQL transport is closed" }
        withSocketCancellation(coroutineContext, socket, onCancel = { closed.store(true) }) {
            output.flush()
        }
        // Guard against STARTTLS plaintext injection (CVE-2021-23222)
        if (input.available() > 0 || rawInput.available() > 0) {
            throw PgProtocolException("Unexpected buffered plaintext data received before PostgreSQL TLS handshake")
        }
        val asciiHost = if (!isIpAddressLiteral(host)) {
            runCatching { IDN.toASCII(host) }.getOrNull()
        } else {
            null
        }
        val sslFactory = getSslSocketFactory(sslMode)
        val sslSocket = sslFactory.createSocket(socket, asciiHost ?: host, socket.port, true) as SSLSocket
        try {
            val allowedProtocols = sslSocket.supportedProtocols
                .filter { it == "TLSv1.3" || it == "TLSv1.2" }
                .toTypedArray()
            if (allowedProtocols.isEmpty()) {
                throw SqlException("JVM TLS provider does not support TLSv1.2 or TLSv1.3")
            }
            sslSocket.enabledProtocols = allowedProtocols
            val sslParams = sslSocket.sslParameters
            if (asciiHost != null && isValidSniHostname(asciiHost)) {
                sslParams.serverNames = listOf(SNIHostName(asciiHost))
            }
            sslParams.endpointIdentificationAlgorithm = if (sslMode == PgSslMode.VERIFY_FULL) "HTTPS" else null
            sslSocket.sslParameters = sslParams
            val handshakeTimeout = options.connectTimeoutMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val readTimeout = options.socketTimeoutMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            sslSocket.soTimeout = handshakeTimeout
            withSocketCancellation(coroutineContext, sslSocket, onCancel = { closed.store(true) }) {
                sslSocket.startHandshake()
            }
            sslSocket.soTimeout = readTimeout
            // Ownership of underlying socket transferred to sslSocket
            closed.store(true)
            JvmSocketPgTransport(sslSocket, options)
        } catch (t: Throwable) {
            try {
                sslSocket.close()
            } catch (_: Throwable) {
            }
            closed.store(true)
            throw t
        }
    }

    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        withContext(NonCancellable + Dispatchers.IO) {
            // Do not call output.flush() here: it could race with a concurrent write() on BufferedOutputStream.
            runCatching { socket.close() }
        }
    }

    private companion object {
        private val SNI_HOSTNAME_REGEX = Regex("^[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)*$")

        private val trustAllSocketFactory: SSLSocketFactory by lazy {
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

        private fun getSslSocketFactory(sslMode: PgSslMode): SSLSocketFactory = when (sslMode) {
            PgSslMode.PREFER, PgSslMode.REQUIRE -> trustAllSocketFactory
            PgSslMode.VERIFY_CA, PgSslMode.VERIFY_FULL -> SSLSocketFactory.getDefault() as SSLSocketFactory
            PgSslMode.DISABLE -> error("upgradeToTls called with sslMode=DISABLE")
        }

        private fun isValidSniHostname(host: String): Boolean =
            host.isNotEmpty() && host.length <= 253 && SNI_HOSTNAME_REGEX.matches(host) &&
                host.split('.').all { label ->
                    label.length in 1..63 && !label.startsWith('-') && !label.endsWith('-')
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
                val connectTimeout = options.connectTimeoutMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                coroutineContext.ensureActive()
                // Note: InetSocketAddress(host, port) performs blocking OS DNS resolution before
                // connectTimeout takes effect; closing the socket unblocks an in-flight TCP connect.
                val endpoint = InetSocketAddress(host, port)
                withSocketCancellation(coroutineContext, socket) {
                    socket.connect(endpoint, connectTimeout)
                }
                JvmSocketPgTransport(socket, options)
            } catch (t: Throwable) {
                try {
                    socket.close()
                } catch (_: Throwable) {
                }
                throw t
            }
        }
}
