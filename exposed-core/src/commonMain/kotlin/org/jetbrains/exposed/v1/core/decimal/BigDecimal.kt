package org.jetbrains.exposed.v1.core.decimal

import kotlin.math.abs
import kotlin.math.max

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
) : Comparable<BigInteger> {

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
        val resSign = if (this.sign == other.sign) 1 else -1
        return BigInteger(resSign, mulMag(this.limbs, other.limbs))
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

    fun pow(exponent: Int): BigInteger {
        require(exponent >= 0) { "Negative exponent: $exponent" }
        if (exponent == 0) return ONE
        if (this.sign == 0) return ZERO
        var base = this
        var exp = exponent
        var result = ONE
        while (exp > 0) {
            if ((exp and 1) != 0) result *= base
            exp = exp ushr 1
            if (exp > 0) base *= base
        }
        return result
    }

    fun toLong(): Long {
        if (sign == 0) return 0L
        var acc = 0L
        for (i in limbs.lastIndex downTo 0) {
            acc = acc * BASE + limbs[i]
        }
        return if (sign < 0) -acc else acc
    }

    fun toInt(): Int = toLong().toInt()

    fun toDouble(): Double = toString().toDouble()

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
        private const val BASE_LONG = 1_000_000_000L
        private const val BASE_DIGITS = 9

        val ZERO = BigInteger(0, IntArray(0))
        val ONE = BigInteger(1, intArrayOf(1))
        val TWO = BigInteger(1, intArrayOf(2))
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
            var pos = 0
            var sign = 1
            when (s[0]) {
                '-' -> {
                    sign = -1
                    pos = 1
                }
                '+' -> pos = 1
            }
            if (pos >= s.length) throw NumberFormatException("Invalid BigInteger: $text")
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
                    val ch = s[i]
                    if (ch !in '0'..'9') throw NumberFormatException("Invalid digit '$ch' in BigInteger: $text")
                    v = v * 10 + (ch - '0')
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

        // Base-10^9 long division with binary search per quotient limb (clean, exact, fast)
        private fun divRemMag(a: IntArray, b: IntArray): Pair<IntArray, IntArray> {
            if (b.size == 1) return divRemByInt(a, b[0])
            val q = IntArray(a.size - b.size + 1)
            var rem = IntArray(0)
            for (i in a.lastIndex downTo 0) {
                // rem = rem * BASE + a[i]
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
                // Binary search digit in [1, BASE - 1]
                var lo = 1
                var hi = BASE - 1
                // Tight estimate from top limbs
                if (rem.size == b.size) {
                    hi = (rem.last().toLong() / b.last().toLong()).toInt().coerceAtMost(BASE - 1)
                    lo = (rem.last().toLong() / (b.last().toLong() + 1L)).toInt().coerceAtLeast(1)
                } else if (rem.size == b.size + 1) {
                    val top2 = rem[rem.lastIndex].toLong() * BASE_LONG + rem[rem.lastIndex - 1].toLong()
                    hi = (top2 / b.last().toLong()).toInt().coerceAtMost(BASE - 1)
                    lo = (top2 / (b.last().toLong() + 1L)).toInt().coerceAtLeast(1)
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

    constructor(value: Double) : this(value.toString())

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
        return if (newScale > scaleVal) {
            val factor = BigInteger.tenPow(newScale - scaleVal)
            BigDecimal(unscaledVal * factor, newScale)
        } else {
            val drop = scaleVal - newScale
            val factor = BigInteger.tenPow(drop)
            val rounded = divideAndRound(unscaledVal, factor, roundingMode)
            BigDecimal(rounded, newScale)
        }
    }

    fun stripTrailingZeros(): BigDecimal {
        if (unscaledVal.isZero()) return ZERO
        var u = unscaledVal
        var s = scaleVal
        while (!u.isZero()) {
            val (q, r) = u.divideAndRemainder(BigInteger.TEN)
            if (r.isZero()) {
                u = q
                s--
            } else {
                break
            }
        }
        return BigDecimal(u, s)
    }

    operator fun plus(other: BigDecimal): BigDecimal {
        val targetScale = max(this.scaleVal, other.scaleVal)
        val a = this.rescaleUp(targetScale)
        val b = other.rescaleUp(targetScale)
        return BigDecimal(a + b, targetScale)
    }

    operator fun minus(other: BigDecimal): BigDecimal = this + (-other)

    operator fun times(other: BigDecimal): BigDecimal {
        return BigDecimal(this.unscaledVal * other.unscaledVal, this.scaleVal + other.scaleVal)
    }

    operator fun div(other: BigDecimal): BigDecimal {
        return divide(other, max(this.scaleVal, other.scaleVal), RoundingMode.HALF_EVEN)
    }

    fun divide(divisor: BigDecimal, scale: Int, roundingMode: RoundingMode = RoundingMode.HALF_UP): BigDecimal {
        if (divisor.unscaledVal.isZero()) throw ArithmeticException("Division by zero")
        val shift = scale - this.scaleVal + divisor.scaleVal
        val (num, den) = if (shift >= 0) {
            (this.unscaledVal * BigInteger.tenPow(shift)) to divisor.unscaledVal
        } else {
            this.unscaledVal to (divisor.unscaledVal * BigInteger.tenPow(-shift))
        }
        val q = divideAndRound(num, den, roundingMode)
        return BigDecimal(q, scale)
    }

    fun divide(divisor: BigDecimal, mc: MathContext): BigDecimal {
        if (divisor.unscaledVal.isZero()) throw ArithmeticException("Division by zero")
        if (this.unscaledVal.isZero()) return ZERO
        if (mc.precision == 0) {
            val preferredScale = this.scaleVal - divisor.scaleVal
            return divide(divisor, max(preferredScale, 0), mc.roundingMode)
        }
        // Compute with enough extra digits to obtain mc.precision significant digits
        val thisDigits = this.unscaledVal.decimalDigitCount()
        val divDigits = divisor.unscaledVal.decimalDigitCount()
        val scaleForPrecision = mc.precision - (thisDigits - divDigits) + (this.scaleVal - divisor.scaleVal) + 1
        val raw = divide(divisor, scaleForPrecision, mc.roundingMode)
        return raw.round(mc)
    }

    fun round(mc: MathContext): BigDecimal {
        if (mc.precision == 0 || unscaledVal.isZero()) return this
        val digits = precision()
        if (digits <= mc.precision) return this
        val drop = digits - mc.precision
        val rounded = divideAndRound(unscaledVal, BigInteger.tenPow(drop), mc.roundingMode)
        return BigDecimal(rounded, scaleVal - drop)
    }

    operator fun rem(other: BigDecimal): BigDecimal {
        if (other.unscaledVal.isZero()) throw ArithmeticException("Division by zero")
        val targetScale = max(this.scaleVal, other.scaleVal)
        val a = this.rescaleUp(targetScale)
        val b = other.rescaleUp(targetScale)
        return BigDecimal(a % b, targetScale)
    }

    fun toPlainString(): String {
        if (unscaledVal.isZero()) {
            return if (scaleVal <= 0) "0" else "0." + "0".repeat(scaleVal)
        }
        val negative = unscaledVal.signum() < 0
        val digits = unscaledVal.abs().toString()
        val body = when {
            scaleVal == 0 -> digits
            scaleVal < 0 -> digits + "0".repeat(-scaleVal)
            digits.length <= scaleVal -> "0." + "0".repeat(scaleVal - digits.length) + digits
            else -> {
                val split = digits.length - scaleVal
                digits.substring(0, split) + "." + digits.substring(split)
            }
        }
        return if (negative) "-$body" else body
    }

    override fun toString(): String = toPlainString()

    override fun toDouble(): Double = toPlainString().toDouble()

    override fun toFloat(): Float = toPlainString().toFloat()

    override fun toLong(): Long = setScale(0, RoundingMode.DOWN).unscaledVal.toLong()

    override fun toInt(): Int = toLong().toInt()

    override fun toShort(): Short = toLong().toShort()

    override fun toByte(): Byte = toLong().toByte()

    override fun compareTo(other: BigDecimal): Int {
        if (this.signum() != other.signum()) return this.signum().compareTo(other.signum())
        if (this.signum() == 0) return 0
        val targetScale = max(this.scaleVal, other.scaleVal)
        return this.rescaleUp(targetScale).compareTo(other.rescaleUp(targetScale))
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BigDecimal) return false
        return scaleVal == other.scaleVal && unscaledVal == other.unscaledVal
    }

    override fun hashCode(): Int = 31 * unscaledVal.hashCode() + scaleVal

    private fun rescaleUp(targetScale: Int): BigInteger {
        return if (targetScale == scaleVal) {
            unscaledVal
        } else {
            unscaledVal * BigInteger.tenPow(targetScale - scaleVal)
        }
    }

    companion object {
        val ZERO = BigDecimal(BigInteger.ZERO, 0)
        val ONE = BigDecimal(BigInteger.ONE, 0)
        val TEN = BigDecimal(BigInteger.TEN, 0)

        fun valueOf(value: Long): BigDecimal = BigDecimal(BigInteger.valueOf(value), 0)

        fun valueOf(unscaledVal: Long, scale: Int): BigDecimal = BigDecimal(BigInteger.valueOf(unscaledVal), scale)

        fun valueOf(value: Double): BigDecimal = BigDecimal(value.toString())

        fun parse(value: String): BigDecimal = BigDecimal(value)

        private fun parseParts(raw: String): Pair<BigInteger, Int> {
            val s = raw.trim()
            if (s.isEmpty()) throw NumberFormatException("Empty BigDecimal string")
            val expIdx = s.indexOfAny(charArrayOf('e', 'E'))
            val mantissa = if (expIdx >= 0) s.substring(0, expIdx) else s
            val exp = if (expIdx >= 0) s.substring(expIdx + 1).toInt() else 0

            val dotIdx = mantissa.indexOf('.')
            val (digitsStr, fracLen) = if (dotIdx >= 0) {
                val intPart = mantissa.substring(0, dotIdx)
                val fracPart = mantissa.substring(dotIdx + 1)
                if (fracPart.contains('.')) throw NumberFormatException("Invalid BigDecimal: $raw")
                (intPart + fracPart) to fracPart.length
            } else {
                mantissa to 0
            }

            val unscaled = BigInteger.parse(digitsStr)
            val scale = fracLen - exp
            return unscaled to scale
        }

        private fun divideAndRound(dividend: BigInteger, divisor: BigInteger, mode: RoundingMode): BigInteger {
            val (q, r) = dividend.divideAndRemainder(divisor)
            if (r.isZero()) return q
            val positiveResult = (dividend.signum() >= 0) == (divisor.signum() >= 0)
            val increment = when (mode) {
                RoundingMode.UNNECESSARY -> throw ArithmeticException("Rounding necessary")
                RoundingMode.DOWN -> false
                RoundingMode.UP -> true
                RoundingMode.CEILING -> positiveResult
                RoundingMode.FLOOR -> !positiveResult
                RoundingMode.HALF_UP, RoundingMode.HALF_DOWN, RoundingMode.HALF_EVEN -> {
                    val cmp = (r.abs() * BigInteger.TWO).compareTo(divisor.abs())
                    when {
                        cmp > 0 -> true
                        cmp < 0 -> false
                        mode == RoundingMode.HALF_UP -> true
                        mode == RoundingMode.HALF_DOWN -> false
                        else -> (q.abs() % BigInteger.TWO) != BigInteger.ZERO
                    }
                }
            }
            if (!increment) return q
            return if (positiveResult) q + BigInteger.ONE else q - BigInteger.ONE
        }
    }
}

fun Int.toBigDecimal(): BigDecimal = BigDecimal.valueOf(this.toLong())
fun Long.toBigDecimal(): BigDecimal = BigDecimal.valueOf(this)
fun Double.toBigDecimal(): BigDecimal = BigDecimal.valueOf(this)
fun Float.toBigDecimal(): BigDecimal = BigDecimal(this.toString())
fun String.toBigDecimal(): BigDecimal = BigDecimal(this)
fun String.toBigDecimalOrNull(): BigDecimal? = try {
    BigDecimal(this)
} catch (_: NumberFormatException) {
    null
}
