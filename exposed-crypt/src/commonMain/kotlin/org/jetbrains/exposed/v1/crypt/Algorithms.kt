package org.jetbrains.exposed.v1.crypt

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.internal.platform.secureRandomBytes
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Pure Kotlin Multiplatform cryptographic primitives:
 * - SHA-256 (FIPS 180-4)
 * - HMAC-SHA-256 (RFC 2104)
 * - PBKDF2-HMAC-SHA-256 (RFC 2898 / RFC 8018)
 * - ChaCha20 (RFC 8439)
 * - AES-256 (FIPS 197) + GCM AEAD (NIST SP 800-38D)
 *
 * Zero JVM or external native dependencies.
 */
internal object KmpCrypto {
    internal const val DECRYPTION_FAILED_MESSAGE = "Decryption failed: invalid or tampered ciphertext"

    private const val SHA256_IV0 = 0x6a09e667
    private const val SHA256_IV1 = 0xbb67ae85.toInt()
    private const val SHA256_IV2 = 0x3c6ef372
    private const val SHA256_IV3 = 0xa54ff53a.toInt()
    private const val SHA256_IV4 = 0x510e527f
    private const val SHA256_IV5 = 0x9b05688c.toInt()
    private const val SHA256_IV6 = 0x1f83d9ab
    private const val SHA256_IV7 = 0x5be0cd19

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

    private fun sha256Init(state: IntArray) {
        state[0] = SHA256_IV0
        state[1] = SHA256_IV1
        state[2] = SHA256_IV2
        state[3] = SHA256_IV3
        state[4] = SHA256_IV4
        state[5] = SHA256_IV5
        state[6] = SHA256_IV6
        state[7] = SHA256_IV7
    }

