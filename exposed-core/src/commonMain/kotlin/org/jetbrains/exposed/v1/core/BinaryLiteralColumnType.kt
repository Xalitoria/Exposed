package org.jetbrains.exposed.v1.core

import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialect

internal class BinaryLiteralColumnType : BasicBinaryColumnType() {
    override fun nonNullValueToString(value: ByteArray): String {
        val literal = value.toDialectHexLiteral()
        return if (currentDialect is PostgreSQLDialect) "$literal::bytea" else literal
    }

    override fun clone(): IColumnType<ByteArray> = BinaryLiteralColumnType().also { it.nullable = nullable }
}
