package org.jetbrains.exposed.v1.driver.postgres

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.internal.platform.secureRandomBytes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Pure Kotlin Multiplatform cryptographic primitives (MD5, SHA-256, HMAC-SHA-256, PBKDF2-HMAC-SHA-256, SCRAM-SHA-256)
 * for PostgreSQL Wire Protocol v3.0 authentication with zero JVM dependencies.
 *
 * Intermediate scratch and key-material arrays are zeroed in `finally` blocks on a best-effort basis;
 * managed runtimes (JVM, JS, Wasm) may retain immutable [String] instances or relocate buffers during GC.
 */
internal object PgCrypto {

    // --- MD5 (RFC 1321) ---

    private val MD5_SHIFT = intArrayOf(
        7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
        5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
        4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
        6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21
    )

    private val MD5_K = intArrayOf(
        0xd76aa478.toInt(), 0xe8c7b756.toInt(), 0x242070db, 0xc1bdceee.toInt(),
        0xf57c0faf.toInt(), 0x4787c62a, 0xa8304613.toInt(), 0xfd469501.toInt(),
        0x698098d8, 0x8b44f7af.toInt(), 0xffff5bb1.toInt(), 0x895cd7be.toInt(),
        0x6b901122, 0xfd987193.toInt(), 0xa679438e.toInt(), 0x49b40821,
        0xf61e2562.toInt(), 0xc040b340.toInt(), 0x265e5a51, 0xe9b6c7aa.toInt(),
        0xd62f105d.toInt(), 0x02441453, 0xd8a1e681.toInt(), 0xe7d3fbc8.toInt(),
        0x21e1cde6, 0xc33707d6.toInt(), 0xf4d50d87.toInt(), 0x455a14ed,
        0xa9e3e905.toInt(), 0xfcefa3f8.toInt(), 0x676f02d9, 0x8d2a4c8a.toInt(),
        0xfffa3942.toInt(), 0x8771f681.toInt(), 0x6d9d6122, 0xfde5380c.toInt(),
        0xa4beea44.toInt(), 0x4bdecfa9, 0xf6bb4b60.toInt(), 0xbebfbc70.toInt(),
        0x289b7ec6, 0xeaa127fa.toInt(), 0xd4ef3085.toInt(), 0x04881d05,
        0xd9d4d039.toInt(), 0xe6db99e5.toInt(), 0x1fa27cf8, 0xc4ac5665.toInt(),
        0xf4292244.toInt(), 0x432aff97, 0xab9423a7.toInt(), 0xfc93a039.toInt(),
        0x655b59c3, 0x8f0ccc92.toInt(), 0xffeff47d.toInt(), 0x85845dd1.toInt(),
        0x6fa87e4f, 0xfe2ce6e0.toInt(), 0xa3014314.toInt(), 0x4e0811a1,
        0xf7537e82.toInt(), 0xbd3af235.toInt(), 0x2ad7d2bb, 0xeb86d391.toInt()
    )

