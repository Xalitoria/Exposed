package org.jetbrains.exposed.v1.core

import kotlinx.datetime.TimeZone
import org.jetbrains.exposed.v1.core.dao.id.CompositeID
import org.jetbrains.exposed.v1.core.dao.id.CompositeIdTable
import org.jetbrains.exposed.v1.core.datetime.OffsetDateTime
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.decimal.BigInteger
import org.jetbrains.exposed.v1.core.decimal.MathContext
import org.jetbrains.exposed.v1.core.decimal.RoundingMode
import org.jetbrains.exposed.v1.core.internal.platform.PlatformLock
import org.jetbrains.exposed.v1.core.internal.platform.secureRandomBytes
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.vendors.H2Dialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.SQLiteDialect
import org.jetbrains.exposed.v1.core.vendors.currentDialectIfAvailable
import org.jetbrains.exposed.v1.core.vendors.withDialect
import kotlin.test.*

@OptIn(InternalApi::class)
class AuditRemediationCoreTest {

    @Test
    fun testPlatformLockIsReentrant() {
        val lock = PlatformLock()
        var depth = 0
        lock.lock()
        try {
            depth++
            lock.lock()
            try {
                depth++
                lock.lock()
                try {
                    depth++
                } finally {
                    lock.unlock()
                }
            } finally {
                lock.unlock()
            }
        } finally {
            lock.unlock()
        }
        assertEquals(3, depth)
    }

    @Test
    fun testSecureRandomBytesProducesUniqueEntropy() {
        val a = secureRandomBytes(32)
        val b = secureRandomBytes(32)
        assertEquals(32, a.size)
        assertEquals(32, b.size)
        assertFalse(a.contentEquals(b))
        assertTrue(a.any { it != 0.toByte() })
        assertEquals(0, secureRandomBytes(0).size)
    }

    @Test
    fun testBigDecimalSingleRoundingUnlimitedAndCarryOverflow() {
        // C20: Must not double-round 1469 / 6000 = 0.2448333... -> 0.24 (not 0.25)
        assertEquals(
            BigDecimal("0.24"),
            BigDecimal("1469").divide(BigDecimal("6000"), MathContext(2, RoundingMode.HALF_UP))
        )

        // C20: MathContext.UNLIMITED exact terminating division
        assertEquals(
            BigDecimal("0.5"),
            BigDecimal("1").divide(BigDecimal("2"), MathContext.UNLIMITED)
        )
        assertEquals(
            BigDecimal("0.25"),
            BigDecimal("1").divide(BigDecimal("4"), MathContext.UNLIMITED)
        )
        assertEquals(
            BigDecimal("0.125"),
            BigDecimal("1").divide(BigDecimal("8"), MathContext.UNLIMITED)
        )
        assertFailsWith<ArithmeticException> {
            BigDecimal("1").divide(BigDecimal("3"), MathContext.UNLIMITED)
        }

        // C20: Carry overflow in round(mc) must preserve requested precision
        val rounded = BigDecimal("99.9").round(MathContext(2, RoundingMode.HALF_UP))
        assertEquals(0, rounded.compareTo(BigDecimal("100")))
        assertEquals(BigInteger.parse("10"), rounded.unscaledValue())

        // H2: BigInteger extends Number & numeric ColumnTypes convert BigInteger/BigDecimal across all targets including JS
        val biNumber: Number = BigInteger.parse("123456789")
        assertEquals(123456789L, biNumber.toLong())
        assertEquals(123456789L, LongColumnType().valueFromDB(BigInteger.parse("123456789")))
        assertEquals(42, IntegerColumnType().valueFromDB(BigDecimal("42")))
        assertEquals(42uL, ULongColumnType().valueFromDB(BigDecimal("42.0")))

        // H7: Malformed strings rejected
        assertFailsWith<NumberFormatException> { BigDecimal(".-5") }
        assertFailsWith<NumberFormatException> { BigDecimal("5.   e0") }
        assertFailsWith<NumberFormatException> { BigDecimal("") }

        // H7: Extreme exponent comparison must be O(1) without OOM
        val huge = BigDecimal("1e100000000")
        val tiny = BigDecimal("1e-100000000")
        assertTrue(huge > tiny)
        assertTrue(tiny < huge)
    }

    @Test
    fun testOffsetDateTimeParsingAndFormatting() {
        // H3: space before offset & lowercase 't'
        val spaceOffset = OffsetDateTime.parse("2025-01-15 10:30:45 +02:00")
        assertEquals(2025, spaceOffset.localDateTime.year)
        assertEquals(7200, spaceOffset.offset.totalSeconds)

        val lowerT = OffsetDateTime.parse("2025-01-15t10:30:45z")
        assertEquals(0, lowerT.offset.totalSeconds)

        // OffsetDateTime.now(TimeZone)
        val nowUtc = OffsetDateTime.now(TimeZone.UTC)
        assertEquals(0, nowUtc.offset.totalSeconds)
    }

    @Test
    fun testColumnTypeCloneReturnsConcreteTypeAndIndependentNullable() {
        val vc = VarCharColumnType(64)
        val vcClone = vc.clone()
        assertTrue(vcClone is VarCharColumnType)
        vcClone.nullable = true
        assertFalse(vc.nullable)
        assertTrue(vcClone.nullable)

        val dec = DecimalColumnType(10, 2)
        val decClone = dec.clone()
        assertTrue(decClone is DecimalColumnType)
        assertEquals(dec, decClone)

        val blob = BlobColumnType()
        val blobClone = blob.clone()
        assertTrue(blobClone is BlobColumnType)
        assertEquals(blob, blobClone)
    }

    @Test
    fun testVectorColumnTypes1DAndWhitespace() {
        val vec1d = FloatVectorColumnType(1, VectorFormat.FLOAT32)
        assertContentEquals(floatArrayOf(3.5f), vec1d.valueFromDB("[3.5]"))
        assertContentEquals(floatArrayOf(), vec1d.valueFromDB("[]"))

        val intVec = IntVectorColumnType(3, VectorFormat.INT8)
        assertContentEquals(intArrayOf(1, 2, 3), intVec.valueFromDB("[1, 2, 3]"))
        assertContentEquals(intArrayOf(), intVec.valueFromDB("[]"))
    }

    @Test
    fun testDialectsWithDialectNestingAndH2ToString() {
        assertTrue("redshift" in DatabaseApi.dialects)

        // Nested withDialect restores outer dialect and currentDialectIfAvailable reflects it
        assertNull(currentDialectIfAvailable)
        withDialect(PostgreSQLDialect()) {
            assertTrue(currentDialectIfAvailable is PostgreSQLDialect)
            withDialect(SQLiteDialect()) {
                assertTrue(currentDialectIfAvailable is SQLiteDialect)
            }
            assertTrue(currentDialectIfAvailable is PostgreSQLDialect)
        }
        assertNull(currentDialectIfAvailable)

        // H2Dialect.toString() safe outside a transaction
        assertTrue(H2Dialect().toString().contains("H2"))
    }

    private object CompTable : CompositeIdTable("comp_test") {
        val partA = integer("part_a").entityId()
        val partB = varchar("part_b", 16).entityId()
    }

    @Test
    fun testCompositeIdHashCodeOrderIndependent() {
        val id1 = CompositeID {
            it[CompTable.partA] = 1
            it[CompTable.partB] = "x"
        }
        val id2 = CompositeID {
            it[CompTable.partB] = "x"
            it[CompTable.partA] = 1
        }
        assertEquals(id1, id2)
        assertEquals(id1.hashCode(), id2.hashCode())
    }
}
