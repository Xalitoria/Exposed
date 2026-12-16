package org.jetbrains.exposed.v1.crypt

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Base cipher class responsible for the encryption and decryption of text and raw binary data.
 *
 * @sample org.jetbrains.exposed.v1.crypt.Algorithms.AES_256_PBE_GCM
 */
@OptIn(ExperimentalEncodingApi::class)
class Encryptor(
    /** Encrypt a plaintext string to ciphertext. */
    val encryptFn: (String) -> String,
    /** Decrypt ciphertext to a plaintext string. */
    val decryptFn: (String) -> String,
    /** Convert the expected input byte length into the maximum encoded character length to be stored. */
    val maxColLengthFn: (Int) -> Int,
    /** Encrypt arbitrary raw plaintext bytes directly to raw ciphertext bytes without lossy UTF-8 conversion. */
    val encryptBytesFn: (ByteArray) -> ByteArray = { plain ->
        encryptFn(Base64.encode(plain)).encodeToByteArray()
    },
    /** Decrypt raw ciphertext bytes back to the original raw plaintext bytes. */
    val decryptBytesFn: (ByteArray) -> ByteArray = { cipher ->
        Base64.decode(decryptFn(cipher.decodeToString()))
    },
    /** Convert the expected input byte length into the maximum raw ciphertext byte length to be stored. */
    val maxByteLengthFn: (Int) -> Int = { inputByteSize ->
        require(inputByteSize >= 0) { "inputByteSize must be >= 0, got $inputByteSize" }
        val base64Len = ((inputByteSize.toLong() + 2L) / 3L) * 4L
        require(base64Len <= Int.MAX_VALUE) { "Encoded byte length overflows Int for inputByteSize=$inputByteSize" }
        maxColLengthFn(base64Len.toInt())
    }
) {
    /** Returns an encrypted string using [encryptFn]. */
    fun encrypt(str: String): String = encryptFn(str)

    /** Returns a decrypted string using [decryptFn]. */
    fun decrypt(str: String): String = decryptFn(str)

    /** Returns encrypted raw bytes using [encryptBytesFn]. */
    fun encryptBytes(bytes: ByteArray): ByteArray = encryptBytesFn(bytes)

    /** Returns decrypted raw bytes using [decryptBytesFn]. */
    fun decryptBytes(bytes: ByteArray): ByteArray = decryptBytesFn(bytes)

    /**
     * Returns the maximum character column length needed to store an encrypted string value,
     * using the specified [inputByteSize], determined by [maxColLengthFn].
     */
    fun maxColLength(inputByteSize: Int): Int = maxColLengthFn(inputByteSize)

    /**
     * Returns the maximum binary column length in bytes needed to store an encrypted binary value,
     * using the specified [inputByteSize], determined by [maxByteLengthFn].
     */
    fun maxByteLength(inputByteSize: Int): Int = maxByteLengthFn(inputByteSize)
}
