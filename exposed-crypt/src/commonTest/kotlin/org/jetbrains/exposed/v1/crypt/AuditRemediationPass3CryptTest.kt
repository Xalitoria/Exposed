package org.jetbrains.exposed.v1.crypt

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.*

@OptIn(ExperimentalEncodingApi::class)
class AuditRemediationPass3CryptTest {

    @Test
    fun testPbkdf2MatchesRejectsOversizedNonCanonicalIterationsAndBadBase64() {
        val hasher = Pbkdf2Hasher(iterations = 10_000)
        val valid = hasher.hash("correct-horse")
        assertTrue(hasher.matches("correct-horse", valid.encodedValue))
        assertFalse(hasher.matches("wrong-horse", valid.encodedValue))

        val okSalt = Base64.encode(ByteArray(16) { it.toByte() })
        val okHash = Base64.encode(ByteArray(32) { (it + 1).toByte() })

        // P3-L38: Oversized input with many delimiters must be rejected before splitting
        assertFalse(hasher.matches("pw", "$".repeat(100_000)))
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$10000\$${"A".repeat(10_000)}\$$okHash"))

        // P3-L38: Non-canonical iteration counts (leading '+', '-', '0', whitespace) must be rejected
        val parts = valid.encodedValue.split('$')
        assertEquals(4, parts.size)
        for (badIter in listOf("+10000", "-10000", "010000", " 10000", "10000 ", "")) {
            assertFalse(
                hasher.matches("correct-horse", "pbkdf2_sha256\$$badIter\$${parts[2]}\$${parts[3]}"),
                "Expected iteration string '$badIter' to be rejected"
            )
        }

        // P3-L38: Invalid Base64 and extra trailing delimiters return false without throwing
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$10000\$***invalid***\$$okHash"))
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$10000\$$okSalt\$***invalid***"))
        assertFalse(hasher.matches("pw", "pbkdf2_sha256\$10000\$$okSalt\$$okHash\$extra"))
        assertFalse(hasher.matches("pw", "pbkdf2_sha512\$10000\$$okSalt\$$okHash"))
    }

    @Test
    fun testMaxVerifyIterationsDefaultPbeIterationsAndConstantTimeHashedEquals() {
        // P3-L39: DEFAULT_PBE_ITERATIONS aligned with OWASP 2023+ guidance (600,000)
        assertEquals(600_000, Algorithms.DEFAULT_PBE_ITERATIONS)

        // P3-L39: maxVerifyIterations defaults to configured iterations and bounds verification cost
        val lowHasher = Pbkdf2Hasher(iterations = 10_000)
        val higherHasher = Pbkdf2Hasher(iterations = 12_000)
        val higherHash = higherHasher.hash("secret")

        assertFalse(
            lowHasher.matches("secret", higherHash.encodedValue),
            "Default maxVerifyIterations should equal iterations (10_000) and reject 12_000-iteration hash"
        )
        // Must reject 2M-iteration hash immediately without computing it
        val okSalt = Base64.encode(ByteArray(16))
        val okHash = Base64.encode(ByteArray(32))
        assertFalse(lowHasher.matches("secret", "pbkdf2_sha256\$2000000\$$okSalt\$$okHash"))

        val migratingHasher = Pbkdf2Hasher(iterations = 10_000, maxVerifyIterations = 12_000)
        assertTrue(migratingHasher.matches("secret", higherHash.encodedValue))
        assertFalse(migratingHasher.matches("wrong", higherHash.encodedValue))

        assertFailsWith<IllegalArgumentException> {
            Pbkdf2Hasher(iterations = 12_000, maxVerifyIterations = 10_000)
        }
        assertFailsWith<IllegalArgumentException> {
            Pbkdf2Hasher(iterations = 10_000, maxVerifyIterations = Pbkdf2Hasher.MAX_ITERATIONS + 1)
        }

        // P3-L39: Hashed.equals and KmpCrypto.constantTimeEquals(String, String)
        val h1 = Hashed(lowHasher, higherHash.encodedValue)
        val h2 = Hashed(higherHasher, higherHash.encodedValue)
        val hDiff = Hashed(lowHasher, higherHash.encodedValue.dropLast(1) + if (higherHash.encodedValue.endsWith("A")) "B" else "A")
        val hShort = Hashed(lowHasher, "short")
        val hEmpty1 = Hashed(lowHasher, "")
        val hEmpty2 = Hashed(lowHasher, "")

        assertEquals(h1, h1)
        assertEquals(h1, h2)
        assertEquals(h1.hashCode(), h2.hashCode())
        assertNotEquals(h1, hDiff)
        assertNotEquals(h1, hShort)
        assertEquals(hEmpty1, hEmpty2)
        assertFalse(h1.equals("not-a-hashed"))
        assertFalse(h1.equals(null))
        assertTrue(KmpCrypto.constantTimeEquals("abc", "abc"))
        assertFalse(KmpCrypto.constantTimeEquals("abc", "abd"))
        assertFalse(KmpCrypto.constantTimeEquals("abc", "abcd"))
        assertFalse(KmpCrypto.constantTimeEquals("abcd", "abc"))
        assertTrue(KmpCrypto.constantTimeEquals("", ""))
    }
}
