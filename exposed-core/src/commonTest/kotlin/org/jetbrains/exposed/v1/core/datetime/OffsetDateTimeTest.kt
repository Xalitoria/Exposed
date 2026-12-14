package org.jetbrains.exposed.v1.core.datetime

import kotlinx.datetime.UtcOffset
import kotlin.test.Test
import kotlin.test.assertEquals

class OffsetDateTimeTest {
    @Test
    fun testParseAndFormat() {
        val utc = OffsetDateTime.parse("2026-05-10T14:30:15Z")
        assertEquals(2026, utc.year)
        assertEquals(5, utc.monthNumber)
        assertEquals(10, utc.dayOfMonth)
        assertEquals(14, utc.hour)
        assertEquals(30, utc.minute)
        assertEquals(15, utc.second)
        assertEquals(UtcOffset.ZERO, utc.offset)
        assertEquals("2026-05-10T14:30:15Z", utc.toIsoString())

        val withPlus2 = OffsetDateTime.parse("2026-05-10 16:30:15+02:00")
        assertEquals(utc.toInstant(), withPlus2.toInstant())
        assertEquals(utc, withPlus2.withOffsetSameInstant(UtcOffset.ZERO))

        val shortOffset = OffsetDateTime.parse("2026-05-10 16:30:15+02")
        assertEquals(withPlus2, shortOffset)
    }
}
