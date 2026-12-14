package org.jetbrains.exposed.v1.datetime

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.UtcOffset
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class KotlinDateTimeKmpTest {
    object Events : IntIdTable("events") {
        val day = date("day")
        val at = time("at")
        val localDt = datetime("local_dt")
        val createdAt = timestamp("created_at")
        val zonedAt = timestampWithTimeZone("zoned_at")
        val length = duration("length")
    }

    @Test
    fun testRoundTripAllDateTimeColumnTypes() = runTest {
        val driver = SqliteDriver(":memory:")
        val db = KmpDatabase.connect(driver)
        try {
            val d = LocalDate(2026, 12, 14)
            val t = LocalTime(9, 45, 30)
            val dt = LocalDateTime(2026, 12, 14, 9, 45, 30)
            val inst = Instant.parse("2026-12-14T14:45:30Z")
            val odt = OffsetDateTime.of(dt, UtcOffset(hours = 2))
            val dur = 90.minutes

            suspendTransaction(db) {
                SchemaUtils.create(Events)
                Events.insert {
                    it[day] = d
                    it[at] = t
                    it[localDt] = dt
                    it[createdAt] = inst
                    it[zonedAt] = odt
                    it[length] = dur
                }
            }

            suspendTransaction(db) {
                val row = Events.selectAll().single()
                assertEquals(d, row[Events.day])
                assertEquals(t, row[Events.at])
                assertEquals(dt, row[Events.localDt])
                assertEquals(inst, row[Events.createdAt])
                assertEquals(odt.toInstant(), row[Events.zonedAt].toInstant())
                assertEquals(dur, row[Events.length])
            }
        } finally {
            db.close()
        }
    }
}
