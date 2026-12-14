package org.jetbrains.exposed.v1.crypt

import org.jetbrains.exposed.v1.core.BinaryColumnType
import org.jetbrains.exposed.v1.core.ColumnTransformer
import org.jetbrains.exposed.v1.core.ColumnWithTransform

/**
 * Binary column for storing encrypted raw byte arrays of a specific [length], using the provided [encryptor].
 *
 * @sample org.jetbrains.exposed.v1.crypt.encryptedBinary
 */
class EncryptedBinaryColumnType(
    private val encryptor: Encryptor,
    private val length: Int
) : ColumnWithTransform<ByteArray, ByteArray>(BinaryColumnType(length), ByteArrayEncryptionTransformer(encryptor)) {
    override fun clone(): EncryptedBinaryColumnType = EncryptedBinaryColumnType(encryptor, length).also {
        it.nullable = this.nullable
    }
}

class ByteArrayEncryptionTransformer(private val encryptor: Encryptor) : ColumnTransformer<ByteArray, ByteArray> {
    override fun unwrap(value: ByteArray): ByteArray = encryptor.encryptBytes(value)

    override fun wrap(value: ByteArray): ByteArray = encryptor.decryptBytes(value)
}
