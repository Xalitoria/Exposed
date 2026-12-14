package org.jetbrains.exposed.v1.core.statements.api

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.internal.platform.toLowerHexString

/**
 * Pure Kotlin Multiplatform wrapper for binary data to be stored in BLOB columns.
 */
class ExposedBlob(val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExposedBlob) return false
        return bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = bytes.contentHashCode()

    /** Returns the lowercase hex-encoded string of the contained bytes. */
    @OptIn(InternalApi::class)
    fun hexString(): String = bytes.toLowerHexString()
}
