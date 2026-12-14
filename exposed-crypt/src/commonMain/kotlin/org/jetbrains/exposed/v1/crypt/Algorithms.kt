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
        require(iterations >= 1) { "PBKDF2 iterations must be >= 1, got $iterations" }
        require(keyLenBytes >= 1) { "PBKDF2 keyLenBytes must be >= 1, got $keyLenBytes" }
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

    // --- ChaCha20 stream cipher (RFC 8439) ---

    fun chacha20Xor(key32: ByteArray, nonce12: ByteArray, counter: Int, input: ByteArray): ByteArray {
        require(key32.size == 32) { "ChaCha20 key must be 32 bytes" }
        require(nonce12.size == 12) { "ChaCha20 nonce must be 12 bytes" }
        val blocksNeeded = (input.size.toLong() + 63L) / 64L
        val startCounter = counter.toUInt().toLong()
        require(startCounter + blocksNeeded <= 0x1_0000_0000L) { "ChaCha20 32-bit block counter overflow" }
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

    private fun xtime(b: Int): Int = ((b shl 1) xor (if ((b and 0x80) != 0) 0x1B else 0)) and 0xFF

    internal fun aes256EncryptBlock(roundKeys: IntArray, input: ByteArray, out: ByteArray) {
        val s = IntArray(16) { input[it].toInt() and 0xFF }

        fun addRoundKey(round: Int) {
            val base = round * 4
            for (c in 0 until 4) {
                val rk = roundKeys[base + c]
                s[c * 4] = s[c * 4] xor ((rk ushr 24) and 0xFF)
                s[c * 4 + 1] = s[c * 4 + 1] xor ((rk ushr 16) and 0xFF)
                s[c * 4 + 2] = s[c * 4 + 2] xor ((rk ushr 8) and 0xFF)
                s[c * 4 + 3] = s[c * 4 + 3] xor (rk and 0xFF)
            }
        }

        addRoundKey(0)

        for (round in 1..14) {
            // SubBytes
            for (i in 0 until 16) {
                s[i] = AES_SBOX[s[i]]
            }
            // ShiftRows (column-major layout: index = col * 4 + row)
            // Row 1: shift left by 1
            var t = s[1]; s[1] = s[5]; s[5] = s[9]; s[9] = s[13]; s[13] = t
            // Row 2: shift left by 2
            t = s[2]; s[2] = s[10]; s[10] = t
            t = s[6]; s[6] = s[14]; s[14] = t
            // Row 3: shift left by 3 (= right by 1)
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

            addRoundKey(round)
        }

        for (i in 0 until 16) {
            out[i] = s[i].toByte()
        }
    }

    private fun readLongBE(b: ByteArray, offset: Int): Long =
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
    private fun gf128Mul(xHi: Long, xLo: Long, yHi: Long, yLo: Long): Pair<Long, Long> {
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
        return zHi to zLo
    }

    private fun ghash(hHi: Long, hLo: Long, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        var yHi = 0L
        var yLo = 0L
        val block = ByteArray(16)

        fun absorb(data: ByteArray) {
            var offset = 0
            while (offset < data.size) {
                val n = minOf(16, data.size - offset)
                block.fill(0)
                data.copyInto(block, 0, offset, offset + n)
                val bHi = readLongBE(block, 0)
                val bLo = readLongBE(block, 8)
                val (nHi, nLo) = gf128Mul(yHi xor bHi, yLo xor bLo, hHi, hLo)
                yHi = nHi
                yLo = nLo
                offset += 16
            }
        }

        absorb(aad)
        absorb(ciphertext)

        // Final length block: [bitlen(A) || bitlen(C)] as 64-bit big-endian integers
        val aBits = aad.size.toLong() * 8L
        val cBits = ciphertext.size.toLong() * 8L
        val (fHi, fLo) = gf128Mul(yHi xor aBits, yLo xor cBits, hHi, hLo)
        val out = ByteArray(16)
        writeLongBE(fHi, out, 0)
        writeLongBE(fLo, out, 8)
        return out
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

    private fun gcmCtr(roundKeys: IntArray, j0: ByteArray, input: ByteArray): ByteArray {
        val cb = j0.copyOf()
        val ks = ByteArray(16)
        val out = ByteArray(input.size)
        var offset = 0
        while (offset < input.size) {
            gcmInc32(cb)
            aes256EncryptBlock(roundKeys, cb, ks)
            val n = minOf(16, input.size - offset)
            for (i in 0 until n) {
                out[offset + i] = (input[offset + i].toInt() xor ks[i].toInt()).toByte()
            }
            offset += n
        }
        return out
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
        aes256EncryptBlock(roundKeys, ByteArray(16), hBlock)
        val hHi = readLongBE(hBlock, 0)
        val hLo = readLongBE(hBlock, 8)

        val j0 = ByteArray(16)
        iv12.copyInto(j0, 0)
        j0[15] = 1

        val ciphertext = gcmCtr(roundKeys, j0, plaintext)
        val s = ghash(hHi, hLo, aad, ciphertext)
        val tagMask = ByteArray(16)
        aes256EncryptBlock(roundKeys, j0, tagMask)

        val out = ByteArray(ciphertext.size + 16)
        ciphertext.copyInto(out, 0)
        for (i in 0 until 16) {
            out[ciphertext.size + i] = (s[i].toInt() xor tagMask[i].toInt()).toByte()
        }
        return out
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
        require(ciphertextAndTag.size >= 16) { "AES-256-GCM ciphertext too short (missing 16-byte tag)" }

        val ctLen = ciphertextAndTag.size - 16
        val ciphertext = ciphertextAndTag.copyOfRange(0, ctLen)
        val providedTag = ciphertextAndTag.copyOfRange(ctLen, ciphertextAndTag.size)

        val roundKeys = aes256ExpandKey(key32)
        val hBlock = ByteArray(16)
        aes256EncryptBlock(roundKeys, ByteArray(16), hBlock)
        val hHi = readLongBE(hBlock, 0)
        val hLo = readLongBE(hBlock, 8)

        val j0 = ByteArray(16)
        iv12.copyInto(j0, 0)
        j0[15] = 1

        val s = ghash(hHi, hLo, aad, ciphertext)
        val tagMask = ByteArray(16)
        aes256EncryptBlock(roundKeys, j0, tagMask)
        val expectedTag = ByteArray(16) { i -> (s[i].toInt() xor tagMask[i].toInt()).toByte() }

        require(constantTimeEquals(providedTag, expectedTag)) { "AES-256-GCM ciphertext authentication failed" }
        return gcmCtr(roundKeys, j0, ciphertext)
    }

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
 * Provides both:
 * - [AES_256_PBE_GCM]: PBKDF2-HMAC-SHA256 + NIST SP 800-38D AES-256-GCM AEAD
 * - [CHACHA20_HMAC_SHA256]: PBKDF2-HMAC-SHA256 + domain-separated ChaCha20 + Encrypt-then-MAC HMAC-SHA256
 *
 * Every ciphertext uses OS/runtime CSPRNG nonces (`secureRandomBytes`) and is portable across
 * JVM, Native, JS, WasmJS, and WasmWasi with zero external dependencies.
 */
@OptIn(InternalApi::class)
object Algorithms {
    private const val VERSION_CHACHA20_HMAC: Byte = 0x01
    private const val VERSION_AES_256_GCM: Byte = 0x02
    private const val HEADER_SIZE = 1
    private const val NONCE_SIZE = 12
    private const val HMAC_TAG_SIZE = 32
    private const val GCM_TAG_SIZE = 16

    /** Default PBKDF2-HMAC-SHA256 iteration count for password-based encryption key derivation. */
    const val DEFAULT_PBE_ITERATIONS = 100_000

    /**
     * Creates an authenticated [Encryptor] using PBKDF2-HMAC-SHA256 (32-byte master key +
     * domain-separated `enc`/`mac` subkeys) + ChaCha20 + Encrypt-then-MAC HMAC-SHA256.
     *
     * Packet layout: `[version=0x01 (1B) || nonce (12B) || ciphertext (N) || hmacSha256Tag (32B)]`.
     */
    fun CHACHA20_HMAC_SHA256(
        password: CharSequence,
        salt: CharSequence,
        iterations: Int = DEFAULT_PBE_ITERATIONS
    ): Encryptor {
        require(iterations >= 1) { "Key derivation iterations must be >= 1, got $iterations" }
        val passwordBytes = password.toString().encodeToByteArray()
        val masterKey = try {
            KmpCrypto.pbkdf2HmacSha256(
                password = passwordBytes,
                salt = salt.toString().encodeToByteArray(),
                iterations = iterations,
                keyLenBytes = 32
            )
        } finally {
            passwordBytes.fill(0)
        }
        val encKey = KmpCrypto.hmacSha256(masterKey, "exposed-crypt-chacha20-enc-v1".encodeToByteArray())
        val macKey = KmpCrypto.hmacSha256(masterKey, "exposed-crypt-chacha20-mac-v1".encodeToByteArray())
        masterKey.fill(0)

        fun encryptRaw(plain: ByteArray): ByteArray {
            val nonce = secureRandomBytes(NONCE_SIZE)
            val ciphertext = KmpCrypto.chacha20Xor(encKey, nonce, 1, plain)
            val macInput = ByteArray(HEADER_SIZE + NONCE_SIZE + ciphertext.size).also {
                it[0] = VERSION_CHACHA20_HMAC
                nonce.copyInto(it, HEADER_SIZE)
                ciphertext.copyInto(it, HEADER_SIZE + NONCE_SIZE)
            }
            val tag = KmpCrypto.hmacSha256(macKey, macInput)
            return ByteArray(macInput.size + HMAC_TAG_SIZE).also {
                macInput.copyInto(it, 0)
                tag.copyInto(it, macInput.size)
            }
        }

        fun decryptRaw(packet: ByteArray): ByteArray {
            require(packet.size >= HEADER_SIZE + NONCE_SIZE + HMAC_TAG_SIZE) { "Ciphertext too short" }
            require(packet[0] == VERSION_CHACHA20_HMAC) {
                "Unsupported ChaCha20-HMAC ciphertext version: 0x${(packet[0].toInt() and 0xFF).toString(16)}"
            }
            val macInput = packet.copyOfRange(0, packet.size - HMAC_TAG_SIZE)
            val tag = packet.copyOfRange(packet.size - HMAC_TAG_SIZE, packet.size)
            val expectedTag = KmpCrypto.hmacSha256(macKey, macInput)
            require(KmpCrypto.constantTimeEquals(tag, expectedTag)) { "Ciphertext authentication failed" }
            val nonce = macInput.copyOfRange(HEADER_SIZE, HEADER_SIZE + NONCE_SIZE)
            val ciphertext = macInput.copyOfRange(HEADER_SIZE + NONCE_SIZE, macInput.size)
            return KmpCrypto.chacha20Xor(encKey, nonce, 1, ciphertext)
        }

        return Encryptor(
            encryptFn = { plain -> KmpCrypto.toHex(encryptRaw(plain.encodeToByteArray())) },
            decryptFn = { hex -> decryptRaw(KmpCrypto.fromHex(hex)).decodeToString() },
            maxColLengthFn = { inputByteSize -> (HEADER_SIZE + NONCE_SIZE + inputByteSize + HMAC_TAG_SIZE) * 2 },
            encryptBytesFn = ::encryptRaw,
            decryptBytesFn = ::decryptRaw,
            maxByteLengthFn = { inputByteSize -> HEADER_SIZE + NONCE_SIZE + inputByteSize + HMAC_TAG_SIZE }
        )
    }

    /**
     * Creates an authenticated [Encryptor] using PBKDF2-HMAC-SHA256 + NIST SP 800-38D **AES-256-GCM**.
     *
     * Packet layout: `[version=0x02 (1B, authenticated as AAD) || iv (12B) || ciphertext (N) || gcmTag (16B)]`.
     */
    fun AES_256_PBE_GCM(
        password: CharSequence,
        salt: CharSequence,
        iterations: Int = DEFAULT_PBE_ITERATIONS
    ): Encryptor {
        require(iterations >= 1) { "Key derivation iterations must be >= 1, got $iterations" }
        val passwordBytes = password.toString().encodeToByteArray()
        val key = try {
            KmpCrypto.pbkdf2HmacSha256(
                password = passwordBytes,
                salt = salt.toString().encodeToByteArray(),
                iterations = iterations,
                keyLenBytes = 32
            )
        } finally {
            passwordBytes.fill(0)
        }
        val aad = byteArrayOf(VERSION_AES_256_GCM)

        fun encryptRaw(plain: ByteArray): ByteArray {
            val iv = secureRandomBytes(NONCE_SIZE)
            val ctAndTag = KmpCrypto.aes256GcmEncrypt(key, iv, plain, aad)
            return ByteArray(HEADER_SIZE + NONCE_SIZE + ctAndTag.size).also {
                it[0] = VERSION_AES_256_GCM
                iv.copyInto(it, HEADER_SIZE)
                ctAndTag.copyInto(it, HEADER_SIZE + NONCE_SIZE)
            }
        }

        fun decryptRaw(packet: ByteArray): ByteArray {
            require(packet.size >= HEADER_SIZE + NONCE_SIZE + GCM_TAG_SIZE) { "Ciphertext too short" }
            require(packet[0] == VERSION_AES_256_GCM) {
                "Unsupported AES-256-GCM ciphertext version: 0x${(packet[0].toInt() and 0xFF).toString(16)}"
            }
            val iv = packet.copyOfRange(HEADER_SIZE, HEADER_SIZE + NONCE_SIZE)
            val ctAndTag = packet.copyOfRange(HEADER_SIZE + NONCE_SIZE, packet.size)
            return KmpCrypto.aes256GcmDecrypt(key, iv, ctAndTag, aad)
        }

        return Encryptor(
            encryptFn = { plain -> KmpCrypto.toHex(encryptRaw(plain.encodeToByteArray())) },
            decryptFn = { hex -> decryptRaw(KmpCrypto.fromHex(hex)).decodeToString() },
            maxColLengthFn = { inputByteSize -> (HEADER_SIZE + NONCE_SIZE + inputByteSize + GCM_TAG_SIZE) * 2 },
            encryptBytesFn = ::encryptRaw,
            decryptBytesFn = ::decryptRaw,
            maxByteLengthFn = { inputByteSize -> HEADER_SIZE + NONCE_SIZE + inputByteSize + GCM_TAG_SIZE }
        )
    }
}

/**
 * Pure Kotlin Multiplatform PBKDF2-HMAC-SHA256 password [Hasher] with per-hash OS/runtime CSPRNG salts,
 * strict stored-hash validation, and constant-time verification.
 */
@OptIn(ExperimentalEncodingApi::class, InternalApi::class)
class Pbkdf2Hasher(
    private val iterations: Int = DEFAULT_ITERATIONS,
    private val saltBytes: Int = 16,
    private val hashBytes: Int = 32
) : Hasher {
    init {
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) {
            "PBKDF2 iterations must be in $MIN_ITERATIONS..$MAX_ITERATIONS, got $iterations"
        }
        require(saltBytes >= MIN_SALT_BYTES) {
            "PBKDF2 saltBytes must be >= $MIN_SALT_BYTES, got $saltBytes"
        }
        require(hashBytes >= MIN_HASH_BYTES) {
            "PBKDF2 hashBytes must be >= $MIN_HASH_BYTES, got $hashBytes"
        }
    }

    override fun hash(plainText: String): Hashed {
        val salt = secureRandomBytes(saltBytes)
        val pwBytes = plainText.encodeToByteArray()
        val derived = try {
            KmpCrypto.pbkdf2HmacSha256(pwBytes, salt, iterations, hashBytes)
        } finally {
            pwBytes.fill(0)
        }
        val encoded = "pbkdf2_sha256\$$iterations\$${Base64.encode(salt)}\$${Base64.encode(derived)}"
        return Hashed(this, encoded)
    }

    override fun matches(plainText: String, encodedValue: String): Boolean {
        val parts = encodedValue.split('$')
        if (parts.size != 4 || parts[0] != "pbkdf2_sha256") return false
        val iter = parts[1].toIntOrNull() ?: return false
        if (iter !in MIN_ITERATIONS..MAX_ITERATIONS) return false
        val salt = runCatching { Base64.decode(parts[2]) }.getOrNull() ?: return false
        if (salt.size < MIN_SALT_BYTES) return false
        val expected = runCatching { Base64.decode(parts[3]) }.getOrNull() ?: return false
        if (expected.size < MIN_HASH_BYTES) return false
        val pwBytes = plainText.encodeToByteArray()
        val actual = try {
            KmpCrypto.pbkdf2HmacSha256(pwBytes, salt, iter, expected.size)
        } finally {
            pwBytes.fill(0)
        }
        return KmpCrypto.constantTimeEquals(actual, expected)
    }

    companion object {
        const val MIN_ITERATIONS = 10_000
        const val MAX_ITERATIONS = 2_000_000
        const val DEFAULT_ITERATIONS = 100_000
        const val MIN_SALT_BYTES = 8
        const val MIN_HASH_BYTES = 16
    }
}
