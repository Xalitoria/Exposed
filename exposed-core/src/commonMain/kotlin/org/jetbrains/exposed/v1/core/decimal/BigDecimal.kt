package org.jetbrains.exposed.v1.core.decimal

import kotlin.math.abs
import kotlin.math.max

private const val MAX_DECIMAL_DIGITS = 100_000

private fun checkDecimalDigits(digits: Long, message: String) {
    if (digits > MAX_DECIMAL_DIGITS.toLong()) {
        throw ArithmeticException("$message: $digits exceeds maximum of $MAX_DECIMAL_DIGITS digits")
    }
}

private fun formatFloatingPointString(raw: String, isFinite: Boolean): String {
    if (!isFinite) throw NumberFormatException("Non-finite floating-point value: $raw")
    val negative = raw.startsWith('-')
    val start = if (negative || raw.startsWith('+')) 1 else 0
    val expIdx = raw.indexOfAny(charArrayOf('e', 'E'), startIndex = start)
    val mantissa = if (expIdx >= 0) raw.substring(start, expIdx) else raw.substring(start)
    val exp = if (expIdx >= 0) {
        val expStr = raw.substring(expIdx + 1)
        if (expStr.startsWith('+')) expStr.substring(1).toInt() else expStr.toInt()
    } else {
        0
    }
    val dotIdx = mantissa.indexOf('.')
    val intPart = if (dotIdx >= 0) mantissa.substring(0, dotIdx) else mantissa
    val fracPart = if (dotIdx >= 0) mantissa.substring(dotIdx + 1) else ""
    val allDigits = intPart + fracPart
    val firstNonZero = allDigits.indexOfFirst { it != '0' }
    if (firstNonZero < 0) return if (negative) "-0.0" else "0.0"
    val lastNonZero = allDigits.indexOfLast { it != '0' }
    val sig = allDigits.substring(firstNonZero, lastNonZero + 1)
    val sciExp = intPart.length - 1 - firstNonZero + exp
    val sign = if (negative) "-" else ""
    return if (sciExp in -3..6) {
        if (sciExp < 0) {
            "${sign}0.${"0".repeat(-sciExp - 1)}$sig"
        } else {
            val intDigits = sciExp + 1
            if (intDigits >= sig.length) {
                "$sign$sig${"0".repeat(intDigits - sig.length)}.0"
            } else {
                "$sign${sig.substring(0, intDigits)}.${sig.substring(intDigits)}"
            }
        }
    } else if (sig.length == 1) {
        "$sign$sig.0E$sciExp"
    } else {
        "$sign${sig[0]}.${sig.substring(1)}E$sciExp"
    }
}

/**
 * Rounding behavior for decimal arithmetic operations, mirroring standard decimal rounding modes.
 */
enum class RoundingMode {
    UP,
    DOWN,
    CEILING,
    FLOOR,
    HALF_UP,
    HALF_DOWN,
    HALF_EVEN,
    UNNECESSARY
}

/**
 * Context settings encapsulating precision and [RoundingMode] for [BigDecimal] arithmetic.
 */
data class MathContext(
    val precision: Int,
    val roundingMode: RoundingMode = RoundingMode.HALF_UP
) {
    init {
        require(precision >= 0) { "Precision must be non-negative: $precision" }
    }

    companion object {
        val UNLIMITED = MathContext(0, RoundingMode.HALF_UP)
        val DECIMAL32 = MathContext(7, RoundingMode.HALF_EVEN)
        val DECIMAL64 = MathContext(16, RoundingMode.HALF_EVEN)
        val DECIMAL128 = MathContext(34, RoundingMode.HALF_EVEN)
    }
}

/**
 * Pure Kotlin Multiplatform arbitrary-precision signed integer.
 * Stored in base 10^9 limbs (little-endian) for fast, exact base-10 decimal conversions.
 */
