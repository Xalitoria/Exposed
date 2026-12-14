package org.jetbrains.exposed.v1.crypt

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random

/**
 * Pure Kotlin Multiplatform cryptographic primitives (SHA-256, HMAC-SHA-256, PBKDF2-HMAC-SHA-256, ChaCha20)
 * with zero JVM or external native dependencies.
 */
internal object KmpCrypto {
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

    fun sha256(input: ByteArray): ByteArray {
        val bitLen = input.size.toLong() * 8L
        val padLen = ((56 - (input.size + 1) % 64) + 64) % 64
        val msg = ByteArray(input.size + 1 + padLen + 8)
        input.copyInto(msg)
        msg[input.size] = 0x80.toByte()
        for (i in 0 until 8) {
            msg[msg.size - 1 - i] = ((bitLen ushr (i * 8)) and 0xFFL).toByte()
        }

        var h0 = 0x6a09e667; var h1 = 0xbb67ae85.toInt(); var h2 = 0x3c6ef372; var h3 = 0xa54ff53a.toInt()
        var h4 = 0x510e527f; var h5 = 0x9b05688c.toInt(); var h6 = 0x1f83d9ab; var h7 = 0x5be0cd19
        val w = IntArray(64)
        var offset = 0
        while (offset < msg.size) {
            for (i in 0 until 16) {
                val base = offset + i * 4
                w[i] = ((msg[base].toInt() and 0xFF) shl 24) or
                    ((msg[base + 1].toInt() and 0xFF) shl 16) or
                    ((msg[base + 2].toInt() and 0xFF) shl 8) or
                    (msg[base + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
                val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }
            var a = h0; var b = h1; var c = h2; var d = h3
            var e = h4; var f = h5; var g = h6; var h = h7
            for (i in 0 until 64) {
                val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
                val ch = (e and f) xor (e.inv() and g)
                val t1 = h + s1 + ch + SHA256_K[i] + w[i]
                val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val t2 = s0 + maj
                h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
            }
            h0 += a; h1 += b; h2 += c; h3 += d; h4 += e; h5 += f; h6 += g; h7 += h
            offset += 64
        }
        val out = ByteArray(32)
        val st = intArrayOf(h0, h1, h2, h3, h4, h5, h6, h7)
        for (i in 0 until 8) {
            out[i * 4] = ((st[i] ushr 24) and 0xFF).toByte()
            out[i * 4 + 1] = ((st[i] ushr 16) and 0xFF).toByte()
            out[i * 4 + 2] = ((st[i] ushr 8) and 0xFF).toByte()
            out[i * 4 + 3] = (st[i] and 0xFF).toByte()
        }
        return out
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val blockSize = 64
        val k = if (key.size > blockSize) sha256(key) else key
        val oKeyPad = ByteArray(blockSize) { i -> ((if (i < k.size) k[i].toInt() else 0) xor 0x5c).toByte() }
        val iKeyPad = ByteArray(blockSize) { i -> ((if (i < k.size) k[i].toInt() else 0) xor 0x36).toByte() }
        val inner = ByteArray(blockSize + data.size)
        iKeyPad.copyInto(inner, 0)
        data.copyInto(inner, blockSize)
        val innerHash = sha256(inner)
        val outer = ByteArray(blockSize + innerHash.size)
        oKeyPad.copyInto(outer, 0)
        innerHash.copyInto(outer, blockSize)
        return sha256(outer)
    }

    fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int, keyLenBytes: Int = 32): ByteArray {
        val blocks = (keyLenBytes + 31) / 32
        val out = ByteArray(blocks * 32)
        for (block in 1..blocks) {
            val sb = ByteArray(salt.size + 4)
            salt.copyInto(sb, 0)
            sb[salt.size] = ((block ushr 24) and 0xFF).toByte()
            sb[salt.size + 1] = ((block ushr 16) and 0xFF).toByte()
            sb[salt.size + 2] = ((block ushr 8) and 0xFF).toByte()
            sb[salt.size + 3] = (block and 0xFF).toByte()
            var u = hmacSha256(password, sb)
            val acc = u.copyOf()
            for (iter in 1 until iterations) {
                u = hmacSha256(password, u)
                for (i in acc.indices) acc[i] = (acc[i].toInt() xor u[i].toInt()).toByte()
            }
            acc.copyInto(out, (block - 1) * 32)
        }
        return out.copyOf(keyLenBytes)
    }

    // ChaCha20 stream cipher (RFC 8439)
    fun chacha20Xor(key32: ByteArray, nonce12: ByteArray, counter: Int, input: ByteArray): ByteArray {
        require(key32.size == 32) { "ChaCha20 key must be 32 bytes" }
        require(nonce12.size == 12) { "ChaCha20 nonce must be 12 bytes" }
        val out = ByteArray(input.size)
        var blockCounter = counter
        var pos = 0
        while (pos < input.size) {
            val ks = chacha20Block(key32, blockCounter++, nonce12)
            val n = minOf(64, input.size - pos)
            for (i in 0 until n) {
                out[pos + i] = (input[pos + i].toInt() xor ks[i].toInt()).toByte()
            }
            pos += n
        }
        return out
    }

    private fun chacha20Block(key: ByteArray, counter: Int, nonce: ByteArray): ByteArray {
        val state = IntArray(16)
        state[0] = 0x61707865
        state[1] = 0x3320646e
        state[2] = 0x79622d32
        state[3] = 0x6b206574
        for (i in 0 until 8) state[4 + i] = readIntLE(key, i * 4)
        state[12] = counter
        for (i in 0 until 3) state[13 + i] = readIntLE(nonce, i * 4)

        val w = state.copyOf()
        repeat(10) {
            quarterRound(w, 0, 4, 8, 12)
            quarterRound(w, 1, 5, 9, 13)
            quarterRound(w, 2, 6, 10, 14)
            quarterRound(w, 3, 7, 11, 15)
            quarterRound(w, 0, 5, 10, 15)
            quarterRound(w, 1, 6, 11, 12)
            quarterRound(w, 2, 7, 8, 13)
            quarterRound(w, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) {
            val v = w[i] + state[i]
            out[i * 4] = (v and 0xFF).toByte()
            out[i * 4 + 1] = ((v ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((v ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        return out
    }

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = (s[d] xor s[a]).rotateLeft(16)
        s[c] += s[d]; s[b] = (s[b] xor s[c]).rotateLeft(12)
        s[a] += s[b]; s[d] = (s[d] xor s[a]).rotateLeft(8)
        s[c] += s[d]; s[b] = (s[b] xor s[c]).rotateLeft(7)
    }

    private fun readIntLE(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or
            ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16) or
            ((b[offset + 3].toInt() and 0xFF) shl 24)

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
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

    fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(hex.length / 2) { i ->
            ((hex[i * 2].digitToInt(16) shl 4) or hex[i * 2 + 1].digitToInt(16)).toByte()
        }
    }
}

/**
 * Pure Kotlin Multiplatform authenticated encryption algorithms for Exposed encrypted columns.
 *
 * Uses PBKDF2-HMAC-SHA256 key derivation + ChaCha20 encryption + Encrypt-then-MAC HMAC-SHA256
 * so every ciphertext is authenticated and portable across JVM, Native, JS, WasmJS, and WasmWasi.
 */
object Algorithms {
    private const val NONCE_SIZE = 12
    private const val TAG_SIZE = 32
    private const val KEY_DERIVATION_ITERATIONS = 10_000

    /**
     * Creates an authenticated [Encryptor] using PBKDF2-HMAC-SHA256 + ChaCha20 + HMAC-SHA256.
     */
    fun CHACHA20_HMAC_SHA256(password: CharSequence, salt: CharSequence): Encryptor {
        val keyMaterial = KmpCrypto.pbkdf2HmacSha256(
            password = password.toString().encodeToByteArray(),
            salt = salt.toString().encodeToByteArray(),
            iterations = KEY_DERIVATION_ITERATIONS,
            keyLenBytes = 64
        )
        val encKey = keyMaterial.copyOfRange(0, 32)
        val macKey = keyMaterial.copyOfRange(32, 64)

        return Encryptor(
            encryptFn = { plain ->
                val nonce = Random.nextBytes(NONCE_SIZE)
                val ciphertext = KmpCrypto.chacha20Xor(encKey, nonce, 1, plain.encodeToByteArray())
                val macInput = ByteArray(NONCE_SIZE + ciphertext.size).also {
                    nonce.copyInto(it, 0)
                    ciphertext.copyInto(it, NONCE_SIZE)
                }
                val tag = KmpCrypto.hmacSha256(macKey, macInput)
                val packet = ByteArray(macInput.size + TAG_SIZE).also {
                    macInput.copyInto(it, 0)
                    tag.copyInto(it, macInput.size)
                }
                KmpCrypto.toHex(packet)
            },
            decryptFn = { hex ->
                val packet = KmpCrypto.fromHex(hex)
                require(packet.size >= NONCE_SIZE + TAG_SIZE) { "Ciphertext too short" }
                val macInput = packet.copyOfRange(0, packet.size - TAG_SIZE)
                val tag = packet.copyOfRange(packet.size - TAG_SIZE, packet.size)
                val expectedTag = KmpCrypto.hmacSha256(macKey, macInput)
                require(KmpCrypto.constantTimeEquals(tag, expectedTag)) { "Ciphertext authentication failed" }
                val nonce = macInput.copyOfRange(0, NONCE_SIZE)
                val ciphertext = macInput.copyOfRange(NONCE_SIZE, macInput.size)
                KmpCrypto.chacha20Xor(encKey, nonce, 1, ciphertext).decodeToString()
            },
            maxColLengthFn = { inputByteSize ->
                (NONCE_SIZE + inputByteSize + TAG_SIZE) * 2
            }
        )
    }

    /**
     * Convenience alias preserving Exposed's `Algorithms.AES_256_PBE_GCM` factory signature
     * backed by pure-KMP authenticated encryption.
     */
    fun AES_256_PBE_GCM(password: CharSequence, salt: CharSequence): Encryptor =
        CHACHA20_HMAC_SHA256(password, salt)
}

/**
 * Pure Kotlin Multiplatform PBKDF2-HMAC-SHA256 password [Hasher] with per-hash random salts
 * and constant-time verification.
 */
@OptIn(ExperimentalEncodingApi::class)
class Pbkdf2Hasher(
    private val iterations: Int = 60_000,
    private val saltBytes: Int = 16,
    private val hashBytes: Int = 32
) : Hasher {
    override fun hash(plainText: String): Hashed {
        val salt = Random.nextBytes(saltBytes)
        val derived = KmpCrypto.pbkdf2HmacSha256(plainText.encodeToByteArray(), salt, iterations, hashBytes)
        val encoded = "pbkdf2_sha256\$$iterations\$${Base64.encode(salt)}\$${Base64.encode(derived)}"
        return Hashed(this, encoded)
    }

    override fun matches(plainText: String, encodedValue: String): Boolean {
        val parts = encodedValue.split('$')
        if (parts.size != 4 || parts[0] != "pbkdf2_sha256") return false
        val iter = parts[1].toIntOrNull() ?: return false
        val salt = runCatching { Base64.decode(parts[2]) }.getOrNull() ?: return false
        val expected = runCatching { Base64.decode(parts[3]) }.getOrNull() ?: return false
        val actual = KmpCrypto.pbkdf2HmacSha256(plainText.encodeToByteArray(), salt, iter, expected.size)
        return KmpCrypto.constantTimeEquals(actual, expected)
    }
}
