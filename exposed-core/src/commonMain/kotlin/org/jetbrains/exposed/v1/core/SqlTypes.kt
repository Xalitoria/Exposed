package org.jetbrains.exposed.v1.core

/**
 * Standard SQL type integer identifiers (matching JDBC / SQL:2003 type codes) for pure Kotlin Multiplatform usage.
 */
object SqlTypes {
    const val BIT: Int = -7
    const val TINYINT: Int = -6
    const val SMALLINT: Int = 5
    const val INTEGER: Int = 4
    const val BIGINT: Int = -5
    const val FLOAT: Int = 6
    const val REAL: Int = 7
    const val DOUBLE: Int = 8
    const val NUMERIC: Int = 2
    const val DECIMAL: Int = 3
    const val CHAR: Int = 1
    const val VARCHAR: Int = 12
    const val LONGVARCHAR: Int = -1
    const val DATE: Int = 91
    const val TIME: Int = 92
    const val TIMESTAMP: Int = 93
    const val BINARY: Int = -2
    const val VARBINARY: Int = -3
    const val LONGVARBINARY: Int = -4
    const val NULL: Int = 0
    const val OTHER: Int = 1111
    const val BLOB: Int = 2004
    const val CLOB: Int = 2005
    const val BOOLEAN: Int = 16
    const val NCHAR: Int = -15
    const val NVARCHAR: Int = -9
    const val LONGNVARCHAR: Int = -16
    const val NCLOB: Int = 2011
    const val SQLXML: Int = 2009
    const val TIME_WITH_TIMEZONE: Int = 2013
    const val TIMESTAMP_WITH_TIMEZONE: Int = 2014
    const val ARRAY: Int = 2003
}