class BigInteger private constructor(
    private val sign: Int, // -1, 0, or 1
    private val limbs: IntArray // little-endian base 1_000_000_000
) : Number(), Comparable<BigInteger> {

    fun signum(): Int = sign

    fun isZero(): Boolean = sign == 0

    fun abs(): BigInteger = if (sign >= 0) this else BigInteger(1, limbs)

    operator fun unaryMinus(): BigInteger = if (sign == 0) this else BigInteger(-sign, limbs)

    fun negate(): BigInteger = unaryMinus()

    operator fun plus(other: BigInteger): BigInteger {
        if (this.sign == 0) return other
        if (other.sign == 0) return this
        if (this.sign == other.sign) {
            return BigInteger(this.sign, addMag(this.limbs, other.limbs))
        }
        val cmp = compareMag(this.limbs, other.limbs)
        return when {
            cmp == 0 -> ZERO
            cmp > 0 -> BigInteger(this.sign, subMag(this.limbs, other.limbs))
            else -> BigInteger(other.sign, subMag(other.limbs, this.limbs))
        }
    }

    operator fun minus(other: BigInteger): BigInteger = this + (-other)

    operator fun times(other: BigInteger): BigInteger {
        if (this.sign == 0 || other.sign == 0) return ZERO
        if (this.limbs.size == 1 && this.limbs[0] == 1) return if (this.sign > 0) other else -other
        if (other.limbs.size == 1 && other.limbs[0] == 1) return if (other.sign > 0) this else -this
        val minDigits = this.decimalDigitCount().toLong() + other.decimalDigitCount().toLong() - 1L
        checkDecimalDigits(minDigits, "BigInteger multiplication result too large")
        val resSign = if (this.sign == other.sign) 1 else -1
        val result = BigInteger(resSign, mulMag(this.limbs, other.limbs))
        checkDecimalDigits(result.decimalDigitCount().toLong(), "BigInteger multiplication result too large")
        return result
    }

    operator fun div(other: BigInteger): BigInteger = divideAndRemainder(other).first

    operator fun rem(other: BigInteger): BigInteger = divideAndRemainder(other).second

    fun divideAndRemainder(divisor: BigInteger): Pair<BigInteger, BigInteger> {
        if (divisor.sign == 0) throw ArithmeticException("Division by zero")
        if (this.sign == 0) return ZERO to ZERO
        val cmp = compareMag(this.limbs, divisor.limbs)
        if (cmp < 0) return ZERO to this
        if (cmp == 0) {
            val qSign = if (this.sign == divisor.sign) 1 else -1
            return BigInteger(qSign, intArrayOf(1)) to ZERO
        }

        val (qMag, rMag) = divRemMag(this.limbs, divisor.limbs)
        val qSign = if (qMag.isEmpty()) 0 else if (this.sign == divisor.sign) 1 else -1
        val rSign = if (rMag.isEmpty()) 0 else this.sign
        return BigInteger(qSign, qMag) to BigInteger(rSign, rMag)
    }

    fun gcd(other: BigInteger): BigInteger {
        var a = this.abs()
        var b = other.abs()
        while (!b.isZero()) {
            val r = a % b
            a = b
            b = r
        }
        return a
    }

    fun pow(exponent: Int): BigInteger {
        require(exponent >= 0) { "Negative exponent: $exponent" }
        if (exponent == 0) return ONE
        if (this.sign == 0) return ZERO
        if (this.limbs.size == 1 && this.limbs[0] == 1) {
            return if (this.sign > 0 || (exponent and 1) == 0) ONE else this
        }
        val baseDigits = decimalDigitCount().toLong()
        val minResultDigits = if (baseDigits == 1L) {
            (exponent.toLong() * 3L) / 10L
        } else {
            (baseDigits - 1L) * exponent.toLong() + 1L
        }
        checkDecimalDigits(minResultDigits, "BigInteger.pow result too large")
        var base = this
        var exp = exponent
        var result = ONE
        while (exp > 0) {
            if ((exp and 1) != 0) {
                checkDecimalDigits(
                    result.decimalDigitCount().toLong() + base.decimalDigitCount().toLong() - 1L,
                    "BigInteger.pow result too large"
                )
                result *= base
            }
            exp = exp ushr 1
            if (exp > 0) {
                checkDecimalDigits(
                    base.decimalDigitCount().toLong() * 2L - 1L,
                    "BigInteger.pow result too large"
                )
                base *= base
            }
        }
        return result
    }

    override fun toLong(): Long {
        if (sign == 0) return 0L
        var acc = 0L
        for (i in limbs.lastIndex downTo 0) {
            acc = acc * BASE + limbs[i]
        }
        return if (sign < 0) -acc else acc
    }

    override fun toInt(): Int = toLong().toInt()

    override fun toShort(): Short = toLong().toShort()

    override fun toByte(): Byte = toLong().toByte()

    override fun toDouble(): Double {
        if (sign == 0) return 0.0
        if (decimalDigitCount() > 309) {
            return if (sign < 0) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        }
        return toString().toDouble()
    }

    override fun toFloat(): Float {
        if (sign == 0) return 0.0f
        if (decimalDigitCount() > 39) {
            return if (sign < 0) Float.NEGATIVE_INFINITY else Float.POSITIVE_INFINITY
        }
        return toString().toFloat()
    }

    fun decimalDigitCount(): Int {
        if (sign == 0) return 1
        val top = limbs.last()
        val topDigits = when {
            top >= 100_000_000 -> 9
            top >= 10_000_000 -> 8
            top >= 1_000_000 -> 7
            top >= 100_000 -> 6
            top >= 10_000 -> 5
            top >= 1_000 -> 4
            top >= 100 -> 3
            top >= 10 -> 2
            else -> 1
        }
        return (limbs.size - 1) * BASE_DIGITS + topDigits
    }

    internal fun isEven(): Boolean = sign == 0 || (limbs[0] and 1) == 0

    internal fun isUnitMagnitude(): Boolean = limbs.size == 1 && limbs[0] == 1

    internal fun compareDoubleMagTo(other: BigInteger): Int =
        compareMag(mulByInt(this.limbs, 2), other.limbs)

    internal fun doubleMagUnchecked(): BigInteger =
        if (sign == 0) ZERO else BigInteger(1, mulByInt(this.limbs, 2))

    internal fun compareMagAlignedMsb(other: BigInteger): Int {
        if (this.sign == 0 && other.sign == 0) return 0
        if (this.sign == 0) return -1
        if (other.sign == 0) return 1
        val da = this.decimalDigitCount()
        val db = other.decimalDigitCount()
        if (da < db) return -other.compareMagAlignedMsb(this)
        val shift = da - db
        val limbShift = shift / BASE_DIGITS
        val digitShift = shift % BASE_DIGITS
        if (digitShift == 0) {
            for (i in limbs.lastIndex downTo 0) {
                val j = i - limbShift
                val bLimb = if (j in other.limbs.indices) other.limbs[j] else 0
                if (limbs[i] != bLimb) return limbs[i].compareTo(bLimb)
            }
            return 0
        }
        val pow10 = SMALL_POW10[digitShift].toLong()
        for (i in limbs.lastIndex downTo 0) {
            val j = i - limbShift
            val cur = if (j in other.limbs.indices) other.limbs[j].toLong() else 0L
            val prev = if (j - 1 in other.limbs.indices) other.limbs[j - 1].toLong() else 0L
            val bLimb = ((cur * pow10) % BASE_LONG + (prev * pow10) / BASE_LONG).toInt()
            if (limbs[i] != bLimb) return limbs[i].compareTo(bLimb)
        }
        return 0
    }

    internal fun stripTrailingZeroLimbs(maxLimbs: Int = Int.MAX_VALUE): Pair<BigInteger, Int> {
        if (sign == 0 || maxLimbs <= 0) return this to 0
        val limit = minOf(limbs.size, maxLimbs)
        var zeroLimbs = 0
        while (zeroLimbs < limit && limbs[zeroLimbs] == 0) zeroLimbs++
        if (zeroLimbs == 0) return this to 0
        if (zeroLimbs == limbs.size) return ZERO to (zeroLimbs * BASE_DIGITS)
        return BigInteger(sign, limbs.copyOfRange(zeroLimbs, limbs.size)) to (zeroLimbs * BASE_DIGITS)
    }

    internal fun splitByTenPow(drop: Int): Triple<BigInteger, Boolean, Int> {
        // Requires 0 < drop < decimalDigitCount() and sign != 0.
        // Returns (quotient with this.sign, hasRemainder, cmpRemainderToHalf in -1..1).
        val fullLimbs = drop / BASE_DIGITS
        val remDigits = drop % BASE_DIGITS
        val highLimbs = limbs.copyOfRange(fullLimbs, limbs.size)
        return if (remDigits == 0) {
            val topDropped = limbs[fullLimbs - 1]
            var tailNonZero = false
            for (i in 0 until fullLimbs - 1) {
                if (limbs[i] != 0) {
                    tailNonZero = true
                    break
                }
            }
            val hasRem = topDropped != 0 || tailNonZero
            val cmpHalf = when {
                topDropped > HALF_BASE -> 1
                topDropped < HALF_BASE -> -1
                tailNonZero -> 1
                else -> 0
            }
            val q = if (highLimbs.isEmpty()) ZERO else BigInteger(sign, highLimbs)
            Triple(q, hasRem, cmpHalf)
        } else {
            val d = SMALL_POW10[remDigits]
            val (qArr, rArr) = divRemByInt(highLimbs, d)
            val remVal = if (rArr.isEmpty()) 0 else rArr[0]
            var tailNonZero = false
            for (i in 0 until fullLimbs) {
                if (limbs[i] != 0) {
                    tailNonZero = true
                    break
                }
            }
            val hasRem = remVal != 0 || tailNonZero
            val halfD = d / 2
            val cmpHalf = when {
                remVal > halfD -> 1
                remVal < halfD -> -1
                tailNonZero -> 1
                else -> 0
            }
            val q = if (qArr.isEmpty()) ZERO else BigInteger(sign, qArr)
            Triple(q, hasRem, cmpHalf)
        }
    }

    override fun compareTo(other: BigInteger): Int {
        if (this.sign != other.sign) return this.sign.compareTo(other.sign)
        if (this.sign == 0) return 0
        return this.sign * compareMag(this.limbs, other.limbs)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BigInteger) return false
        return sign == other.sign && limbs.contentEquals(other.limbs)
    }

    override fun hashCode(): Int = 31 * sign + limbs.contentHashCode()

    override fun toString(): String {
        if (sign == 0) return "0"
        return buildString {
            if (sign < 0) append('-')
            append(limbs.last())
            for (i in limbs.lastIndex - 1 downTo 0) {
                val part = limbs[i].toString()
                for (pad in part.length until BASE_DIGITS) append('0')
                append(part)
            }
        }
    }

    companion object {
        private const val BASE = 1_000_000_000
        private const val HALF_BASE = 500_000_000
        private const val BASE_LONG = 1_000_000_000L
        internal const val BASE_DIGITS = 9
        private val SMALL_POW10 = intArrayOf(1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000)

        val ZERO = BigInteger(0, IntArray(0))
        val ONE = BigInteger(1, intArrayOf(1))
        val TWO = BigInteger(1, intArrayOf(2))
        val FIVE = BigInteger(1, intArrayOf(5))
        val TEN = BigInteger(1, intArrayOf(10))

        fun valueOf(value: Long): BigInteger {
            if (value == 0L) return ZERO
            if (value == 1L) return ONE
            if (value == 10L) return TEN
            if (value == Long.MIN_VALUE) return parse("-9223372036854775808")
            val sign = if (value < 0) -1 else 1
            var mag = abs(value)
            val tmp = IntArray(3)
            var len = 0
            while (mag > 0L) {
                tmp[len++] = (mag % BASE_LONG).toInt()
                mag /= BASE_LONG
            }
            return BigInteger(sign, tmp.copyOf(len))
        }

        fun valueOf(value: Int): BigInteger = valueOf(value.toLong())

        fun tenPow(n: Int): BigInteger {
            require(n >= 0) { "Negative power of 10: $n" }
            if (n == 0) return ONE
            checkDecimalDigits(n.toLong() + 1L, "Power of 10 exponent too large")
            val fullLimbs = n / BASE_DIGITS
            val remDigits = n % BASE_DIGITS
            var top = 1
            repeat(remDigits) { top *= 10 }
            val limbs = IntArray(fullLimbs + 1)
            limbs[fullLimbs] = top
            return BigInteger(1, limbs)
        }

        fun parse(text: String): BigInteger {
            val s = text.trim()
            if (s.isEmpty()) throw NumberFormatException("Empty BigInteger string")
            return parseStrict(s, text)
        }

        internal fun parseStrict(s: String, rawForError: String = s): BigInteger {
            if (s.isEmpty()) throw NumberFormatException("Empty BigInteger string")
            var pos = 0
            var sign = 1
            when (s[0]) {
                '-' -> {
                    sign = -1
                    pos = 1
                }
                '+' -> pos = 1
            }
            if (pos >= s.length) throw NumberFormatException("Invalid BigInteger: $rawForError")
            for (i in pos until s.length) {
                if (s[i] !in '0'..'9') throw NumberFormatException("Invalid digit '${s[i]}' in BigInteger: $rawForError")
            }
            while (pos < s.length && s[pos] == '0') pos++
            if (pos == s.length) return ZERO

            val digitLen = s.length - pos
            val numLimbs = (digitLen + BASE_DIGITS - 1) / BASE_DIGITS
            val limbs = IntArray(numLimbs)
            var limbIdx = 0
            var end = s.length
            while (end > pos) {
                val start = max(pos, end - BASE_DIGITS)
                var v = 0
                for (i in start until end) {
                    v = v * 10 + (s[i] - '0')
                }
                limbs[limbIdx++] = v
                end = start
            }
            return BigInteger(sign, trim(limbs))
        }

        private fun trim(a: IntArray): IntArray {
            var n = a.size
            while (n > 0 && a[n - 1] == 0) n--
            return if (n == a.size) a else a.copyOf(n)
        }

        private fun compareMag(a: IntArray, b: IntArray): Int {
            if (a.size != b.size) return a.size.compareTo(b.size)
            for (i in a.lastIndex downTo 0) {
                if (a[i] != b[i]) return a[i].compareTo(b[i])
            }
            return 0
        }

        private fun addMag(a: IntArray, b: IntArray): IntArray {
            val maxLen = max(a.size, b.size)
            val out = IntArray(maxLen + 1)
            var carry = 0L
            for (i in 0 until maxLen) {
                val av = if (i < a.size) a[i].toLong() else 0L
                val bv = if (i < b.size) b[i].toLong() else 0L
                val sum = av + bv + carry
                if (sum >= BASE_LONG) {
                    out[i] = (sum - BASE_LONG).toInt()
                    carry = 1L
                } else {
                    out[i] = sum.toInt()
                    carry = 0L
                }
            }
            if (carry != 0L) out[maxLen] = carry.toInt()
            return trim(out)
        }

        // Assumes a >= b
        private fun subMag(a: IntArray, b: IntArray): IntArray {
            val out = IntArray(a.size)
            var borrow = 0L
            for (i in a.indices) {
                val av = a[i].toLong()
                val bv = if (i < b.size) b[i].toLong() else 0L
                var diff = av - bv - borrow
                if (diff < 0L) {
                    diff += BASE_LONG
                    borrow = 1L
                } else {
                    borrow = 0L
                }
                out[i] = diff.toInt()
            }
            return trim(out)
        }

        private fun mulMag(a: IntArray, b: IntArray): IntArray {
            val out = LongArray(a.size + b.size)
            for (i in a.indices) {
                val ai = a[i].toLong()
                if (ai == 0L) continue
                var carry = 0L
                for (j in b.indices) {
                    val cur = out[i + j] + ai * b[j].toLong() + carry
                    out[i + j] = cur % BASE_LONG
                    carry = cur / BASE_LONG
                }
                var k = i + b.size
                while (carry > 0L) {
                    val cur = out[k] + carry
                    out[k] = cur % BASE_LONG
                    carry = cur / BASE_LONG
                    k++
                }
            }
            val res = IntArray(out.size) { out[it].toInt() }
            return trim(res)
        }

        private fun mulByInt(a: IntArray, m: Int): IntArray {
            if (m == 0 || a.isEmpty()) return IntArray(0)
            val out = IntArray(a.size + 1)
            val ml = m.toLong()
            var carry = 0L
            for (i in a.indices) {
                val cur = a[i].toLong() * ml + carry
                out[i] = (cur % BASE_LONG).toInt()
                carry = cur / BASE_LONG
            }
            if (carry != 0L) out[a.size] = carry.toInt()
            return trim(out)
        }

        private fun divRemByInt(a: IntArray, d: Int): Pair<IntArray, IntArray> {
            val dl = d.toLong()
            val q = IntArray(a.size)
            var rem = 0L
            for (i in a.lastIndex downTo 0) {
                val cur = rem * BASE_LONG + a[i].toLong()
                q[i] = (cur / dl).toInt()
                rem = cur % dl
            }
            val rArr = if (rem == 0L) IntArray(0) else intArrayOf(rem.toInt())
            return trim(q) to rArr
        }

        private fun divRemMag(a: IntArray, b: IntArray): Pair<IntArray, IntArray> {
            if (b.size == 1) return divRemByInt(a, b[0])
            val q = IntArray(a.size - b.size + 1)
            var rem = IntArray(0)
            for (i in a.lastIndex downTo 0) {
                rem = if (rem.isEmpty()) {
                    if (a[i] == 0) IntArray(0) else intArrayOf(a[i])
                } else {
                    IntArray(rem.size + 1).also { next ->
                        next[0] = a[i]
                        for (k in rem.indices) next[k + 1] = rem[k]
                    }
                }
                if (compareMag(rem, b) < 0) {
                    if (i < q.size) q[i] = 0
                    continue
                }
                var lo = 1
                var hi = BASE - 1
                if (rem.size == b.size) {
                    hi = (rem.last().toLong() / b.last().toLong()).coerceAtMost(BASE_LONG - 1L).toInt()
                    lo = (rem.last().toLong() / (b.last().toLong() + 1L)).coerceIn(1L, BASE_LONG - 1L).toInt()
                } else if (rem.size == b.size + 1) {
                    val top2 = rem[rem.lastIndex].toLong() * BASE_LONG + rem[rem.lastIndex - 1].toLong()
                    hi = (top2 / b.last().toLong()).coerceAtMost(BASE_LONG - 1L).toInt()
                    lo = (top2 / (b.last().toLong() + 1L)).coerceIn(1L, BASE_LONG - 1L).toInt()
                }
                var best = lo
                while (lo <= hi) {
                    val mid = lo + ((hi - lo) ushr 1)
                    val prod = mulByInt(b, mid)
                    val c = compareMag(prod, rem)
                    if (c <= 0) {
                        best = mid
                        lo = mid + 1
                    } else {
                        hi = mid - 1
                    }
                }
                val prod = mulByInt(b, best)
                rem = subMag(rem, prod)
                if (i < q.size) q[i] = best
            }
            return trim(q) to trim(rem)
        }
    }
}

