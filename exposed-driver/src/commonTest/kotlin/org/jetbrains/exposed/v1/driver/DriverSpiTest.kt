package org.jetbrains.exposed.v1.driver

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.vendors.ColumnMetadata
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.driver.spi.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DriverSpiTest {
    private class RecordingDriver : SqlDriver {
        val log = mutableListOf<String>()
        var openCount = 0

        override val url = "mock://memory"
        override val vendor = "sqlite"
        override val dialect: DatabaseDialect = SQLiteDialect()
        override val version: Version = Version.from("3.54.0")
        override val fullVersion: String = "3.54.0"
        override val identifierManager: IdentifierManagerApi = DefaultIdentifierManager.sqlite()

        override suspend fun openConnection(): SqlConnection {
            openCount++
            return RecordingConnection(log)
        }

        override suspend fun close() {
            log.add("DRIVER_CLOSE")
        }
    }

    private class RecordingConnection(val log: MutableList<String>) : SqlConnection {
        override var isClosed: Boolean = false
        override suspend fun prepareStatement(sql: String, returnKeys: Boolean): SqlPreparedStatement {
            log.add("PREPARE:$sql")
            return object : SqlPreparedStatement {
                override fun set(index: Int, value: Any, columnType: org.jetbrains.exposed.v1.core.IColumnType<*>) {}
                override fun setNull(index: Int, columnType: org.jetbrains.exposed.v1.core.IColumnType<*>) {}
                override fun setBlob(index: Int, bytes: ByteArray, setAsBlobObject: Boolean) {}
                override fun setArray(index: Int, type: org.jetbrains.exposed.v1.core.ArrayColumnType<*, *>, array: Array<*>) {}
                override suspend fun executeQuery(): SqlResult = ListSqlResult.EMPTY
                override suspend fun executeUpdate(): Int = 1
                override suspend fun addBatch() {}
                override suspend fun executeBatch(): IntArray = intArrayOf(1)
                override suspend fun generatedKeys(): SqlResult? = ListSqlResult(
                    listOf(ListSqlRow(listOf("id"), listOf(1)))
                )
                override suspend fun close() {}
            }
        }

        override suspend fun execute(sql: String): Int {
            log.add("EXEC:$sql")
            return 0
        }

        override suspend fun beginTransaction(isolation: IsolationLevel, readOnly: Boolean) {
            log.add("BEGIN:${isolation.name}:$readOnly")
        }

        override suspend fun commit() {
            log.add("COMMIT")
        }

        override suspend fun rollback() {
            log.add("ROLLBACK")
        }

        override suspend fun setSavepoint(name: String): DriverSavepoint {
            log.add("SAVEPOINT:$name")
            return DriverSavepoint(name)
        }

        override suspend fun rollbackToSavepoint(savepoint: DriverSavepoint) {
            log.add("ROLLBACK_SP:${savepoint.name}")
        }

        override suspend fun releaseSavepoint(savepoint: DriverSavepoint) {
            log.add("RELEASE_SP:${savepoint.name}")
        }

        override suspend fun listTables(schema: String?): List<String> = emptyList()
        override suspend fun tableColumns(tableName: String, schema: String?): List<ColumnMetadata> = emptyList()
        override suspend fun close() {
            isClosed = true
            log.add("CONN_CLOSE")
        }
    }

    object DemoTable : IntIdTable("demo") {
        val title = varchar("title", 50)
    }

    @Test
    fun testPooledDriverAndNestedSavepoints() = runTest {
        val raw = RecordingDriver()
        val pooled = PooledSqlDriver(raw, maxConnections = 2)
        val db = KmpDatabase.connect(pooled, DatabaseConfig { useNestedTransactions = true })

        suspendTransaction(db) {
            SchemaUtils.create(DemoTable)
            assertFailsWith<IllegalStateException> {
                suspendTransaction(db) {
                    DemoTable.insert { it[title] = "will-rollback" }
                    error("boom")
                }
            }
            DemoTable.insert { it[title] = "will-commit" }
        }

        // Second transaction should reuse the pooled connection
        suspendTransaction(db) {
            DemoTable.selectAll().toList()
        }

        db.close()

        assertEquals(1, raw.openCount)
        assertTrue(raw.log.any { it.startsWith("SAVEPOINT:") })
        assertTrue(raw.log.any { it.startsWith("ROLLBACK_SP:") })
        assertTrue(raw.log.contains("COMMIT"))
        assertTrue(raw.log.contains("DRIVER_CLOSE"))
    }

    @Test
    fun testListSqlRowConversions() {
        val row = ListSqlRow(
            columnNames = listOf("flag", "amount", "count"),
            values = listOf(1, "19.95", 42L)
        )
        assertEquals(true, row.getObject(1, Boolean::class))
        assertEquals(BigDecimal("19.95"), row.getObject("amount", BigDecimal::class))
        assertEquals(42, row.getObject("COUNT", Int::class))
    }
}
