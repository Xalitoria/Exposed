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
    override fun clone(): EncryptedVarCharColumnType = EncryptedVarCharColumnType(encryptor, colLength).also {
        it.nullable = this.nullable
    }
}

class StringEncryptionTransformer(private val encryptor: Encryptor) : ColumnTransformer<String, String> {
    override fun unwrap(value: String): String = encryptor.encrypt(value)

    override fun wrap(value: String): String = encryptor.decrypt(value)
}
