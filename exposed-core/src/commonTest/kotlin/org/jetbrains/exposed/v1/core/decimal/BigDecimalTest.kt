package org.jetbrains.exposed.v1.core.decimal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BigDecimalTest {
    @Test
    fun testParsingAndPlainString() {
        assertEquals("0", BigDecimal("0").toPlainString())
        assertEquals("0.00", BigDecimal("0.00").toPlainString())
        assertEquals("123.45", BigDecimal("123.45").toPlainString())
        assertEquals("-0.0042", BigDecimal("-4.2e-3").toPlainString())
        assertEquals("12500", BigDecimal("1.25E+4").toPlainString())
        assertEquals(2, BigDecimal("123.45").scale())
        assertEquals(5, BigDecimal("123.45").precision())
    }

    @Test
    fun testArithmetic() {
        val a = BigDecimal("12345678901234567890.12345")
        val b = BigDecimal("98765432109876543210.87655")
        assertEquals(BigDecimal("111111111011111111101.00000"), a + b)
        assertEquals(BigDecimal("-86419753208641975320.75310"), a - b)

        val p = BigDecimal("12.34") * BigDecimal("56.78")
        assertEquals(BigDecimal("700.6652"), p)

        val q = BigDecimal("10").divide(BigDecimal("3"), 4, RoundingMode.HALF_UP)
        assertEquals(BigDecimal("3.3333"), q)

        val q2 = BigDecimal("2").divide(BigDecimal("3"), 4, RoundingMode.HALF_UP)
        assertEquals(BigDecimal("0.6667"), q2)
    }

    @Test
    fun testSetScaleAndRoundingModes() {
        assertEquals(BigDecimal("2.5"), BigDecimal("2.45").setScale(1, RoundingMode.HALF_UP))
        assertEquals(BigDecimal("2.4"), BigDecimal("2.45").setScale(1, RoundingMode.HALF_EVEN))
        assertEquals(BigDecimal("2.6"), BigDecimal("2.55").setScale(1, RoundingMode.HALF_EVEN))
        assertEquals(BigDecimal("2.4"), BigDecimal("2.49").setScale(1, RoundingMode.DOWN))
        assertEquals(BigDecimal("2.5"), BigDecimal("2.41").setScale(1, RoundingMode.UP))
        assertEquals(BigDecimal("-2.4"), BigDecimal("-2.49").setScale(1, RoundingMode.CEILING))
        assertEquals(BigDecimal("-2.5"), BigDecimal("-2.41").setScale(1, RoundingMode.FLOOR))

        assertFailsWith<ArithmeticException> {
            BigDecimal("2.45").setScale(1, RoundingMode.UNNECESSARY)
        }
    }

    @Test
    fun testCompareAndStripTrailingZeros() {
        assertEquals(0, BigDecimal("1.50").compareTo(BigDecimal("1.5")))
        assertTrue(BigDecimal("-1.5") < BigDecimal("0"))
        assertEquals(BigDecimal("1.5"), BigDecimal("1.5000").stripTrailingZeros())
        assertEquals(BigDecimal.ZERO, BigDecimal("0.000").stripTrailingZeros())
    }

    @Test
    fun testLargeBigIntegerDivision() {
        val big1 = BigInteger.parse("99999999999999999999999999999999999999")
        val big2 = BigInteger.parse("12345678901234567890")
        val (q, r) = big1.divideAndRemainder(big2)
        assertEquals(big1, q * big2 + r)
        assertTrue(r >= BigInteger.ZERO && r < big2)
    }
}
