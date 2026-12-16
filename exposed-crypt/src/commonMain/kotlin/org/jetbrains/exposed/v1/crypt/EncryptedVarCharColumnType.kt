package org.jetbrains.exposed.v1.crypt

import org.jetbrains.exposed.v1.core.ColumnTransformer
import org.jetbrains.exposed.v1.core.ColumnWithTransform
import org.jetbrains.exposed.v1.core.VarCharColumnType

/**
 * Character column for storing encrypted strings, using the provided [encryptor],
 * with the specified maximum [colLength].
 *
 * @sample org.jetbrains.exposed.v1.crypt.encryptedVarchar
 */
class EncryptedVarCharColumnType(
    private val encryptor: Encryptor,
    private val colLength: Int
) : ColumnWithTransform<String, String>(VarCharColumnType(colLength), StringEncryptionTransformer(encryptor)) {
    init {
        val minLength = encryptor.maxColLength(0)
        require(colLength >= minLength) {
            "Encrypted varchar column length ($colLength) must be at least $minLength to hold encryption overhead"
        }
    }

    override fun parameterMarker(value: String?): String = delegate.parameterMarker(null)

    override fun validateValueBeforeUpdate(value: String?) {
        if (value != null) {
            val expectedLength = encryptor.maxColLength(KmpCrypto.utf8ByteLength(value))
            require(expectedLength <= colLength) {
                "Value can't be stored to database column because encrypted length exceeds limit ($expectedLength > $colLength)"
            }
        }
    }

    override fun clone(): EncryptedVarCharColumnType = EncryptedVarCharColumnType(encryptor, colLength).also {
        it.nullable = this.nullable
    }
}

class StringEncryptionTransformer(private val encryptor: Encryptor) : ColumnTransformer<String, String> {
    override fun unwrap(value: String): String = encryptor.encrypt(value)

    override fun wrap(value: String): String = encryptor.decrypt(value)

    override fun equals(other: Any?): Boolean =
        this === other || (other is StringEncryptionTransformer && encryptor == other.encryptor)

    override fun hashCode(): Int = encryptor.hashCode()
}
