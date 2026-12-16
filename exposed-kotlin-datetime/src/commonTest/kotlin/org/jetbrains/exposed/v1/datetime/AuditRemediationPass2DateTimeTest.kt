package org.jetbrains.exposed.v1.datetime

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.UtcOffset
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.vendors.SQLServerDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class AuditRemediationPass2DateTimeTest {

    object Events : Table("p2_dt_events") {
        val d = date("d")
        val dt = datetime("dt")
    }

    @Test
    fun testMutatingColumnTypeDoesNotCorruptSharedInstances() {
        val d1 = Date(Events.d)
        d1.columnType.nullable = true
        assertFalse(KotlinLocalDateColumnType.INSTANCE.nullable)
        assertFalse(Date(Events.dt).columnType.nullable)

        val t1 = Time(Events.dt)
        t1.columnType.nullable = true
        assertFalse(KotlinLocalTimeColumnType.INSTANCE.nullable)
        assertFalse(Time(Events.dt).columnType.nullable)

        CurrentDate.columnType.nullable = true
        assertFalse(KotlinLocalDateColumnType.INSTANCE.nullable)
        assertFalse(CurrentDate.columnType.nullable)

        CurrentDateTime.columnType.nullable = true
        assertFalse(KotlinLocalDateTimeColumnType.INSTANCE.nullable)
        assertFalse(CurrentDateTime.columnType.nullable)

        CurrentTimestamp.columnType.nullable = true
        assertFalse(KotlinInstantColumnType.INSTANCE.nullable)
        assertFalse(CurrentTimestamp.columnType.nullable)

        CurrentTimestampWithTimeZone.columnType.nullable = true
        assertFalse(KotlinOffsetDateTimeColumnType.INSTANCE.nullable)
        assertFalse(CurrentTimestampWithTimeZone.columnType.nullable)

        val dp = assertIs<ExpressionWithColumnType<*>>(dateParam(LocalDate(2026, 1, 1)))
        dp.columnType.nullable = true
        assertFalse(KotlinLocalDateColumnType.INSTANCE.nullable)

        val tp = assertIs<ExpressionWithColumnType<*>>(timeParam(LocalTime(12, 0)))
        tp.columnType.nullable = true
        assertFalse(KotlinLocalTimeColumnType.INSTANCE.nullable)

        val dtp = assertIs<ExpressionWithColumnType<*>>(dateTimeParam(LocalDateTime(2026, 1, 1, 12, 0)))
        dtp.columnType.nullable = true
        assertFalse(KotlinLocalDateTimeColumnType.INSTANCE.nullable)

        val ip = assertIs<ExpressionWithColumnType<*>>(timestampParam(Instant.fromEpochSeconds(0)))
        ip.columnType.nullable = true
        assertFalse(KotlinInstantColumnType.INSTANCE.nullable)

        val op = assertIs<ExpressionWithColumnType<*>>(
            timestampWithTimeZoneParam(OffsetDateTime.of(LocalDateTime(2026, 1, 1, 0, 0), UtcOffset.ZERO))
        )
        op.columnType.nullable = true
        assertFalse(KotlinOffsetDateTimeColumnType.INSTANCE.nullable)

        val durp = assertIs<ExpressionWithColumnType<*>>(durationParam(5.seconds))
        durp.columnType.nullable = true
        assertFalse(KotlinDurationColumnType.INSTANCE.nullable)

        dateLiteral(LocalDate(2026, 1, 1)).columnType.nullable = true
        assertFalse(KotlinLocalDateColumnType.INSTANCE.nullable)
        timeLiteral(LocalTime(12, 0)).columnType.nullable = true
        assertFalse(KotlinLocalTimeColumnType.INSTANCE.nullable)
        dateTimeLiteral(LocalDateTime(2026, 1, 1, 12, 0)).columnType.nullable = true
        assertFalse(KotlinLocalDateTimeColumnType.INSTANCE.nullable)
        timestampLiteral(Instant.fromEpochSeconds(0)).columnType.nullable = true
        assertFalse(KotlinInstantColumnType.INSTANCE.nullable)
        timestampWithTimeZoneLiteral(
            OffsetDateTime.of(LocalDateTime(2026, 1, 1, 0, 0), UtcOffset.ZERO)
        ).columnType.nullable = true
        assertFalse(KotlinOffsetDateTimeColumnType.INSTANCE.nullable)
        durationLiteral(5.seconds).columnType.nullable = true
        assertFalse(KotlinDurationColumnType.INSTANCE.nullable)
    }

    @OptIn(InternalApi::class)
    @Test
    fun testCurrentDateOnSqlServerCastsToDate() {
        withDialect(SQLServerDialect()) {
            val qb = QueryBuilder(false)
            CurrentDate.toQueryBuilder(qb)
            assertEquals("CAST(GETDATE() AS DATE)", qb.toString())
        }
    }

    @Test
    fun testYearReturnsInternalClassAndValueFromDbIdentity() {
        val yearExpr = Year(Events.d)
        assertEquals("YearInternal", yearExpr::class.simpleName)

        val dt = LocalDateTime(2026, 3, 1, 8, 15, 0)
        assertEquals(dt, KotlinLocalDateTimeColumnType().valueFromDB(dt))
        val t = LocalTime(8, 15, 0)
        assertEquals(t, KotlinLocalTimeColumnType().valueFromDB(t))
    }
}