    fun md5(input: ByteArray): ByteArray {
        require(input.size <= Int.MAX_VALUE - 72) { "MD5 input is too large" }
        val bitLen = input.size.toLong() * 8L
        val padLen = ((56 - (input.size + 1) % 64) + 64) % 64
        val msg = ByteArray(input.size + 1 + padLen + 8)
        val m = IntArray(16)
        val state = IntArray(4)
        try {
            input.copyInto(msg)
            msg[input.size] = 0x80.toByte()
            for (i in 0 until 8) {
                msg[msg.size - 8 + i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
            }

            var a0 = 0x67452301
            var b0 = 0xefcdab89.toInt()
            var c0 = 0x98badcfe.toInt()
            var d0 = 0x10325476

            var offset = 0
            while (offset < msg.size) {
                for (j in 0 until 16) {
                    val base = offset + j * 4
                    m[j] = (msg[base].toInt() and 0xFF) or
                        ((msg[base + 1].toInt() and 0xFF) shl 8) or
                        ((msg[base + 2].toInt() and 0xFF) shl 16) or
                        ((msg[base + 3].toInt() and 0xFF) shl 24)
                }
                var a = a0
                var b = b0
                var c = c0
                var d = d0
                for (i in 0 until 64) {
                    val f: Int
                    val g: Int
                    when {
                        i < 16 -> {
                            f = (b and c) or (b.inv() and d)
                            g = i
                        }
                        i < 32 -> {
                            f = (d and b) or (d.inv() and c)
                            g = (5 * i + 1) and 15
                        }
                        i < 48 -> {
                            f = b xor c xor d
                            g = (3 * i + 5) and 15
                        }
                        else -> {
                            f = c xor (b or d.inv())
                            g = (7 * i) and 15
                        }
                    }
                    val temp = d
                    d = c
                    c = b
                    b += (a + f + MD5_K[i] + m[g]).rotateLeft(MD5_SHIFT[i])
                    a = temp
                }
                a0 += a
                b0 += b
                c0 += c
                d0 += d
                offset += 64
            }

            state[0] = a0
            state[1] = b0
            state[2] = c0
            state[3] = d0
            val out = ByteArray(16)
            for (i in 0 until 4) {
                out[i * 4] = (state[i] and 0xFF).toByte()
                out[i * 4 + 1] = ((state[i] ushr 8) and 0xFF).toByte()
                out[i * 4 + 2] = ((state[i] ushr 16) and 0xFF).toByte()
                out[i * 4 + 3] = ((state[i] ushr 24) and 0xFF).toByte()
            }
            return out
        } finally {
            msg.fill(0)
            m.fill(0)
            state.fill(0)
        }
    }

    fun md5Hex(input: ByteArray): String {
        val digest = md5(input)
        return try {
            toHex(digest)
        } finally {
            digest.fill(0)
        }
    }

    /** Computes PostgreSQL MD5 password response: `"md5" + md5(md5(password + user) + salt)`. */
    fun pgMd5Password(user: String, password: String, salt: ByteArray): String {
        require(salt.size == 4) { "PostgreSQL MD5 salt must be 4 bytes, got ${salt.size}" }
        val passBytes = password.encodeToByteArray()
        val userBytes = user.encodeToByteArray()
        var passUser: ByteArray? = null
        var innerHexBytes: ByteArray? = null
        var combined: ByteArray? = null
        try {
            require(passBytes.size <= Int.MAX_VALUE - userBytes.size - 72) {
                "PostgreSQL MD5 credentials are too large"
            }
            val combinedPassUser = ByteArray(passBytes.size + userBytes.size).also { passUser = it }
            passBytes.copyInto(combinedPassUser, 0)
            userBytes.copyInto(combinedPassUser, passBytes.size)
            innerHexBytes = md5Hex(combinedPassUser).encodeToByteArray()
            combined = ByteArray(innerHexBytes.size + salt.size)
            innerHexBytes.copyInto(combined, 0)
            salt.copyInto(combined, innerHexBytes.size)
            return "md5" + md5Hex(combined)
        } finally {
            passBytes.fill(0)
            userBytes.fill(0)
            passUser?.fill(0)
            innerHexBytes?.fill(0)
            combined?.fill(0)
        }
    }

    // --- SHA-256 (FIPS 180-4) ---

    private val SHA256_K = intArrayOf(
        0x428a2f98, 0x71374491, 0xb5c0fbcf.toInt(), 0xe9b5dba5.toInt(),
        0x3956c25b, 0x59f111f1, 0x923f82a4.toInt(), 0xab1c5ed5.toInt(),
        0xd807aa98.toInt(), 0x12835b01, 0x243185be, 0x550c7dc3,
        0x72be5d74, 0x80deb1fe.toInt(), 0x9bdc06a7.toInt(), 0xc19bf174.toInt(),
        0xe49b69c1.toInt(), 0xefbe4786.toInt(), 0x0fc19dc6, 0x240ca1cc,
        0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152.toInt(), 0xa831c66d.toInt(), 0xb00327c8.toInt(), 0xbf597fc7.toInt(),
        0xc6e00bf3.toInt(), 0xd5a79147.toInt(), 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
        0x650a7354, 0x766a0abb, 0x81c2c92e.toInt(), 0x92722c85.toInt(),
        0xa2bfe8a1.toInt(), 0xa81a664b.toInt(), 0xc24b8b70.toInt(), 0xc76c51a3.toInt(),
        0xd192e819.toInt(), 0xd6990624.toInt(), 0xf40e3585.toInt(), 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5,
        0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814.toInt(), 0x8cc70208.toInt(),
        0x90befffa.toInt(), 0xa4506ceb.toInt(), 0xbef9a3f7.toInt(), 0xc67178f2.toInt()
    )

    private val SHA256_IV = intArrayOf(
        0x6a09e667,
        0xbb67ae85.toInt(),
        0x3c6ef372,
        0xa54ff53a.toInt(),
        0x510e527f,
        0x9b05688c.toInt(),
        0x1f83d9ab,
        0x5be0cd19
    )

    private fun sha256Compress(state: IntArray, block: ByteArray, offset: Int, w: IntArray) {
        for (i in 0 until 16) {
            val base = offset + i * 4
            w[i] = ((block[base].toInt() and 0xFF) shl 24) or
                ((block[base + 1].toInt() and 0xFF) shl 16) or
                ((block[base + 2].toInt() and 0xFF) shl 8) or
                (block[base + 3].toInt() and 0xFF)
        }
        sha256CompressWords(state, w)
    }

    private fun sha256CompressWords(state: IntArray, w: IntArray) {
        for (i in 16 until 64) {
            val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
            val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }

        var a = state[0]; var b = state[1]; var c = state[2]; var d = state[3]
        var e = state[4]; var f = state[5]; var g = state[6]; var h = state[7]

        for (i in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val temp1 = h + s1 + ch + SHA256_K[i] + w[i]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val temp2 = s0 + maj

            h = g; g = f; f = e; e = d + temp1
            d = c; c = b; b = a; a = temp1 + temp2
        }

        state[0] += a; state[1] += b; state[2] += c; state[3] += d
        state[4] += e; state[5] += f; state[6] += g; state[7] += h
    }

    fun sha256(input: ByteArray): ByteArray {
        require(input.size <= Int.MAX_VALUE - 72) { "SHA-256 input is too large" }
        val bitLen = input.size.toLong() * 8L
        val padLen = ((56 - (input.size + 1) % 64) + 64) % 64
        val msg = ByteArray(input.size + 1 + padLen + 8)
        val state = SHA256_IV.copyOf()
        val w = IntArray(64)
        try {
            input.copyInto(msg)
            msg[input.size] = 0x80.toByte()
            for (i in 0 until 8) {
                msg[msg.size - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
            }

            var offset = 0
            while (offset < msg.size) {
                sha256Compress(state, msg, offset, w)
                offset += 64
            }

            val out = ByteArray(32)
            for (i in 0 until 8) {
                out[i * 4] = ((state[i] ushr 24) and 0xFF).toByte()
                out[i * 4 + 1] = ((state[i] ushr 16) and 0xFF).toByte()
                out[i * 4 + 2] = ((state[i] ushr 8) and 0xFF).toByte()
                out[i * 4 + 3] = (state[i] and 0xFF).toByte()
            }
            return out
        } finally {
            msg.fill(0)
            state.fill(0)
            w.fill(0)
        }
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val blockSize = 64
        require(data.size <= Int.MAX_VALUE - blockSize - 72) { "HMAC-SHA-256 input is too large" }
        var hashedKey: ByteArray? = null
        var oKeyPad: ByteArray? = null
        var iKeyPad: ByteArray? = null
        var inner: ByteArray? = null
        var innerHash: ByteArray? = null
        var outer: ByteArray? = null
        try {
            val k = if (key.size > blockSize) {
                sha256(key).also { hashedKey = it }
            } else {
                key
            }
            oKeyPad = ByteArray(blockSize) { i -> ((if (i < k.size) k[i].toInt() else 0) xor 0x5c).toByte() }
            iKeyPad = ByteArray(blockSize) { i -> ((if (i < k.size) k[i].toInt() else 0) xor 0x36).toByte() }

            inner = ByteArray(blockSize + data.size)
            iKeyPad.copyInto(inner, 0)
            data.copyInto(inner, blockSize)
            innerHash = sha256(inner)

            outer = ByteArray(blockSize + innerHash.size)
            oKeyPad.copyInto(outer, 0)
            innerHash.copyInto(outer, blockSize)
            return sha256(outer)
        } finally {
            hashedKey?.fill(0)
            oKeyPad?.fill(0)
            iKeyPad?.fill(0)
            inner?.fill(0)
            innerHash?.fill(0)
            outer?.fill(0)
        }
    }

    private const val PBKDF2_YIELD_INTERVAL_MASK = 0x3FF // every 1024 iterations

    fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray =
        pbkdf2HmacSha256Impl(password, salt, iterations) {}

    suspend fun pbkdf2HmacSha256Suspending(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        currentCoroutineContext().ensureActive()
        return pbkdf2HmacSha256Impl(password, salt, iterations) {
            yield()
        }
    }

    private inline fun pbkdf2HmacSha256Impl(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        onCheckpoint: () -> Unit
    ): ByteArray {
        require(iterations >= 1) { "PBKDF2 iterations must be >= 1, got $iterations" }
        require(salt.size <= Int.MAX_VALUE - 128) { "PBKDF2 salt is too large" }
        val blockSize = 64
        var hashedKey: ByteArray? = null
        val iKeyPad = ByteArray(blockSize)
        val oKeyPad = ByteArray(blockSize)
        val innerMid = SHA256_IV.copyOf()
        val outerMid = SHA256_IV.copyOf()
        val state = IntArray(8)
        val acc = IntArray(8)
        val w = IntArray(64)
        var saltTail: ByteArray? = null
        try {
            val k = if (password.size > blockSize) {
                sha256(password).also { hashedKey = it }
            } else {
                password
            }
            for (i in 0 until blockSize) {
                val kb = if (i < k.size) k[i].toInt() else 0
                iKeyPad[i] = (kb xor 0x36).toByte()
                oKeyPad[i] = (kb xor 0x5c).toByte()
            }
            // Precompute SHA-256 midstates for ipad and opad once across all iterations.
            sha256Compress(innerMid, iKeyPad, 0, w)
            sha256Compress(outerMid, oKeyPad, 0, w)

            // U_1 = HMAC(password, salt || INT_32_BE(1))
            val tailLen = salt.size + 4
            val padLen = ((56 - (tailLen + 1) % 64) + 64) % 64
            val tail = ByteArray(tailLen + 1 + padLen + 8).also { saltTail = it }
            salt.copyInto(tail, 0)
            tail[salt.size + 3] = 1
            tail[tailLen] = 0x80.toByte()
            val innerBitLen1 = (blockSize.toLong() + tailLen.toLong()) * 8L
            for (i in 0 until 8) {
                tail[tail.size - 1 - i] = ((innerBitLen1 ushr (i * 8)) and 0xFFL).toByte()
            }
            innerMid.copyInto(state)
            var offset = 0
            while (offset < tail.size) {
                sha256Compress(state, tail, offset, w)
                offset += 64
            }

            // Finish outer hash of 32-byte inner digest (total 96 bytes = 768 bits)
            state.copyInto(w, 0, 0, 8)
            w[8] = 0x80000000.toInt()
            w[9] = 0; w[10] = 0; w[11] = 0; w[12] = 0; w[13] = 0; w[14] = 0
            w[15] = 768
            outerMid.copyInto(state)
            sha256CompressWords(state, w)
            state.copyInto(acc)

            // U_2..U_iterations = HMAC(password, U_{i-1}); both inner and outer inputs are 64 + 32 = 96 bytes (768 bits).
            for (iter in 1 until iterations) {
                if ((iter and PBKDF2_YIELD_INTERVAL_MASK) == 0) {
                    onCheckpoint()
                }
                state.copyInto(w, 0, 0, 8)
                w[8] = 0x80000000.toInt()
                w[9] = 0; w[10] = 0; w[11] = 0; w[12] = 0; w[13] = 0; w[14] = 0
                w[15] = 768
                innerMid.copyInto(state)
                sha256CompressWords(state, w)

                state.copyInto(w, 0, 0, 8)
                w[8] = 0x80000000.toInt()
                w[9] = 0; w[10] = 0; w[11] = 0; w[12] = 0; w[13] = 0; w[14] = 0
                w[15] = 768
                outerMid.copyInto(state)
                sha256CompressWords(state, w)

                for (i in 0 until 8) {
                    acc[i] = acc[i] xor state[i]
                }
            }

            val result = ByteArray(32)
            for (i in 0 until 8) {
                result[i * 4] = ((acc[i] ushr 24) and 0xFF).toByte()
                result[i * 4 + 1] = ((acc[i] ushr 16) and 0xFF).toByte()
                result[i * 4 + 2] = ((acc[i] ushr 8) and 0xFF).toByte()
                result[i * 4 + 3] = (acc[i] and 0xFF).toByte()
            }
            return result
        } finally {
            hashedKey?.fill(0)
            iKeyPad.fill(0)
            oKeyPad.fill(0)
            innerMid.fill(0)
            outerMid.fill(0)
            state.fill(0)
            acc.fill(0)
            w.fill(0)
            saltTail?.fill(0)
        }
    }

    fun xorBytes(a: ByteArray, b: ByteArray): ByteArray {
        require(a.size == b.size)
        return ByteArray(a.size) { i -> (a[i].toInt() xor b[i].toInt()).toByte() }
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }

    fun toHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return out.concatToString()
    }
}

/**
 * Pure Kotlin Multiplatform SCRAM-SHA-256 client authentication state machine (RFC 5802 / RFC 7677).
 *
 * ### Known limitations
 * - Passwords are encoded as raw UTF-8 without SASLprep (RFC 4013) normalization; non-ASCII passwords
 *   requiring Unicode mapping or prohibition checks may not match servers expecting SASLprep.
 * - Channel binding (`SCRAM-SHA-256-PLUS`) is not implemented; the GS2 header is always `n,,`.
 * - Call [clear] in a `finally` block once authentication completes or fails to zero cached server signature material.
 */
@OptIn(ExperimentalEncodingApi::class, InternalApi::class)
internal class ScramSha256Client(
    private val user: String,
    private val password: String,
    nonceOverride: String? = null,
    private val maxIterations: Int = DEFAULT_MAX_ITERATIONS
) {
    init {
        require(maxIterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "SCRAM maxIterations must be in $MIN_ITERATIONS..$MAX_ITERATIONS, got $maxIterations"
        }
    }

    companion object {
        internal const val MIN_ITERATIONS = PgConfig.MIN_SCRAM_ITERATIONS
        internal const val DEFAULT_MAX_ITERATIONS = PgConfig.DEFAULT_MAX_SCRAM_ITERATIONS
        internal const val MAX_ITERATIONS = PgConfig.MAX_SCRAM_ITERATIONS
        internal const val MIN_SALT_BYTES = 1
        internal const val MAX_SALT_BYTES = 256
        private const val MAX_SALT_BASE64_LENGTH = ((MAX_SALT_BYTES + 2) / 3) * 4
    }

    private val clientNonce: String = nonceOverride ?: secureRandomBytes(18).let { raw ->
        try {
            Base64.encode(raw)
        } finally {
            raw.fill(0)
        }
    }
    private val gs2Header = "n,,"
    private val clientFirstBare = "n=${escapeUsername(user)},r=$clientNonce"
    private var expectedServerSignature: ByteArray? = null

    fun clientFirstMessage(): String = "$gs2Header$clientFirstBare"

    fun processServerFirstAndBuildClientFinal(serverFirstMessage: String): String =
        processServerFirstImpl(serverFirstMessage) { pw, salt, iterations ->
            PgCrypto.pbkdf2HmacSha256(pw, salt, iterations)
        }

    suspend fun processServerFirstAndBuildClientFinalSuspending(serverFirstMessage: String): String =
        processServerFirstImpl(serverFirstMessage) { pw, salt, iterations ->
            PgCrypto.pbkdf2HmacSha256Suspending(pw, salt, iterations)
        }

    private inline fun processServerFirstImpl(
        serverFirstMessage: String,
        deriveKey: (passwordBytes: ByteArray, salt: ByteArray, iterations: Int) -> ByteArray
    ): String {
        val attrs = parseAttributes(serverFirstMessage)
        if ("m" in attrs) {
            error("Unsupported SCRAM mandatory extension: ${attrs["m"]}")
        }
        val serverNonce = attrs["r"] ?: error("SCRAM server-first missing nonce (r)")
        require(serverNonce.startsWith(clientNonce) && serverNonce.length > clientNonce.length) {
            "SCRAM server nonce must extend client nonce with server entropy"
        }
        require(serverNonce.all { ch -> ch.code in 0x21..0x7E && ch != ',' }) {
            "SCRAM server nonce must contain only RFC 5802 printable ASCII characters excluding ','"
        }
        val saltBase64 = attrs["s"] ?: error("SCRAM server-first missing salt (s)")
        require(saltBase64.isNotEmpty() && saltBase64.length <= MAX_SALT_BASE64_LENGTH) {
            "SCRAM server-first salt length out of safe bounds ($MIN_SALT_BYTES..$MAX_SALT_BYTES bytes)"
        }
        val iterRaw = attrs["i"] ?: error("SCRAM server-first missing iteration count (i)")
        require(iterRaw.isNotEmpty() && iterRaw[0] in '1'..'9' && iterRaw.all { it in '0'..'9' }) {
            "Malformed SCRAM iteration count: must be a positive decimal integer without sign or leading zeros"
        }
        val iterations = iterRaw.toIntOrNull()
            ?: throw IllegalArgumentException("SCRAM iteration count out of range")
        require(iterations in MIN_ITERATIONS..maxIterations) {
            "SCRAM iteration count $iterations out of safe bounds ($MIN_ITERATIONS..$maxIterations)"
        }

        val salt = Base64.decode(saltBase64)
        var passwordBytes: ByteArray? = null
        var saltedPassword: ByteArray? = null
        var clientKey: ByteArray? = null
        var storedKey: ByteArray? = null
        var serverKey: ByteArray? = null
        var authMessageBytes: ByteArray? = null
        var clientSignature: ByteArray? = null
        var clientProof: ByteArray? = null

        try {
            require(salt.size in MIN_SALT_BYTES..MAX_SALT_BYTES) {
                "SCRAM server-first salt size ${salt.size} out of safe bounds ($MIN_SALT_BYTES..$MAX_SALT_BYTES bytes)"
            }
            passwordBytes = password.encodeToByteArray()
            saltedPassword = deriveKey(passwordBytes, salt, iterations)
            clientKey = PgCrypto.hmacSha256(saltedPassword, "Client Key".encodeToByteArray())
            storedKey = PgCrypto.sha256(clientKey)
            serverKey = PgCrypto.hmacSha256(saltedPassword, "Server Key".encodeToByteArray())

            val channelBinding = Base64.encode(gs2Header.encodeToByteArray())
            val clientFinalWithoutProof = "c=$channelBinding,r=$serverNonce"
            val authMessage = "$clientFirstBare,$serverFirstMessage,$clientFinalWithoutProof"
            authMessageBytes = authMessage.encodeToByteArray()
            clientSignature = PgCrypto.hmacSha256(storedKey, authMessageBytes)
            clientProof = PgCrypto.xorBytes(clientKey, clientSignature)
            clear()
            expectedServerSignature = PgCrypto.hmacSha256(serverKey, authMessageBytes)
            return "$clientFinalWithoutProof,p=${Base64.encode(clientProof)}"
        } finally {
            salt.fill(0)
            passwordBytes?.fill(0)
            saltedPassword?.fill(0)
            clientKey?.fill(0)
            storedKey?.fill(0)
            serverKey?.fill(0)
            authMessageBytes?.fill(0)
            clientSignature?.fill(0)
            clientProof?.fill(0)
        }
    }

    fun verifyServerFinal(serverFinalMessage: String) {
        val expected = expectedServerSignature ?: error("SCRAM state error: missing expected signature")
        var serverSig: ByteArray? = null
        try {
            val attrs = parseAttributes(serverFinalMessage)
            if ("m" in attrs) {
                error("Unsupported SCRAM mandatory extension: ${attrs["m"]}")
            }
            attrs["e"]?.let { error("SCRAM authentication error from server: $it") }
            val serverSigBase64 = attrs["v"] ?: error("SCRAM server-final missing verifier (v)")
            serverSig = Base64.decode(serverSigBase64)
            require(PgCrypto.constantTimeEquals(serverSig, expected)) {
                "SCRAM server signature verification failed"
            }
        } finally {
            serverSig?.fill(0)
            clear()
        }
    }

    /** Zeroes and discards any retained server verification material. */
    fun clear() {
        expectedServerSignature?.fill(0)
        expectedServerSignature = null
    }

    private fun escapeUsername(name: String): String =
        name.replace("=", "=3D").replace(",", "=2C")

    private fun parseAttributes(msg: String): Map<String, String> {
        require(msg.isNotEmpty()) { "Empty SCRAM message" }
        val result = LinkedHashMap<String, String>()
        for (part in msg.split(',')) {
            val eq = part.indexOf('=')
            require(eq == 1) { "Malformed SCRAM attribute: '$part'" }
            val keyChar = part[0]
            require(keyChar in 'A'..'Z' || keyChar in 'a'..'z') {
                "Malformed SCRAM attribute key: must be an ASCII letter"
            }
            val key = keyChar.toString()
            require(key !in result) { "Duplicate SCRAM attribute '$key'" }
            result[key] = part.substring(2)
        }
        return result
    }
}
