package org.jetbrains.exposed.v1.datetime

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.OracleDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import org.jetbrains.exposed.v1.driver.KmpDatabase
import org.jetbrains.exposed.v1.driver.SchemaUtils
import org.jetbrains.exposed.v1.driver.insert
import org.jetbrains.exposed.v1.driver.selectAll
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import org.jetbrains.exposed.v1.driver.suspendTransaction
import kotlin.test.*

class AuditRemediationPass3DateTimeTest {

    object Events : IntIdTable("p3_dt_events") {
        val label = varchar("label", 32)
        val d = date("d")
        val dt = datetime("dt")
    }

    @Test
    fun testSqliteDatePartWhereComparisonsAreNumeric() = runTest {
        // P3-H33: STRFTIME wrapped in CAST(... AS INTEGER) so numeric WHERE comparisons work
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                SchemaUtils.create(Events)
                Events.insert {
                    it[label] = "march"
                    it[d] = LocalDate(2026, 3, 5)
                    it[dt] = LocalDateTime(2026, 3, 5, 7, 8, 9)
                }
                Events.insert {
                    it[label] = "november"
                    it[d] = LocalDate(2025, 11, 20)
                    it[dt] = LocalDateTime(2025, 11, 20, 18, 45, 55)
                }
            }

            suspendTransaction(db) {
                assertEquals(listOf("march"), Events.selectAll().where { Events.dt.year() eq 2026 }.toList().map { it[Events.label] })
                assertEquals(listOf("march"), Events.selectAll().where { Events.dt.month() eq 3 }.toList().map { it[Events.label] })
                assertEquals(listOf("march"), Events.selectAll().where { Events.d.month() eq 3 }.toList().map { it[Events.label] })
                assertEquals(listOf("march"), Events.selectAll().where { Events.dt.day() eq 5 }.toList().map { it[Events.label] })
                assertEquals(listOf("march"), Events.selectAll().where { Events.dt.hour() eq 7 }.toList().map { it[Events.label] })
                assertEquals(listOf("march"), Events.selectAll().where { Events.dt.minute() eq 8 }.toList().map { it[Events.label] })
                assertEquals(listOf("march"), Events.selectAll().where { Events.dt.second() eq 9 }.toList().map { it[Events.label] })

                assertTrue(Events.selectAll().where { Events.dt.month() greater 999999 }.toList().isEmpty())
                assertEquals(listOf("march"), Events.selectAll().where { Events.dt.month() less 10 }.toList().map { it[Events.label] })
                assertEquals(listOf("november"), Events.selectAll().where { Events.dt.month() greater 10 }.toList().map { it[Events.label] })
            }
        } finally {
            db.close()
        }
    }

    @OptIn(InternalApi::class)
    @Test
    fun testPostgresAndOracleSecondTruncatesToInteger() = runTest {
        // P3-M68
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                withThreadLocalTransaction(this) {
                    withDialect(PostgreSQLDialect()) {
                        val qb = QueryBuilder(false)
                        Events.dt.second().toQueryBuilder(qb)
                        val sql = qb.toString()
                        assertTrue(
                            sql.uppercase().contains("CAST(FLOOR(EXTRACT(SECOND FROM ") &&
                                sql.uppercase().endsWith(")) AS INTEGER)"),
                            "Unexpected PostgreSQL Second SQL: $sql"
                        )
                    }
                    withDialect(OracleDialect()) {
                        val qb = QueryBuilder(false)
                        Events.dt.second().toQueryBuilder(qb)
                        val sql = qb.toString()
                        assertTrue(
                            sql.uppercase().contains("CAST(FLOOR(EXTRACT(SECOND FROM ") &&
                                sql.uppercase().endsWith(")) AS INTEGER)"),
                            "Unexpected Oracle Second SQL: $sql"
                        )
                    }
                }
            }
        } finally {
            db.close()
        }
    }

    @OptIn(InternalApi::class)
    @Test
    fun testSqlServerCurrentDateTimeAndCurrentTimestampWithTimeZone() {
        // P3-M69
        withDialect(SQLServerDialect()) {
            val dtQb = QueryBuilder(false)
            CurrentDateTime.toQueryBuilder(dtQb)
            assertEquals("SYSDATETIME()", dtQb.toString())

            val tzQb = QueryBuilder(false)
            CurrentTimestampWithTimeZone.toQueryBuilder(tzQb)
            assertEquals("SYSDATETIMEOFFSET()", tzQb.toString())
        }

        withDialect(PostgreSQLDialect()) {
            val dtQb = QueryBuilder(false)
            CurrentDateTime.toQueryBuilder(dtQb)
            assertEquals("LOCALTIMESTAMP", dtQb.toString())

            val tzQb = QueryBuilder(false)
            CurrentTimestampWithTimeZone.toQueryBuilder(tzQb)
            assertEquals("CURRENT_TIMESTAMP", tzQb.toString())
        }
    }
}
