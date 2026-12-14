package org.jetbrains.exposed.v1.driver.spi

/**
 * Standard SQL transaction isolation levels for pure Kotlin Multiplatform drivers.
 */
enum class IsolationLevel(val code: Int, val sqlName: String) {
    NONE(0, "NONE"),
    READ_UNCOMMITTED(1, "READ UNCOMMITTED"),
    READ_COMMITTED(2, "READ COMMITTED"),
    REPEATABLE_READ(4, "REPEATABLE READ"),
    SERIALIZABLE(8, "SERIALIZABLE");

    companion object {
        fun fromCode(code: Int): IsolationLevel = entries.firstOrNull { it.code == code } ?: READ_COMMITTED
    }
}
