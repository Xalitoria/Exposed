package org.jetbrains.exposed.v1.datetime

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.UtcOffset
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import kotlin.test.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class AuditRemediationDateTimeTest {

    object Schedule : IntIdTable("audit_schedule") {
        val dt = datetime("dt")
        val optDt = datetime("opt_dt").nullable()
        val at = time("at")
        val instant = timestamp("inst")
        val dur = duration("dur")
    }

    @Test
    fun testSqliteTimeFunctionNullableFunctionsAndDurationEdgeCases() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            val sampleDt = LocalDateTime(2025, 1, 15, 10, 30, 45)
            val sampleTime = LocalTime(14, 22, 59)
            val sampleInstant = Instant.parse("2025-01-15T10:30:45Z")

            suspendTransaction(db) {
                SchemaUtils.create(Schedule)
                Schedule.insert {
                    it[dt] = sampleDt
                    it[optDt] = null
                    it[at] = sampleTime
                    it[instant] = sampleInstant
                    it[dur] = -Duration.INFINITE
                }
                Schedule.insert {
                    it[dt] = sampleDt
                    it[optDt] = sampleDt
                    it[at] = sampleTime
                    it[instant] = sampleInstant
                    it[dur] = (-45).seconds
                }
            }

            suspendTransaction(db) {
                val timeExpr = Schedule.dt.time()
                val optYearExpr = Schedule.optDt.year()
                val hourExpr = Schedule.at.hour()
                val minExpr = Schedule.at.minute()
                val secExpr = Schedule.at.second()

                val rows = Schedule.select(
                    timeExpr,
                    optYearExpr,
                    hourExpr,
                    minExpr,
                    secExpr,
                    Schedule.instant,
                    Schedule.dur
                ).toList()

                assertEquals(2, rows.size)
                // C26: SQLiteFunctionProvider.time() returns exact LocalTime (not garbage "-01-15 ")
                assertEquals(LocalTime(10, 30, 45), rows[0][timeExpr])
                // Nullable DateTime function returns null cleanly when column is NULL
                assertNull(rows[0][optYearExpr])
                assertEquals(2025, rows[1][optYearExpr])
                // LocalTime hour/minute/second overloads
                assertEquals(14, rows[0][hourExpr])
                assertEquals(22, rows[0][minExpr])
                assertEquals(59, rows[0][secExpr])
                // C25: Instant standardized in UTC
                assertEquals(sampleInstant, rows[0][Schedule.instant])
                // H32: -Duration.INFINITE and negative durations round-trip accurately
                assertEquals(-Duration.INFINITE, rows[0][Schedule.dur])
                assertEquals((-45).seconds, rows[1][Schedule.dur])
            }
        } finally {
            db.close()
        }
    }

    @OptIn(InternalApi::class)
    @Test
    fun testPostgresCurrentDateTimeAndOffsetDefaultUtcConversion() {
        withDialect(PostgreSQLDialect()) {
            val qb = QueryBuilder(false)
            CurrentDateTime.toQueryBuilder(qb)
            assertEquals("LOCALTIMESTAMP", qb.toString())

            // H32: Non-UTC OffsetDateTime default converts to UTC before appending '+00'
            val odt = OffsetDateTime.of(LocalDateTime(2026, 6, 15, 14, 0, 0), UtcOffset(hours = 2))
            val defaultSql = KotlinOffsetDateTimeColumnType.INSTANCE.nonNullValueAsDefaultString(odt)
            assertTrue(defaultSql.contains("12:00:00"), "Expected UTC-converted time 12:00:00 in '$defaultSql'")
        }
    }
}