    private fun sha256Compress(state: IntArray, w: IntArray) {
        for (i in 16 until 64) {
            val w15 = w[i - 15]
            val w2 = w[i - 2]
            val s0 = w15.rotateRight(7) xor w15.rotateRight(18) xor (w15 ushr 3)
            val s1 = w2.rotateRight(17) xor w2.rotateRight(19) xor (w2 ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        for (i in 0 until 64) {
            val s1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val ch = (e and f) xor (e.inv() and g)
            val t1 = h + s1 + ch + SHA256_K[i] + w[i]
            val s0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t2 = s0 + maj
            h = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
        }
        state[0] += a
        state[1] += b
        state[2] += c
        state[3] += d
        state[4] += e
        state[5] += f
        state[6] += g
        state[7] += h
    }

    private fun sha256CompressBytes(state: IntArray, block: ByteArray, offset: Int, w: IntArray) {
        for (i in 0 until 16) {
            val base = offset + i * 4
            w[i] = ((block[base].toInt() and 0xFF) shl 24) or
                ((block[base + 1].toInt() and 0xFF) shl 16) or
                ((block[base + 2].toInt() and 0xFF) shl 8) or
                (block[base + 3].toInt() and 0xFF)
        }
        sha256Compress(state, w)
    }

    private fun sha256Finalize(
        state: IntArray,
        alreadyHashedBytes: Long,
        data: ByteArray,
        offset: Int,
        length: Int,
        w: IntArray,
        tail: ByteArray
    ) {
        var pos = offset
        var rem = length
        while (rem >= 64) {
            sha256CompressBytes(state, data, pos, w)
            pos += 64
            rem -= 64
        }
        tail.fill(0)
        if (rem > 0) {
            data.copyInto(tail, 0, pos, pos + rem)
        }
        tail[rem] = 0x80.toByte()
        if (rem >= 56) {
            sha256CompressBytes(state, tail, 0, w)
            tail.fill(0)
        }
        val totalBitLen = (alreadyHashedBytes + length.toLong()) * 8L
        for (i in 0 until 8) {
            tail[63 - i] = ((totalBitLen ushr (i * 8)) and 0xFFL).toByte()
        }
        sha256CompressBytes(state, tail, 0, w)
    }

    private fun writeStateBE(state: IntArray, out: ByteArray, outOffset: Int, byteCount: Int) {
        var pos = outOffset
        for (i in 0 until byteCount) {
            val word = state[i ushr 2]
            val shift = (3 - (i and 3)) * 8
            out[pos++] = ((word ushr shift) and 0xFF).toByte()
        }
    }

    private fun initHmacMidstates(
        key: ByteArray,
        iPadState: IntArray,
        oPadState: IntArray,
        keyBlock: ByteArray,
        w: IntArray,
        tail: ByteArray
    ) {
        keyBlock.fill(0)
        if (key.size > 64) {
            sha256Init(iPadState)
            sha256Finalize(iPadState, 0L, key, 0, key.size, w, tail)
            writeStateBE(iPadState, keyBlock, 0, 32)
        } else {
            key.copyInto(keyBlock)
        }
        for (i in 0 until 64) {
            keyBlock[i] = (keyBlock[i].toInt() xor 0x36).toByte()
        }
        sha256Init(iPadState)
        sha256CompressBytes(iPadState, keyBlock, 0, w)
        for (i in 0 until 64) {
            keyBlock[i] = (keyBlock[i].toInt() xor (0x36 xor 0x5c)).toByte()
        }
        sha256Init(oPadState)
        sha256CompressBytes(oPadState, keyBlock, 0, w)
        keyBlock.fill(0)
    }

    fun sha256(input: ByteArray): ByteArray {
        val state = IntArray(8)
        val w = IntArray(64)
        val tail = ByteArray(64)
        try {
            sha256Init(state)
            sha256Finalize(state, 0L, input, 0, input.size, w, tail)
            val out = ByteArray(32)
            writeStateBE(state, out, 0, 32)
            return out
        } finally {
            state.fill(0)
            w.fill(0)
            tail.fill(0)
        }
    }

    fun hmacSha256(key: ByteArray, data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
        val iPadState = IntArray(8)
        val oPadState = IntArray(8)
        val keyBlock = ByteArray(64)
        val w = IntArray(64)
        val tail = ByteArray(64)
        try {
            initHmacMidstates(key, iPadState, oPadState, keyBlock, w, tail)
            sha256Finalize(iPadState, 64L, data, offset, length, w, tail)
            for (i in 0 until 8) w[i] = iPadState[i]
            w[8] = 0x80000000.toInt()
            w[9] = 0; w[10] = 0; w[11] = 0; w[12] = 0; w[13] = 0; w[14] = 0
            w[15] = 768 // (64-byte opad + 32-byte inner digest) * 8 bits
            sha256Compress(oPadState, w)
            val out = ByteArray(32)
            writeStateBE(oPadState, out, 0, 32)
            return out
        } finally {
            iPadState.fill(0)
            oPadState.fill(0)
            keyBlock.fill(0)
            w.fill(0)
            tail.fill(0)
        }
    }

    fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int, keyLenBytes: Int = 32): ByteArray {
        require(iterations >= 1) { "PBKDF2 iterations must be >= 1, got $iterations" }
        require(keyLenBytes >= 1) { "PBKDF2 keyLenBytes must be >= 1, got $keyLenBytes" }
        val blocks = ((keyLenBytes.toLong() + 31L) / 32L).toInt()
        val out = ByteArray(keyLenBytes)
        val iPadState = IntArray(8)
        val oPadState = IntArray(8)
        val workState = IntArray(8)
        val uWords = IntArray(8)
        val accWords = IntArray(8)
        val keyBlock = ByteArray(64)
        val w = IntArray(64)
        val tail = ByteArray(64)
        val sb = ByteArray(salt.size + 4)
        try {
            initHmacMidstates(password, iPadState, oPadState, keyBlock, w, tail)
            salt.copyInto(sb, 0)
            for (block in 1..blocks) {
                sb[salt.size] = ((block ushr 24) and 0xFF).toByte()
                sb[salt.size + 1] = ((block ushr 16) and 0xFF).toByte()
                sb[salt.size + 2] = ((block ushr 8) and 0xFF).toByte()
                sb[salt.size + 3] = (block and 0xFF).toByte()

                // U_1 = HMAC(password, salt || INT_32_BE(block))
                iPadState.copyInto(workState)
                sha256Finalize(workState, 64L, sb, 0, sb.size, w, tail)
                for (i in 0 until 8) w[i] = workState[i]
                w[8] = 0x80000000.toInt()
                w[9] = 0; w[10] = 0; w[11] = 0; w[12] = 0; w[13] = 0; w[14] = 0
                w[15] = 768
                oPadState.copyInto(workState)
                sha256Compress(workState, w)
                for (i in 0 until 8) {
                    val v = workState[i]
                    uWords[i] = v
                    accWords[i] = v
                }

                // U_2 .. U_c operating purely on 8-int words with cached ipad/opad midstates
                for (iter in 1 until iterations) {
                    for (i in 0 until 8) w[i] = uWords[i]
                    w[8] = 0x80000000.toInt()
                    w[9] = 0; w[10] = 0; w[11] = 0; w[12] = 0; w[13] = 0; w[14] = 0
                    w[15] = 768
                    iPadState.copyInto(workState)
                    sha256Compress(workState, w)

                    for (i in 0 until 8) w[i] = workState[i]
                    w[8] = 0x80000000.toInt()
                    w[9] = 0; w[10] = 0; w[11] = 0; w[12] = 0; w[13] = 0; w[14] = 0
                    w[15] = 768
                    oPadState.copyInto(workState)
                    sha256Compress(workState, w)

                    for (i in 0 until 8) {
                        val v = workState[i]
                        uWords[i] = v
                        accWords[i] = accWords[i] xor v
                    }
                }

                val outOffset = (block - 1) * 32
                writeStateBE(accWords, out, outOffset, minOf(32, keyLenBytes - outOffset))
            }
            return out
        } finally {
            iPadState.fill(0)
            oPadState.fill(0)
            workState.fill(0)
            uWords.fill(0)
            accWords.fill(0)
            keyBlock.fill(0)
            w.fill(0)
            tail.fill(0)
            sb.fill(0)
        }
    }

    // --- ChaCha20 stream cipher (RFC 8439) ---

    fun chacha20Xor(
        key32: ByteArray,
        nonce12: ByteArray,
        counter: Int,
        input: ByteArray,
        inputOffset: Int = 0,
        length: Int = input.size - inputOffset
    ): ByteArray {
        require(key32.size == 32) { "ChaCha20 key must be 32 bytes" }
        require(nonce12.size == 12) { "ChaCha20 nonce must be 12 bytes" }
        val blocksNeeded = (length.toLong() + 63L) / 64L
        val startCounter = counter.toUInt().toLong()
        require(startCounter + blocksNeeded <= 0x1_0000_0000L) { "ChaCha20 32-bit block counter overflow" }
        val out = ByteArray(length)
        if (length == 0) return out
        val state = IntArray(16)
        val w = IntArray(16)
        val ks = ByteArray(64)
        try {
            state[0] = 0x61707865
            state[1] = 0x3320646e
            state[2] = 0x79622d32
            state[3] = 0x6b206574
            for (i in 0 until 8) state[4 + i] = readIntLE(key32, i * 4)
            for (i in 0 until 3) state[13 + i] = readIntLE(nonce12, i * 4)

            var blockCounter = counter
            var pos = 0
            while (pos < length) {
                state[12] = blockCounter++
                chacha20Block(state, w, ks)
                val n = minOf(64, length - pos)
                for (i in 0 until n) {
                    out[pos + i] = (input[inputOffset + pos + i].toInt() xor ks[i].toInt()).toByte()
                }
                pos += n
            }
            return out
        } finally {
            state.fill(0)
            w.fill(0)
            ks.fill(0)
        }
    }

    private fun chacha20Block(state: IntArray, w: IntArray, out: ByteArray) {
        state.copyInto(w)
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
        for (i in 0 until 16) {
            val v = w[i] + state[i]
            out[i * 4] = (v and 0xFF).toByte()
            out[i * 4 + 1] = ((v ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((v ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((v ushr 24) and 0xFF).toByte()
        }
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

    // --- AES-256 (FIPS 197) + GCM AEAD (NIST SP 800-38D) ---

    private val AES_SBOX = intArrayOf(
        0x63, 0x7c, 0x77, 0x7b, 0xf2, 0x6b, 0x6f, 0xc5, 0x30, 0x01, 0x67, 0x2b, 0xfe, 0xd7, 0xab, 0x76,
        0xca, 0x82, 0xc9, 0x7d, 0xfa, 0x59, 0x47, 0xf0, 0xad, 0xd4, 0xa2, 0xaf, 0x9c, 0xa4, 0x72, 0xc0,
        0xb7, 0xfd, 0x93, 0x26, 0x36, 0x3f, 0xf7, 0xcc, 0x34, 0xa5, 0xe5, 0xf1, 0x71, 0xd8, 0x31, 0x15,
        0x04, 0xc7, 0x23, 0xc3, 0x18, 0x96, 0x05, 0x9a, 0x07, 0x12, 0x80, 0xe2, 0xeb, 0x27, 0xb2, 0x75,
        0x09, 0x83, 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0, 0x52, 0x3b, 0xd6, 0xb3, 0x29, 0xe3, 0x2f, 0x84,
        0x53, 0xd1, 0x00, 0xed, 0x20, 0xfc, 0xb1, 0x5b, 0x6a, 0xcb, 0xbe, 0x39, 0x4a, 0x4c, 0x58, 0xcf,
        0xd0, 0xef, 0xaa, 0xfb, 0x43, 0x4d, 0x33, 0x85, 0x45, 0xf9, 0x02, 0x7f, 0x50, 0x3c, 0x9f, 0xa8,
        0x51, 0xa3, 0x40, 0x8f, 0x92, 0x9d, 0x38, 0xf5, 0xbc, 0xb6, 0xda, 0x21, 0x10, 0xff, 0xf3, 0xd2,
        0xcd, 0x0c, 0x13, 0xec, 0x5f, 0x97, 0x44, 0x17, 0xc4, 0xa7, 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
        0x60, 0x81, 0x4f, 0xdc, 0x22, 0x2a, 0x90, 0x88, 0x46, 0xee, 0xb8, 0x14, 0xde, 0x5e, 0x0b, 0xdb,
        0xe0, 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2, 0xd3, 0xac, 0x62, 0x91, 0x95, 0xe4, 0x79,
        0xe7, 0xc8, 0x37, 0x6d, 0x8d, 0xd5, 0x4e, 0xa9, 0x6c, 0x56, 0xf4, 0xea, 0x65, 0x7a, 0xae, 0x08,
        0xba, 0x78, 0x25, 0x2e, 0x1c, 0xa6, 0xb4, 0xc6, 0xe8, 0xdd, 0x74, 0x1f, 0x4b, 0xbd, 0x8b, 0x8a,
        0x70, 0x3e, 0xb5, 0x66, 0x48, 0x03, 0xf6, 0x0e, 0x61, 0x35, 0x57, 0xb9, 0x86, 0xc1, 0x1d, 0x9e,
        0xe1, 0xf8, 0x98, 0x11, 0x69, 0xd9, 0x8e, 0x94, 0x9b, 0x1e, 0x87, 0xe9, 0xce, 0x55, 0x28, 0xdf,
        0x8c, 0xa1, 0x89, 0x0d, 0xbf, 0xe6, 0x42, 0x68, 0x41, 0x99, 0x2d, 0x0f, 0xb0, 0x54, 0xbb, 0x16
    )

    private val AES_RCON = intArrayOf(0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40)

    internal fun aes256ExpandKey(key32: ByteArray): IntArray {
        require(key32.size == 32) { "AES-256 key must be 32 bytes" }
        val w = IntArray(60)
        for (i in 0 until 8) {
            w[i] = ((key32[i * 4].toInt() and 0xFF) shl 24) or
                ((key32[i * 4 + 1].toInt() and 0xFF) shl 16) or
                ((key32[i * 4 + 2].toInt() and 0xFF) shl 8) or
                (key32[i * 4 + 3].toInt() and 0xFF)
        }
        for (i in 8 until 60) {
            var temp = w[i - 1]
            if (i % 8 == 0) {
                temp = aesSubWord(temp.rotateLeft(8)) xor (AES_RCON[i / 8 - 1] shl 24)
            } else if (i % 8 == 4) {
                temp = aesSubWord(temp)
            }
            w[i] = w[i - 8] xor temp
        }
        return w
    }

    private fun aesSubWord(word: Int): Int =
        (AES_SBOX[(word ushr 24) and 0xFF] shl 24) or
            (AES_SBOX[(word ushr 16) and 0xFF] shl 16) or
            (AES_SBOX[(word ushr 8) and 0xFF] shl 8) or
            AES_SBOX[word and 0xFF]

    private fun xtime(b: Int): Int {
        val mask = -((b ushr 7) and 1)
        return ((b shl 1) xor (0x1B and mask)) and 0xFF
    }

    private fun addRoundKey(roundKeys: IntArray, s: IntArray, round: Int) {
        val base = round * 4
        for (c in 0 until 4) {
            val rk = roundKeys[base + c]
            val idx = c * 4
            s[idx] = s[idx] xor ((rk ushr 24) and 0xFF)
            s[idx + 1] = s[idx + 1] xor ((rk ushr 16) and 0xFF)
            s[idx + 2] = s[idx + 2] xor ((rk ushr 8) and 0xFF)
            s[idx + 3] = s[idx + 3] xor (rk and 0xFF)
        }
    }

    internal fun aes256EncryptBlock(roundKeys: IntArray, input: ByteArray, out: ByteArray) {
        val scratch = IntArray(16)
        try {
            aes256EncryptBlock(roundKeys, input, out, scratch)
        } finally {
            scratch.fill(0)
        }
    }

    internal fun aes256EncryptBlock(roundKeys: IntArray, input: ByteArray, out: ByteArray, s: IntArray) {
        for (i in 0 until 16) {
            s[i] = input[i].toInt() and 0xFF
        }

        addRoundKey(roundKeys, s, 0)

        for (round in 1..14) {
            // SubBytes
            for (i in 0 until 16) {
                s[i] = AES_SBOX[s[i]]
            }
            // ShiftRows (column-major layout: index = col * 4 + row)
            var t = s[1]; s[1] = s[5]; s[5] = s[9]; s[9] = s[13]; s[13] = t
            t = s[2]; s[2] = s[10]; s[10] = t
            t = s[6]; s[6] = s[14]; s[14] = t
            t = s[15]; s[15] = s[11]; s[11] = s[7]; s[7] = s[3]; s[3] = t

            // MixColumns (rounds 1..13 only)
            if (round < 14) {
                for (c in 0 until 4) {
                    val i = c * 4
                    val a0 = s[i]; val a1 = s[i + 1]; val a2 = s[i + 2]; val a3 = s[i + 3]
                    val all = a0 xor a1 xor a2 xor a3
                    s[i] = a0 xor all xor xtime(a0 xor a1)
                    s[i + 1] = a1 xor all xor xtime(a1 xor a2)
                    s[i + 2] = a2 xor all xor xtime(a2 xor a3)
                    s[i + 3] = a3 xor all xor xtime(a3 xor a0)
                }
            }

            addRoundKey(roundKeys, s, round)
        }

        for (i in 0 until 16) {
            out[i] = s[i].toByte()
        }
    }

    internal fun readLongBE(b: ByteArray, offset: Int): Long =
        ((b[offset].toLong() and 0xFFL) shl 56) or
            ((b[offset + 1].toLong() and 0xFFL) shl 48) or
            ((b[offset + 2].toLong() and 0xFFL) shl 40) or
            ((b[offset + 3].toLong() and 0xFFL) shl 32) or
            ((b[offset + 4].toLong() and 0xFFL) shl 24) or
            ((b[offset + 5].toLong() and 0xFFL) shl 16) or
            ((b[offset + 6].toLong() and 0xFFL) shl 8) or
            (b[offset + 7].toLong() and 0xFFL)

    private fun writeLongBE(v: Long, out: ByteArray, offset: Int) {
        out[offset] = ((v ushr 56) and 0xFFL).toByte()
        out[offset + 1] = ((v ushr 48) and 0xFFL).toByte()
        out[offset + 2] = ((v ushr 40) and 0xFFL).toByte()
        out[offset + 3] = ((v ushr 32) and 0xFFL).toByte()
        out[offset + 4] = ((v ushr 24) and 0xFFL).toByte()
        out[offset + 5] = ((v ushr 16) and 0xFFL).toByte()
        out[offset + 6] = ((v ushr 8) and 0xFFL).toByte()
        out[offset + 7] = (v and 0xFFL).toByte()
    }

    // Constant-time GF(2^128) multiplication per NIST SP 800-38D Algorithm 1
    private fun gf128Mul(xHi: Long, xLo: Long, yHi: Long, yLo: Long, out: LongArray) {
        var zHi = 0L
        var zLo = 0L
        var vHi = yHi
        var vLo = yLo
        val rConst = 0xE100000000000000uL.toLong()
        for (i in 0 until 128) {
            val bit = if (i < 64) (xHi ushr (63 - i)) and 1L else (xLo ushr (127 - i)) and 1L
            val mask = -bit
            zHi = zHi xor (vHi and mask)
            zLo = zLo xor (vLo and mask)
            val lsb = vLo and 1L
            vLo = (vLo ushr 1) or (vHi shl 63)
            vHi = vHi ushr 1
            vHi = vHi xor (rConst and (-lsb))
        }
        out[0] = zHi
        out[1] = zLo
    }

    private fun ghash(
        hHi: Long,
        hLo: Long,
        aad: ByteArray,
        ciphertext: ByteArray,
        ctOffset: Int,
        ctLen: Int,
        out: ByteArray,
        block: ByteArray,
        mulOut: LongArray
    ) {
        var yHi = 0L
        var yLo = 0L

        fun absorb(data: ByteArray, start: Int, len: Int) {
            var offset = 0
            while (offset < len) {
                val n = minOf(16, len - offset)
                val bHi: Long
                val bLo: Long
                if (n == 16) {
                    bHi = readLongBE(data, start + offset)
                    bLo = readLongBE(data, start + offset + 8)
                } else {
                    block.fill(0)
                    data.copyInto(block, 0, start + offset, start + offset + n)
                    bHi = readLongBE(block, 0)
                    bLo = readLongBE(block, 8)
                }
                gf128Mul(yHi xor bHi, yLo xor bLo, hHi, hLo, mulOut)
                yHi = mulOut[0]
                yLo = mulOut[1]
                offset += 16
            }
        }

        absorb(aad, 0, aad.size)
        absorb(ciphertext, ctOffset, ctLen)

        // Final length block: [bitlen(A) || bitlen(C)] as 64-bit big-endian integers
        val aBits = aad.size.toLong() * 8L
        val cBits = ctLen.toLong() * 8L
        gf128Mul(yHi xor aBits, yLo xor cBits, hHi, hLo, mulOut)
        writeLongBE(mulOut[0], out, 0)
        writeLongBE(mulOut[1], out, 8)
    }

    private fun gcmInc32(counterBlock: ByteArray) {
        var c = ((counterBlock[12].toInt() and 0xFF) shl 24) or
            ((counterBlock[13].toInt() and 0xFF) shl 16) or
            ((counterBlock[14].toInt() and 0xFF) shl 8) or
            (counterBlock[15].toInt() and 0xFF)
        c += 1
        counterBlock[12] = ((c ushr 24) and 0xFF).toByte()
        counterBlock[13] = ((c ushr 16) and 0xFF).toByte()
        counterBlock[14] = ((c ushr 8) and 0xFF).toByte()
        counterBlock[15] = (c and 0xFF).toByte()
    }

    private fun gcmCtrInto(
        roundKeys: IntArray,
        j0: ByteArray,
        input: ByteArray,
        inputOffset: Int,
        length: Int,
        out: ByteArray,
        cb: ByteArray,
        ks: ByteArray,
        aesScratch: IntArray
    ) {
        j0.copyInto(cb)
        var offset = 0
        while (offset < length) {
            gcmInc32(cb)
            aes256EncryptBlock(roundKeys, cb, ks, aesScratch)
            val n = minOf(16, length - offset)
            for (i in 0 until n) {
                out[offset + i] = (input[inputOffset + offset + i].toInt() xor ks[i].toInt()).toByte()
            }
            offset += n
        }
    }

    internal fun aes256GcmEncryptWithKey(
        roundKeys: IntArray,
        hHi: Long,
        hLo: Long,
        iv12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray
    ): ByteArray {
        require(iv12.size == 12) { "AES-256-GCM IV must be 12 bytes" }
        val j0 = ByteArray(16)
        val cb = ByteArray(16)
        val ks = ByteArray(16)
        val s = ByteArray(16)
        val tagMask = ByteArray(16)
        val ghashBlock = ByteArray(16)
        val mulOut = LongArray(2)
        val aesScratch = IntArray(16)
        try {
            iv12.copyInto(j0, 0)
            j0[15] = 1

            val out = ByteArray(plaintext.size + 16)
            gcmCtrInto(roundKeys, j0, plaintext, 0, plaintext.size, out, cb, ks, aesScratch)
            ghash(hHi, hLo, aad, out, 0, plaintext.size, s, ghashBlock, mulOut)
            aes256EncryptBlock(roundKeys, j0, tagMask, aesScratch)

            for (i in 0 until 16) {
                out[plaintext.size + i] = (s[i].toInt() xor tagMask[i].toInt()).toByte()
            }
            return out
        } finally {
            j0.fill(0)
            cb.fill(0)
            ks.fill(0)
            s.fill(0)
            tagMask.fill(0)
            ghashBlock.fill(0)
            mulOut.fill(0)
            aesScratch.fill(0)
        }
    }

    internal fun aes256GcmDecryptWithKey(
        roundKeys: IntArray,
        hHi: Long,
        hLo: Long,
        iv12: ByteArray,
        ciphertextAndTag: ByteArray,
        offset: Int,
        length: Int,
        aad: ByteArray
    ): ByteArray {
        require(iv12.size == 12) { "AES-256-GCM IV must be 12 bytes" }
        require(length >= 16) { DECRYPTION_FAILED_MESSAGE }
        val ctLen = length - 16
        val j0 = ByteArray(16)
        val cb = ByteArray(16)
        val ks = ByteArray(16)
        val s = ByteArray(16)
        val tagMask = ByteArray(16)
        val expectedTag = ByteArray(16)
        val ghashBlock = ByteArray(16)
        val mulOut = LongArray(2)
        val aesScratch = IntArray(16)
        try {
            iv12.copyInto(j0, 0)
            j0[15] = 1

            ghash(hHi, hLo, aad, ciphertextAndTag, offset, ctLen, s, ghashBlock, mulOut)
            aes256EncryptBlock(roundKeys, j0, tagMask, aesScratch)
            for (i in 0 until 16) {
                expectedTag[i] = (s[i].toInt() xor tagMask[i].toInt()).toByte()
            }

            require(constantTimeEquals(ciphertextAndTag, offset + ctLen, expectedTag, 0, 16)) {
                DECRYPTION_FAILED_MESSAGE
            }
            val plaintext = ByteArray(ctLen)
            gcmCtrInto(roundKeys, j0, ciphertextAndTag, offset, ctLen, plaintext, cb, ks, aesScratch)
            return plaintext
        } finally {
            j0.fill(0)
            cb.fill(0)
            ks.fill(0)
            s.fill(0)
            tagMask.fill(0)
            expectedTag.fill(0)
            ghashBlock.fill(0)
            mulOut.fill(0)
            aesScratch.fill(0)
        }
    }

    /**
     * Encrypts [plaintext] with AES-256-GCM (NIST SP 800-38D), returning `ciphertext || tag16`.
     * Requires a 32-byte key and standard 12-byte IV.
     */
    fun aes256GcmEncrypt(
        key32: ByteArray,
        iv12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        require(key32.size == 32) { "AES-256-GCM key must be 32 bytes" }
        require(iv12.size == 12) { "AES-256-GCM IV must be 12 bytes" }
        val roundKeys = aes256ExpandKey(key32)
        val hBlock = ByteArray(16)
        val aesScratch = IntArray(16)
        try {
            aes256EncryptBlock(roundKeys, hBlock, hBlock, aesScratch)
            val hHi = readLongBE(hBlock, 0)
            val hLo = readLongBE(hBlock, 8)
            return aes256GcmEncryptWithKey(roundKeys, hHi, hLo, iv12, plaintext, aad)
        } finally {
            roundKeys.fill(0)
            hBlock.fill(0)
            aesScratch.fill(0)
        }
    }

    /**
     * Authenticates and decrypts `ciphertext || tag16` with AES-256-GCM (NIST SP 800-38D).
     * Verifies the 16-byte authentication tag in constant time before decrypting.
     */
    fun aes256GcmDecrypt(
        key32: ByteArray,
        iv12: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        require(key32.size == 32) { "AES-256-GCM key must be 32 bytes" }
        require(iv12.size == 12) { "AES-256-GCM IV must be 12 bytes" }
        require(ciphertextAndTag.size >= 16) { DECRYPTION_FAILED_MESSAGE }
        val roundKeys = aes256ExpandKey(key32)
        val hBlock = ByteArray(16)
        val aesScratch = IntArray(16)
        try {
            aes256EncryptBlock(roundKeys, hBlock, hBlock, aesScratch)
            val hHi = readLongBE(hBlock, 0)
            val hLo = readLongBE(hBlock, 8)
            return aes256GcmDecryptWithKey(roundKeys, hHi, hLo, iv12, ciphertextAndTag, 0, ciphertextAndTag.size, aad)
        } finally {
            roundKeys.fill(0)
            hBlock.fill(0)
            aesScratch.fill(0)
        }
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        return constantTimeEquals(a, 0, b, 0, a.size)
    }

    fun constantTimeEquals(a: ByteArray, aOffset: Int, b: ByteArray, bOffset: Int, length: Int): Boolean {
        var diff = 0
        for (i in 0 until length) {
            diff = diff or (a[aOffset + i].toInt() xor b[bOffset + i].toInt())
        }
        return diff == 0
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        val lenA = a.length
        val lenB = b.length
        val maxLen = maxOf(lenA, lenB)
        var diff = lenA xor lenB
        for (i in 0 until maxLen) {
            val ca = if (i < lenA) a[i].code else 0
            val cb = if (i < lenB) b[i].code else 0
            diff = diff or (ca xor cb)
        }
        return diff == 0
    }

    internal fun utf8ByteLength(cs: CharSequence): Int {
        var count = 0L
        var i = 0
        while (i < cs.length) {
            val c = cs[i].code
            when {
                c < 0x80 -> {
                    count += 1L
                    i += 1
                }
                c < 0x800 -> {
                    count += 2L
                    i += 1
                }
                c in 0xD800..0xDBFF && i + 1 < cs.length && cs[i + 1].code in 0xDC00..0xDFFF -> {
                    count += 4L
                    i += 2
                }
                else -> {
                    count += 3L
                    i += 1
                }
            }
        }
        require(count <= Int.MAX_VALUE) { "UTF-8 encoded length overflows Int" }
        return count.toInt()
    }

    /** Encodes [cs] to UTF-8 directly without allocating an intermediate `String` copy. */
    internal fun charSequenceToUtf8(cs: CharSequence): ByteArray {
        val out = ByteArray(utf8ByteLength(cs))
        var pos = 0
        var i = 0
        while (i < cs.length) {
            val c = cs[i].code
            when {
                c < 0x80 -> {
                    out[pos++] = c.toByte()
                    i += 1
                }
                c < 0x800 -> {
                    out[pos++] = (0xC0 or (c ushr 6)).toByte()
                    out[pos++] = (0x80 or (c and 0x3F)).toByte()
                    i += 1
                }
                c in 0xD800..0xDBFF && i + 1 < cs.length && cs[i + 1].code in 0xDC00..0xDFFF -> {
                    val cp = 0x10000 + ((c - 0xD800) shl 10) + (cs[i + 1].code - 0xDC00)
                    out[pos++] = (0xF0 or (cp ushr 18)).toByte()
                    out[pos++] = (0x80 or ((cp ushr 12) and 0x3F)).toByte()
                    out[pos++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                    out[pos++] = (0x80 or (cp and 0x3F)).toByte()
                    i += 2
                }
                c in 0xD800..0xDFFF -> {
                    // Unpaired surrogate -> U+FFFD replacement character (matches String.encodeToByteArray)
                    out[pos++] = 0xEF.toByte()
                    out[pos++] = 0xBF.toByte()
                    out[pos++] = 0xBD.toByte()
                    i += 1
                }
                else -> {
                    out[pos++] = (0xE0 or (c ushr 12)).toByte()
                    out[pos++] = (0x80 or ((c ushr 6) and 0x3F)).toByte()
                    out[pos++] = (0x80 or (c and 0x3F)).toByte()
                    i += 1
                }
            }
        }
        return out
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
 * Provides both:
 * - [AES_256_PBE_GCM]: PBKDF2-HMAC-SHA256 + NIST SP 800-38D AES-256-GCM AEAD
 * - [CHACHA20_HMAC_SHA256]: PBKDF2-HMAC-SHA256 + domain-separated ChaCha20 + Encrypt-then-MAC HMAC-SHA256
 *
 * Every ciphertext uses OS/runtime CSPRNG nonces (`secureRandomBytes`) and is portable across
 * JVM, Native, JS, WasmJS, and WasmWasi with zero external dependencies.
 *
 * ### Security caveats
 * - **96-bit random nonce limit:** Each [Encryptor] derives a single key from `(password, salt)`. With random
 *   12-byte nonces, rotate keys well before 2^32 (~4 billion) encryptions under the same key (NIST SP 800-38D
 *   birthday collision bound).
 * - **No contextual AAD or built-in key rotation:** Only the format version byte is authenticated as AAD.
 *   Ciphertexts are not bound to a specific table, column, or row (an attacker with DB write access could copy a
 *   ciphertext across rows/columns sharing the same [Encryptor]). Manage key rotation at the application layer.
 * - **Software AES cache-timing:** [AES_256_PBE_GCM] uses a pure-Kotlin S-box lookup table (without hardware
 *   AES-NI), which can leak timing information on shared-cache hosts; prefer [CHACHA20_HMAC_SHA256] (ARX-only,
 *   no secret-indexed tables) when cache-timing resistance is critical.
 * - **UTF-8 column sizing:** Pass plaintext **UTF-8 byte** counts (not Kotlin `String.length` UTF-16 code units)
 *   to [Encryptor.maxColLength] when sizing `encryptedVarchar` columns.
 * - **Managed memory lifecycle:** Intermediate scratch buffers are zeroed in `finally` blocks, while derived
 *   keys remain resident in the returned [Encryptor] closure until garbage-collected.
 */
@OptIn(InternalApi::class)
object Algorithms {
    private const val VERSION_CHACHA20_HMAC: Byte = 0x01
    private const val VERSION_AES_256_GCM: Byte = 0x02
    private const val HEADER_SIZE = 1
    private const val NONCE_SIZE = 12
    private const val HMAC_TAG_SIZE = 32
    private const val GCM_TAG_SIZE = 16

    /** Minimum allowed PBKDF2-HMAC-SHA256 iteration count for password-based encryption key derivation. */
    const val MIN_PBE_ITERATIONS = 10_000

    /**
     * Default PBKDF2-HMAC-SHA256 iteration count for password-based encryption key derivation (OWASP 2023+ guidance).
     *
     * Callers decrypting legacy ciphertexts derived with the prior `100_000` default must pass `iterations = 100_000`
     * explicitly.
     */
    const val DEFAULT_PBE_ITERATIONS = 600_000

    private fun checkedLength(inputByteSize: Int, overhead: Int, multiplier: Int): Int {
        require(inputByteSize >= 0) { "inputByteSize must be >= 0, got $inputByteSize" }
        val result = (inputByteSize.toLong() + overhead.toLong()) * multiplier.toLong()
        require(result <= Int.MAX_VALUE) { "Encrypted length overflows Int for inputByteSize=$inputByteSize" }
        return result.toInt()
    }

    private fun decodeHexOrThrow(hex: String): ByteArray = try {
        KmpCrypto.fromHex(hex)
    } catch (_: IllegalArgumentException) {
        throw IllegalArgumentException(KmpCrypto.DECRYPTION_FAILED_MESSAGE)
    }

    private fun deriveKey(password: CharSequence, salt: CharSequence, iterations: Int): ByteArray {
        require(password.isNotEmpty()) { "Encryption password must not be empty" }
        require(salt.isNotEmpty()) { "Encryption salt must not be empty" }
        require(iterations >= MIN_PBE_ITERATIONS) {
            "Key derivation iterations must be >= $MIN_PBE_ITERATIONS, got $iterations"
        }
        val passwordBytes = KmpCrypto.charSequenceToUtf8(password)
        val saltBytes = KmpCrypto.charSequenceToUtf8(salt)
        return try {
            KmpCrypto.pbkdf2HmacSha256(
                password = passwordBytes,
                salt = saltBytes,
                iterations = iterations,
                keyLenBytes = 32
            )
        } finally {
            passwordBytes.fill(0)
            saltBytes.fill(0)
        }
    }

    /**
     * Creates an authenticated [Encryptor] using PBKDF2-HMAC-SHA256 (32-byte master key +
     * domain-separated `enc`/`mac` subkeys) + ChaCha20 + Encrypt-then-MAC HMAC-SHA256.
     *
     * Packet layout: `[version=0x01 (1B) || nonce (12B) || ciphertext (N) || hmacSha256Tag (32B)]`.
     *
     * Uses ARX-only ChaCha20 (no secret-indexed S-box tables). Rotate `(password, salt)` well before
     * 2^32 encryptions to stay within the 96-bit random-nonce birthday bound.
     */
    fun CHACHA20_HMAC_SHA256(
        password: CharSequence,
        salt: CharSequence,
        iterations: Int = DEFAULT_PBE_ITERATIONS
    ): Encryptor {
        val masterKey = deriveKey(password, salt, iterations)
        val encKey: ByteArray
        val macKey: ByteArray
        try {
            encKey = KmpCrypto.hmacSha256(masterKey, "exposed-crypt-chacha20-enc-v1".encodeToByteArray())
            macKey = KmpCrypto.hmacSha256(masterKey, "exposed-crypt-chacha20-mac-v1".encodeToByteArray())
        } finally {
            masterKey.fill(0)
        }

        fun encryptRaw(plain: ByteArray): ByteArray {
            val nonce = secureRandomBytes(NONCE_SIZE)
            val ciphertext = KmpCrypto.chacha20Xor(encKey, nonce, 1, plain)
            val bodyLen = HEADER_SIZE + NONCE_SIZE + ciphertext.size
            val out = ByteArray(bodyLen + HMAC_TAG_SIZE)
            out[0] = VERSION_CHACHA20_HMAC
            nonce.copyInto(out, HEADER_SIZE)
            ciphertext.copyInto(out, HEADER_SIZE + NONCE_SIZE)
            val tag = KmpCrypto.hmacSha256(macKey, out, 0, bodyLen)
            tag.copyInto(out, bodyLen)
            return out
        }

        fun decryptRaw(packet: ByteArray): ByteArray {
            require(packet.size >= HEADER_SIZE + NONCE_SIZE + HMAC_TAG_SIZE) {
                KmpCrypto.DECRYPTION_FAILED_MESSAGE
            }
            require(packet[0] == VERSION_CHACHA20_HMAC) {
                KmpCrypto.DECRYPTION_FAILED_MESSAGE
            }
            val bodyLen = packet.size - HMAC_TAG_SIZE
            val expectedTag = KmpCrypto.hmacSha256(macKey, packet, 0, bodyLen)
            try {
                require(KmpCrypto.constantTimeEquals(packet, bodyLen, expectedTag, 0, HMAC_TAG_SIZE)) {
                    KmpCrypto.DECRYPTION_FAILED_MESSAGE
                }
            } finally {
                expectedTag.fill(0)
            }
            val nonce = packet.copyOfRange(HEADER_SIZE, HEADER_SIZE + NONCE_SIZE)
            return KmpCrypto.chacha20Xor(encKey, nonce, 1, packet, HEADER_SIZE + NONCE_SIZE, bodyLen - HEADER_SIZE - NONCE_SIZE)
        }

        val overhead = HEADER_SIZE + NONCE_SIZE + HMAC_TAG_SIZE
        return Encryptor(
            encryptFn = { plain ->
                val plainBytes = plain.encodeToByteArray()
                try {
                    KmpCrypto.toHex(encryptRaw(plainBytes))
                } finally {
                    plainBytes.fill(0)
                }
            },
            decryptFn = { hex ->
                val plainBytes = decryptRaw(decodeHexOrThrow(hex))
                try {
                    plainBytes.decodeToString()
                } finally {
                    plainBytes.fill(0)
                }
            },
            maxColLengthFn = { inputByteSize -> checkedLength(inputByteSize, overhead, 2) },
            encryptBytesFn = ::encryptRaw,
            decryptBytesFn = ::decryptRaw,
            maxByteLengthFn = { inputByteSize -> checkedLength(inputByteSize, overhead, 1) }
        )
    }

    /**
     * Creates an authenticated [Encryptor] using PBKDF2-HMAC-SHA256 + NIST SP 800-38D **AES-256-GCM**.
     *
     * Packet layout: `[version=0x02 (1B, authenticated as AAD) || iv (12B) || ciphertext (N) || gcmTag (16B)]`.
     *
     * Precomputes the AES-256 round-key schedule and GHASH subkey `H` once per [Encryptor] instance.
     * Note: pure-software S-box lookups are not cache-timing immune; prefer [CHACHA20_HMAC_SHA256] on untrusted
     * shared-cache environments, and rotate keys well before 2^32 random-IV encryptions.
     */
    fun AES_256_PBE_GCM(
        password: CharSequence,
        salt: CharSequence,
        iterations: Int = DEFAULT_PBE_ITERATIONS
    ): Encryptor {
        val key = deriveKey(password, salt, iterations)
        val roundKeys: IntArray
        val hHi: Long
        val hLo: Long
        val hBlock = ByteArray(16)
        try {
            roundKeys = KmpCrypto.aes256ExpandKey(key)
            KmpCrypto.aes256EncryptBlock(roundKeys, hBlock, hBlock)
            hHi = KmpCrypto.readLongBE(hBlock, 0)
            hLo = KmpCrypto.readLongBE(hBlock, 8)
        } finally {
            key.fill(0)
            hBlock.fill(0)
        }
        val aad = byteArrayOf(VERSION_AES_256_GCM)

        fun encryptRaw(plain: ByteArray): ByteArray {
            val iv = secureRandomBytes(NONCE_SIZE)
            val ctAndTag = KmpCrypto.aes256GcmEncryptWithKey(roundKeys, hHi, hLo, iv, plain, aad)
            val out = ByteArray(HEADER_SIZE + NONCE_SIZE + ctAndTag.size)
            out[0] = VERSION_AES_256_GCM
            iv.copyInto(out, HEADER_SIZE)
            ctAndTag.copyInto(out, HEADER_SIZE + NONCE_SIZE)
            return out
        }

        fun decryptRaw(packet: ByteArray): ByteArray {
            require(packet.size >= HEADER_SIZE + NONCE_SIZE + GCM_TAG_SIZE) {
                KmpCrypto.DECRYPTION_FAILED_MESSAGE
            }
            require(packet[0] == VERSION_AES_256_GCM) {
                KmpCrypto.DECRYPTION_FAILED_MESSAGE
            }
            val iv = packet.copyOfRange(HEADER_SIZE, HEADER_SIZE + NONCE_SIZE)
            return KmpCrypto.aes256GcmDecryptWithKey(
                roundKeys = roundKeys,
                hHi = hHi,
                hLo = hLo,
                iv12 = iv,
                ciphertextAndTag = packet,
                offset = HEADER_SIZE + NONCE_SIZE,
                length = packet.size - HEADER_SIZE - NONCE_SIZE,
                aad = aad
            )
        }

        val overhead = HEADER_SIZE + NONCE_SIZE + GCM_TAG_SIZE
        return Encryptor(
            encryptFn = { plain ->
                val plainBytes = plain.encodeToByteArray()
                try {
                    KmpCrypto.toHex(encryptRaw(plainBytes))
                } finally {
                    plainBytes.fill(0)
                }
            },
            decryptFn = { hex ->
                val plainBytes = decryptRaw(decodeHexOrThrow(hex))
                try {
                    plainBytes.decodeToString()
                } finally {
                    plainBytes.fill(0)
                }
            },
            maxColLengthFn = { inputByteSize -> checkedLength(inputByteSize, overhead, 2) },
            encryptBytesFn = ::encryptRaw,
            decryptBytesFn = ::decryptRaw,
            maxByteLengthFn = { inputByteSize -> checkedLength(inputByteSize, overhead, 1) }
        )
    }
}

/**
 * Pure Kotlin Multiplatform PBKDF2-HMAC-SHA256 password [Hasher] with per-hash OS/runtime CSPRNG salts,
 * strict stored-hash validation, and constant-time verification.
 *
 * Encoded format: `pbkdf2_sha256$<iterations>$<base64Salt>$<base64Hash>`. With default parameters (16-byte salt,
 * 32-byte hash, [DEFAULT_ITERATIONS] = 600,000 matching OWASP 2023+ guidance), encoded strings are ~91 characters;
 * size `varchar` columns to at least 100+ characters (or use `text`).
 *
 * On single-threaded JS/Wasm targets, 600,000 pure-Kotlin iterations can take noticeably longer; run hashing in
 * a worker or tune [iterations] (within [MIN_ITERATIONS]..[MAX_ITERATIONS]) according to your latency budget.
 *
 * [maxVerifyIterations] caps the iteration count accepted by [matches] (defaulting to [iterations]) so stored or
 * untrusted hashes cannot trigger unexpectedly expensive verification loops; raise it explicitly (up to
 * [MAX_ITERATIONS]) when migrating downward from a higher iteration count.
 */
@OptIn(ExperimentalEncodingApi::class, InternalApi::class)
class Pbkdf2Hasher(
    private val iterations: Int = DEFAULT_ITERATIONS,
    private val saltBytes: Int = 16,
    private val hashBytes: Int = 32,
    private val maxVerifyIterations: Int = iterations
) : Hasher {
    init {
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "PBKDF2 iterations must be in $MIN_ITERATIONS..$MAX_ITERATIONS, got $iterations"
        }
        require(maxVerifyIterations in iterations..MAX_ITERATIONS) {
            "PBKDF2 maxVerifyIterations must be in $iterations..$MAX_ITERATIONS, got $maxVerifyIterations"
        }
        require(saltBytes in MIN_SALT_BYTES..MAX_SALT_BYTES) {
            "PBKDF2 saltBytes must be in $MIN_SALT_BYTES..$MAX_SALT_BYTES, got $saltBytes"
        }
        require(hashBytes in MIN_HASH_BYTES..MAX_HASH_BYTES) {
            "PBKDF2 hashBytes must be in $MIN_HASH_BYTES..$MAX_HASH_BYTES, got $hashBytes"
        }
    }

    override fun hash(plainText: String): Hashed {
        val salt = secureRandomBytes(saltBytes)
        val pwBytes = KmpCrypto.charSequenceToUtf8(plainText)
        val derived = try {
            KmpCrypto.pbkdf2HmacSha256(pwBytes, salt, iterations, hashBytes)
        } finally {
            pwBytes.fill(0)
        }
        val encoded = try {
            "pbkdf2_sha256\$$iterations\$${Base64.encode(salt)}\$${Base64.encode(derived)}"
        } finally {
            derived.fill(0)
        }
        return Hashed(this, encoded)
    }

    private fun decodeBase64OrNull(value: String): ByteArray? = try {
        Base64.decode(value)
    } catch (_: IllegalArgumentException) {
        null
    }

    override fun matches(plainText: String, encodedValue: String): Boolean {
        if (encodedValue.length > MAX_ENCODED_LEN) return false
        val parts = encodedValue.split('$', limit = 5)
        if (parts.size != 4 || parts[0] != ALGORITHM_PREFIX) return false
        val iterPart = parts[1]
        if (iterPart.isEmpty() || iterPart[0] !in '1'..'9' || !iterPart.all { it in '0'..'9' }) return false
        val iter = iterPart.toIntOrNull() ?: return false
        if (iter !in MIN_ITERATIONS..maxVerifyIterations) return false
        if (parts[2].length > MAX_SALT_BASE64_LEN || parts[3].length > MAX_HASH_BASE64_LEN) return false
        val salt = decodeBase64OrNull(parts[2]) ?: return false
        if (salt.size !in MIN_SALT_BYTES..MAX_SALT_BYTES) return false
        val expected = decodeBase64OrNull(parts[3]) ?: return false
        return try {
            if (expected.size !in MIN_HASH_BYTES..MAX_HASH_BYTES) return false
            val pwBytes = KmpCrypto.charSequenceToUtf8(plainText)
            val actual = try {
                KmpCrypto.pbkdf2HmacSha256(pwBytes, salt, iter, expected.size)
            } finally {
                pwBytes.fill(0)
            }
            try {
                KmpCrypto.constantTimeEquals(actual, expected)
            } finally {
                actual.fill(0)
            }
        } finally {
            expected.fill(0)
        }
    }

    companion object {
        const val MIN_ITERATIONS = 10_000
        const val MAX_ITERATIONS = 2_000_000
        const val DEFAULT_ITERATIONS = 600_000
        const val MIN_SALT_BYTES = 8
        const val MAX_SALT_BYTES = 128
        const val MIN_HASH_BYTES = 16
        const val MAX_HASH_BYTES = 64

        private const val ALGORITHM_PREFIX = "pbkdf2_sha256"
        private const val MAX_SALT_BASE64_LEN = ((MAX_SALT_BYTES + 2) / 3) * 4
        private const val MAX_HASH_BASE64_LEN = ((MAX_HASH_BYTES + 2) / 3) * 4
        private val MAX_ENCODED_LEN =
            ALGORITHM_PREFIX.length + 3 + MAX_ITERATIONS.toString().length + MAX_SALT_BASE64_LEN + MAX_HASH_BASE64_LEN
    }
}
