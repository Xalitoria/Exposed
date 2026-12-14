package org.jetbrains.exposed.v1.core.statements.api

import org.jetbrains.exposed.v1.core.*

/** Represents a precompiled SQL statement. */
interface PreparedStatementApi {
    /**
     * Sets the value for each column or expression in [args] into the appropriate statement parameter and
     * returns the next 1-based parameter index (`count + 1`).
     */
    fun fillParameters(args: Iterable<Pair<IColumnType<*>, Any?>>): Int {
        var index = 0
        for ((c, v) in args) {
            index++
            @Suppress("UNCHECKED_CAST")
            c.setParameter(this, index, (c as IColumnType<Any>).valueToDB(v))
        }

        return index + 1
    }

    /**
     * Sets the statement parameter at the [index] position to the provided non-null [value],
     * with a type determined by its associated [columnType].
     */
    fun set(index: Int, value: Any, columnType: IColumnType<*>)

    /** Sets the statement parameter at the [index] position to SQL NULL, if allowed with the specified [columnType]. */
    fun setNull(index: Int, columnType: IColumnType<*>)

    /**
     * Sets the statement parameter at the [index] position to the provided binary [bytes],
     * either directly as a BLOB if [setAsBlobObject] is `true` or as binary data determined by the driver.
     */
    fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean)

    /**
     * Sets the statement parameter at the [index] position to the provided [array],
     * with a type determined by its associated array column [type].
     */
    fun setArray(index: Int, type: ArrayColumnType<*, *>, array: Array<*>)
}
