package org.jetbrains.exposed.v1.crypt

import org.jetbrains.exposed.v1.core.BinaryColumnType
import org.jetbrains.exposed.v1.core.ColumnTransformer
import org.jetbrains.exposed.v1.core.ColumnWithTransform

/**
 * Binary column for storing encrypted raw binary data of a specific [length], using the provided [encryptor].
 *
 * @sample org.jetbrains.exposed.v1.crypt.encryptedBinary
 */
class EncryptedBinaryColumnType(
    private val encryptor: Encryptor,
    private val length: Int
) : ColumnWithTransform<ByteArray, ByteArray>(BinaryColumnType(length), ByteArrayEncryptionTransformer(encryptor)) {
    init {
        val minLength = encryptor.maxByteLength(0)
        require(length >= minLength) {
            "Encrypted binary column length ($length) must be at least $minLength to hold encryption overhead"
        }
    }

    override fun parameterMarker(value: ByteArray?): String = delegate.parameterMarker(null)

    override fun validateValueBeforeUpdate(value: ByteArray?) {
        if (value != null) {
            val expectedLength = encryptor.maxByteLength(value.size)
            require(expectedLength <= length) {
                "Value can't be stored to database column because encrypted length exceeds limit ($expectedLength > $length)"
            }
        }
    }

    override fun clone(): EncryptedBinaryColumnType = EncryptedBinaryColumnType(encryptor, length).also {
        it.nullable = this.nullable
    }
}

class ByteArrayEncryptionTransformer(private val encryptor: Encryptor) : ColumnTransformer<ByteArray, ByteArray> {
    override fun unwrap(value: ByteArray): ByteArray = encryptor.encryptBytes(value)

    override fun wrap(value: ByteArray): ByteArray = encryptor.decryptBytes(value)

    override fun equals(other: Any?): Boolean =
        this === other || (other is ByteArrayEncryptionTransformer && encryptor == other.encryptor)

    override fun hashCode(): Int = encryptor.hashCode()
}