/**
 * Pure Kotlin Multiplatform arbitrary-precision signed decimal number.
 * Represents `unscaledValue * 10^(-scale)`.
 */
class BigDecimal(
    private val unscaledVal: BigInteger,
    private val scaleVal: Int = 0
) : Number(), Comparable<BigDecimal> {

    constructor(value: String) : this(parseParts(value))

    constructor(value: Int) : this(BigInteger.valueOf(value), 0)

    constructor(value: Long) : this(BigInteger.valueOf(value), 0)

    constructor(value: Double) : this(formatFloatingPointString(value.toString(), value.isFinite()))

    private constructor(parts: Pair<BigInteger, Int>) : this(parts.first, parts.second)

    fun unscaledValue(): BigInteger = unscaledVal

    fun scale(): Int = scaleVal

    fun precision(): Int = unscaledVal.decimalDigitCount()

    fun signum(): Int = unscaledVal.signum()

    fun abs(): BigDecimal = if (signum() >= 0) this else BigDecimal(unscaledVal.abs(), scaleVal)

    operator fun unaryMinus(): BigDecimal = if (signum() == 0) this else BigDecimal(-unscaledVal, scaleVal)

    fun negate(): BigDecimal = unaryMinus()

    fun setScale(newScale: Int, roundingMode: RoundingMode = RoundingMode.UNNECESSARY): BigDecimal {
        if (newScale == scaleVal) return this
        if (unscaledVal.isZero()) return BigDecimal(BigInteger.ZERO, newScale)
        val delta = newScale.toLong() - scaleVal.toLong()
        return if (delta > 0L) {
            val shift = checkedInt(delta, "Scale overflow")
            checkDecimalDigits(precision().toLong() + shift.toLong(), "Scale expansion overflow")
            val factor = BigInteger.tenPow(shift)
            BigDecimal(unscaledVal * factor, newScale)
        } else {
            val rounded = divideByTenPowAndRoundWithExact(unscaledVal, -delta, roundingMode).first
            BigDecimal(rounded, newScale)
        }
    }

    fun stripTrailingZeros(): BigDecimal {
        if (unscaledVal.isZero()) return ZERO
        val (trimmed, skippedDigits) = unscaledVal.stripTrailingZeroLimbs()
        var u = trimmed
        var s = scaleVal.toLong() - skippedDigits.toLong()
        while (!u.isZero()) {
            val (q, r) = u.divideAndRemainder(BigInteger.TEN)
            if (r.isZero()) {
                u = q
                s--
            } else {
                break
            }
        }
        return BigDecimal(u, checkedScale(s))
    }

    operator fun plus(other: BigDecimal): BigDecimal {
        if (this.unscaledVal.isZero()) {
            return if (this.scaleVal > other.scaleVal) other.setScale(this.scaleVal) else other
        }
        if (other.unscaledVal.isZero()) {
            return if (other.scaleVal > this.scaleVal) this.setScale(other.scaleVal) else this
        }
        val targetScale = max(this.scaleVal, other.scaleVal)
        val a = this.rescaleUp(targetScale)
        val b = other.rescaleUp(targetScale)
        return BigDecimal(a + b, targetScale)
    }

    operator fun minus(other: BigDecimal): BigDecimal = this + (-other)

    operator fun times(other: BigDecimal): BigDecimal {
        val newScale = checkedScale(this.scaleVal.toLong() + other.scaleVal.toLong())
        return BigDecimal(this.unscaledVal * other.unscaledVal, newScale)
    }

    operator fun div(other: BigDecimal): BigDecimal {
        return divide(other, max(this.scaleVal, other.scaleVal), RoundingMode.HALF_EVEN)
    }

    fun divide(divisor: BigDecimal, scale: Int, roundingMode: RoundingMode = RoundingMode.HALF_UP): BigDecimal {
        if (divisor.unscaledVal.isZero()) throw ArithmeticException("Division by zero")
        if (this.unscaledVal.isZero()) return BigDecimal(BigInteger.ZERO, scale)
        val shiftLong = scale.toLong() - this.scaleVal.toLong() + divisor.scaleVal.toLong()
        val q = if (shiftLong >= 0L) {
            val shift = checkedInt(shiftLong, "Division scale overflow")
            checkDecimalDigits(this.precision().toLong() + shift.toLong(), "Division scale overflow")
            val num = this.unscaledVal * BigInteger.tenPow(shift)
            divideAndRound(num, divisor.unscaledVal, roundingMode)
        } else {
            divideAndRoundScaledDenWithExact(this.unscaledVal, divisor.unscaledVal, -shiftLong, roundingMode).first
        }
        return BigDecimal(q, scale)
    }

    fun divide(divisor: BigDecimal, mc: MathContext): BigDecimal {
        if (divisor.unscaledVal.isZero()) throw ArithmeticException("Division by zero")
        val preferredScaleLong = this.scaleVal.toLong() - divisor.scaleVal.toLong()
        if (this.unscaledVal.isZero()) {
            return BigDecimal(BigInteger.ZERO, checkedScale(preferredScaleLong))
        }
        if (mc.precision == 0) {
            return divideExact(divisor, preferredScaleLong)
        }
        checkDecimalDigits(mc.precision.toLong(), "Division precision overflow")

        // Single-rounding precision-guided division (no double rounding).
        val (aWork, aTrimmed) = this.unscaledVal.stripTrailingZeroLimbs()
        val (bWork, bTrimmed) = divisor.unscaledVal.stripTrailingZeroLimbs()
        val effectiveScaleDiff = preferredScaleLong + bTrimmed.toLong() - aTrimmed.toLong()
        val diff = aWork.decimalDigitCount() - bWork.decimalDigitCount()
        val shiftLong = if (aWork.compareMagAlignedMsb(bWork) >= 0) {
            mc.precision.toLong() - 1L - diff.toLong()
        } else {
            mc.precision.toLong() - diff.toLong()
        }

        val (roundedQ, isExact) = if (shiftLong >= 0L) {
            val shift = checkedInt(shiftLong, "Division precision overflow")
            checkDecimalDigits(aWork.decimalDigitCount().toLong() + shift.toLong(), "Division precision overflow")
            val num = aWork * BigInteger.tenPow(shift)
            divideAndRoundWithExact(num, bWork, mc.roundingMode)
        } else {
            divideAndRoundScaledDenWithExact(aWork, bWork, -shiftLong, mc.roundingMode)
        }
        var q = roundedQ
        var resScaleLong = effectiveScaleDiff + shiftLong

        // Normalize carry overflow (e.g., 9.99 rounded to precision 2 -> 100 -> 10 with scale - 1).
        if (!q.isZero() && q.decimalDigitCount() > mc.precision) {
            q /= BigInteger.TEN
            resScaleLong--
        }

        // Strip trailing zeros down to preferredScale if division was exact.
        if (isExact && resScaleLong > preferredScaleLong && !q.isZero()) {
            val maxLimbs = ((resScaleLong - preferredScaleLong) / BigInteger.BASE_DIGITS.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            val (trimmedQ, skippedDigits) = q.stripTrailingZeroLimbs(maxLimbs)
            q = trimmedQ
            resScaleLong -= skippedDigits.toLong()
            while (resScaleLong > preferredScaleLong && !q.isZero()) {
                val (qDiv, r) = q.divideAndRemainder(BigInteger.TEN)
                if (r.isZero()) {
                    q = qDiv
                    resScaleLong--
                } else {
                    break
                }
            }
        }

        return BigDecimal(q, checkedScale(resScaleLong))
    }

    private fun divideExact(divisor: BigDecimal, preferredScaleLong: Long): BigDecimal {
        val aAbs = this.unscaledVal.abs()
        val bAbs = divisor.unscaledVal.abs()
        val g = aAbs.gcd(bAbs)
        var num = aAbs / g
        var den = bAbs / g

        var p2 = 0
        while (true) {
            val (q, r) = den.divideAndRemainder(BigInteger.TWO)
            if (r.isZero()) {
                den = q
                p2++
            } else {
                break
            }
        }
        var p5 = 0
        while (true) {
            val (q, r) = den.divideAndRemainder(BigInteger.FIVE)
            if (r.isZero()) {
                den = q
                p5++
            } else {
                break
            }
        }
        if (den != BigInteger.ONE) {
            throw ArithmeticException("Non-terminating decimal expansion; no exact representable decimal result.")
        }

        val extraScale = max(p2, p5)
        checkDecimalDigits(num.decimalDigitCount().toLong() + extraScale.toLong(), "Exact division scale overflow")
        if (p2 < extraScale) {
            num *= BigInteger.TWO.pow(extraScale - p2)
        } else if (p5 < extraScale) {
            num *= BigInteger.FIVE.pow(extraScale - p5)
        }
        val sign = if ((this.signum() < 0) xor (divisor.signum() < 0)) -1 else 1
        val signedNum = if (sign < 0) -num else num
        val scale = checkedScale(preferredScaleLong + extraScale.toLong())
        return BigDecimal(signedNum, scale)
    }

    fun round(mc: MathContext): BigDecimal {
        if (mc.precision == 0 || unscaledVal.isZero()) return this
        val digits = precision()
        if (digits <= mc.precision) return this
        val drop = digits - mc.precision
        var rounded = divideByTenPowAndRoundWithExact(unscaledVal, drop.toLong(), mc.roundingMode).first
        var newScaleLong = scaleVal.toLong() - drop.toLong()
        if (!rounded.isZero() && rounded.decimalDigitCount() > mc.precision) {
            rounded /= BigInteger.TEN
            newScaleLong--
        }
        return BigDecimal(rounded, checkedScale(newScaleLong))
    }

    operator fun rem(other: BigDecimal): BigDecimal {
        if (other.unscaledVal.isZero()) throw ArithmeticException("Division by zero")
        if (this.unscaledVal.isZero()) return BigDecimal(BigInteger.ZERO, max(this.scaleVal, other.scaleVal))
        val targetScale = max(this.scaleVal, other.scaleVal)
        val a = this.rescaleUp(targetScale)
        val b = other.rescaleUp(targetScale)
        return BigDecimal(a % b, targetScale)
    }

    fun toPlainString(): String {
        if (unscaledVal.isZero()) {
            if (scaleVal <= 0) return "0"
            checkDecimalDigits(scaleVal.toLong(), "BigDecimal.toPlainString scale too large")
            return "0." + "0".repeat(scaleVal)
        }
        val negative = unscaledVal.signum() < 0
        val digitCount = precision().toLong()
        val totalDigits = when {
            scaleVal == 0 -> digitCount
            scaleVal < 0 -> digitCount + (-scaleVal.toLong())
            scaleVal.toLong() >= digitCount -> scaleVal.toLong() + 1L
            else -> digitCount
        }
        checkDecimalDigits(totalDigits, "BigDecimal.toPlainString length too large")
        val digits = unscaledVal.abs().toString()
        val body = when {
            scaleVal == 0 -> digits
            scaleVal < 0 -> digits + "0".repeat(checkedInt(-scaleVal.toLong(), "Scale overflow"))
            digits.length <= scaleVal -> "0." + "0".repeat(scaleVal - digits.length) + digits
            else -> {
                val split = digits.length - scaleVal
                digits.substring(0, split) + "." + digits.substring(split)
            }
        }
        return if (negative) "-$body" else body
    }

    override fun toString(): String {
        if (scaleVal == 0) return unscaledVal.toString()
        val adjusted = adjustedExponent()
        if (scaleVal > 0 && adjusted >= -6L && max(precision().toLong(), scaleVal.toLong() + 1L) <= MAX_DECIMAL_DIGITS.toLong()) {
            return toPlainString()
        }
        val negative = unscaledVal.signum() < 0
        val digits = unscaledVal.abs().toString()
        return buildString(digits.length + 16) {
            if (negative) append('-')
            append(digits[0])
            if (digits.length > 1) {
                append('.')
                append(digits, 1, digits.length)
            }
            append('E')
            if (adjusted >= 0L) append('+')
            append(adjusted)
        }
    }

    private fun adjustedExponent(): Long = precision().toLong() - 1L - scaleVal.toLong()

    override fun toDouble(): Double {
        if (unscaledVal.isZero()) return 0.0
        val adj = adjustedExponent()
        if (adj > 309L) return if (signum() < 0) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
        if (adj < -325L) return if (signum() < 0) -0.0 else 0.0
        // Format using scientific notation directly to avoid allocating huge zero strings for extreme scales.
        val digits = unscaledVal.abs().toString()
        val prefix = if (signum() < 0) "-" else ""
        val expStr = if (scaleVal == 0) "" else "e${-scaleVal.toLong()}"
        return "$prefix$digits$expStr".toDouble()
    }

    override fun toFloat(): Float {
        if (unscaledVal.isZero()) return 0.0f
        val adj = adjustedExponent()
        if (adj > 39L) return if (signum() < 0) Float.NEGATIVE_INFINITY else Float.POSITIVE_INFINITY
        if (adj < -46L) return if (signum() < 0) -0.0f else 0.0f
        val digits = unscaledVal.abs().toString()
        val prefix = if (signum() < 0) "-" else ""
        val expStr = if (scaleVal == 0) "" else "e${-scaleVal.toLong()}"
        return "$prefix$digits$expStr".toFloat()
    }

    override fun toLong(): Long {
        if (unscaledVal.isZero()) return 0L
        if (scaleVal < 0 && -scaleVal.toLong() >= 64L) return 0L
        if (scaleVal.toLong() >= precision().toLong()) return 0L
        return setScale(0, RoundingMode.DOWN).unscaledVal.toLong()
    }

    override fun toInt(): Int = toLong().toInt()

    override fun toShort(): Short = toLong().toShort()

    override fun toByte(): Byte = toLong().toByte()

    override fun compareTo(other: BigDecimal): Int {
        if (this.signum() != other.signum()) return this.signum().compareTo(other.signum())
        if (this.signum() == 0) return 0
        val adjDiff = this.adjustedExponent().compareTo(other.adjustedExponent())
        if (adjDiff != 0) return this.signum() * adjDiff
        return this.signum() * this.unscaledVal.compareMagAlignedMsb(other.unscaledVal)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BigDecimal) return false
        return scaleVal == other.scaleVal && unscaledVal == other.unscaledVal
    }

    override fun hashCode(): Int = 31 * unscaledVal.hashCode() + scaleVal

    private fun rescaleUp(targetScale: Int): BigInteger {
        if (unscaledVal.isZero() || targetScale == scaleVal) return unscaledVal
        val delta = checkedInt(targetScale.toLong() - scaleVal.toLong(), "Scale overflow")
        checkDecimalDigits(precision().toLong() + delta.toLong(), "Scale expansion overflow")
        return unscaledVal * BigInteger.tenPow(delta)
    }

    companion object {
        val ZERO = BigDecimal(BigInteger.ZERO, 0)
        val ONE = BigDecimal(BigInteger.ONE, 0)
        val TEN = BigDecimal(BigInteger.TEN, 0)

        fun valueOf(value: Long): BigDecimal = BigDecimal(BigInteger.valueOf(value), 0)

        fun valueOf(unscaledVal: Long, scale: Int): BigDecimal = BigDecimal(BigInteger.valueOf(unscaledVal), scale)

        fun valueOf(value: Double): BigDecimal = BigDecimal(formatFloatingPointString(value.toString(), value.isFinite()))

        fun parse(value: String): BigDecimal = BigDecimal(value)

        private fun checkedInt(value: Long, message: String): Int {
            if (value < Int.MIN_VALUE || value > Int.MAX_VALUE) {
                throw ArithmeticException("$message: $value")
            }
            return value.toInt()
        }

        private fun checkedScale(value: Long): Int = checkedInt(value, "BigDecimal scale overflow")

        private fun parseParts(raw: String): Pair<BigInteger, Int> {
            val s = raw.trim()
            if (s.isEmpty()) throw NumberFormatException("Empty BigDecimal string")
            val expIdx = s.indexOfAny(charArrayOf('e', 'E'))
            val mantissa = if (expIdx >= 0) s.substring(0, expIdx) else s
            val expLong: Long = if (expIdx >= 0) {
                val expStr = s.substring(expIdx + 1)
                if (expStr.isEmpty() || expStr.any { it.isWhitespace() }) {
                    throw NumberFormatException("Invalid exponent in BigDecimal: $raw")
                }
                expStr.toLong()
            } else {
                0L
            }

            if (mantissa.isEmpty()) throw NumberFormatException("Invalid BigDecimal: $raw")

            var pos = 0
            val signPrefix = when (mantissa[0]) {
                '-' -> {
                    pos = 1
                    "-"
                }
                '+' -> {
                    pos = 1
                    ""
                }
                else -> ""
            }
            val unsignedMantissa = mantissa.substring(pos)
            val dotIdx = unsignedMantissa.indexOf('.')
            val (digitsPart, fracLen) = if (dotIdx >= 0) {
                val intPart = unsignedMantissa.substring(0, dotIdx)
                val fracPart = unsignedMantissa.substring(dotIdx + 1)
                if (fracPart.contains('.')) throw NumberFormatException("Invalid BigDecimal: $raw")
                if (intPart.isEmpty() && fracPart.isEmpty()) throw NumberFormatException("Invalid BigDecimal: $raw")
                if (intPart.any { it !in '0'..'9' } || fracPart.any { it !in '0'..'9' }) {
                    throw NumberFormatException("Invalid BigDecimal: $raw")
                }
                (intPart + fracPart) to fracPart.length
            } else {
                if (unsignedMantissa.isEmpty() || unsignedMantissa.any { it !in '0'..'9' }) {
                    throw NumberFormatException("Invalid BigDecimal: $raw")
                }
                unsignedMantissa to 0
            }

            val unscaled = BigInteger.parseStrict(signPrefix + digitsPart, raw)
            val scaleLong = fracLen.toLong() - expLong
            if (scaleLong < Int.MIN_VALUE || scaleLong > Int.MAX_VALUE) {
                throw NumberFormatException("BigDecimal scale out of range in: $raw")
            }
            return unscaled to scaleLong.toInt()
        }

        private fun applyRounding(
            q: BigInteger,
            positiveResult: Boolean,
            cmpHalf: Int,
            mode: RoundingMode
        ): BigInteger {
            val increment = when (mode) {
                RoundingMode.UNNECESSARY -> throw ArithmeticException("Rounding necessary")
                RoundingMode.DOWN -> false
                RoundingMode.UP -> true
                RoundingMode.CEILING -> positiveResult
                RoundingMode.FLOOR -> !positiveResult
                RoundingMode.HALF_UP -> cmpHalf >= 0
                RoundingMode.HALF_DOWN -> cmpHalf > 0
                RoundingMode.HALF_EVEN -> cmpHalf > 0 || (cmpHalf == 0 && !q.isEven())
            }
            if (!increment) return q
            return if (positiveResult) q + BigInteger.ONE else q - BigInteger.ONE
        }

        private fun divideByTenPowAndRoundWithExact(
            value: BigInteger,
            drop: Long,
            mode: RoundingMode
        ): Pair<BigInteger, Boolean> {
            if (value.isZero() || drop <= 0L) return value to true
            val positive = value.signum() > 0
            val digits = value.decimalDigitCount().toLong()
            if (drop > digits) {
                return applyRounding(BigInteger.ZERO, positive, -1, mode) to false
            }
            if (drop == digits) {
                val cmpHalf = value.compareMagAlignedMsb(BigInteger.FIVE)
                return applyRounding(BigInteger.ZERO, positive, cmpHalf, mode) to false
            }
            val (q, hasRem, cmpHalf) = value.splitByTenPow(drop.toInt())
            if (!hasRem) return q to true
            return applyRounding(q, positive, cmpHalf, mode) to false
        }

        private fun divideAndRoundScaledDenWithExact(
            dividend: BigInteger,
            divisor: BigInteger,
            drop: Long,
            mode: RoundingMode
        ): Pair<BigInteger, Boolean> {
            if (dividend.isZero()) return BigInteger.ZERO to true
            val maxLimbs = (drop / BigInteger.BASE_DIGITS.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            val (trimmedA, skipped) = dividend.stripTrailingZeroLimbs(maxLimbs)
            val remDrop = drop - skipped.toLong()
            if (remDrop == 0L) return divideAndRoundWithExact(trimmedA, divisor, mode)
            if (divisor.isUnitMagnitude()) {
                val signedA = if (divisor.signum() < 0) -trimmedA else trimmedA
                return divideByTenPowAndRoundWithExact(signedA, remDrop, mode)
            }
            val positiveResult = (trimmedA.signum() >= 0) == (divisor.signum() >= 0)
            val pa = trimmedA.decimalDigitCount().toLong()
            val pb = divisor.decimalDigitCount().toLong()
            if (remDrop >= pa - pb + 1L) {
                // Exact quotient magnitude is strictly in (0, 1).
                val twoA = trimmedA.doubleMagUnchecked()
                val pa2 = twoA.decimalDigitCount().toLong()
                val denDigits = pb + remDrop
                val cmpHalf = if (pa2 != denDigits) pa2.compareTo(denDigits) else twoA.compareMagAlignedMsb(divisor)
                return applyRounding(BigInteger.ZERO, positiveResult, cmpHalf, mode) to false
            }
            if (pb + remDrop <= MAX_DECIMAL_DIGITS.toLong()) {
                val den = divisor * BigInteger.tenPow(remDrop.toInt())
                return divideAndRoundWithExact(trimmedA, den, mode)
            }
            // Here 0 < remDrop <= pa - pb < pa, so remDrop fits in Int and we can split trimmedA at 10^remDrop.
            val (q0, r0NonZero, r0CmpHalf) = trimmedA.abs().splitByTenPow(remDrop.toInt())
            val dAbs = divisor.abs()
            val (qAbs, r1) = q0.divideAndRemainder(dAbs)
            val q = if (qAbs.isZero() || positiveResult) qAbs else -qAbs
            if (r1.isZero() && !r0NonZero) return q to true
            val twoR1 = r1.doubleMagUnchecked()
            val cmp = twoR1.compareTo(dAbs)
            val cmpHalf = when {
                cmp > 0 -> 1
                cmp == 0 -> if (r0NonZero) 1 else 0
                twoR1 + BigInteger.ONE == dAbs -> r0CmpHalf
                else -> -1
            }
            return applyRounding(q, positiveResult, cmpHalf, mode) to false
        }

        private fun divideAndRound(dividend: BigInteger, divisor: BigInteger, mode: RoundingMode): BigInteger =
            divideAndRoundWithExact(dividend, divisor, mode).first

        private fun divideAndRoundWithExact(dividend: BigInteger, divisor: BigInteger, mode: RoundingMode): Pair<BigInteger, Boolean> {
            val (q, r) = dividend.divideAndRemainder(divisor)
            if (r.isZero()) return q to true
            val positiveResult = (dividend.signum() >= 0) == (divisor.signum() >= 0)
            val cmpHalf = r.compareDoubleMagTo(divisor)
            return applyRounding(q, positiveResult, cmpHalf, mode) to false
        }
    }
}

fun Int.toBigDecimal(): BigDecimal = BigDecimal.valueOf(this.toLong())
fun Long.toBigDecimal(): BigDecimal = BigDecimal.valueOf(this)
fun Double.toBigDecimal(): BigDecimal = BigDecimal.valueOf(this)
fun Float.toBigDecimal(): BigDecimal = BigDecimal(formatFloatingPointString(this.toString(), this.isFinite()))
fun String.toBigDecimal(): BigDecimal = BigDecimal(this)
fun String.toBigDecimalOrNull(): BigDecimal? = try {
    BigDecimal(this)
} catch (_: NumberFormatException) {
    null
}
