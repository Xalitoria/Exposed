package org.jetbrains.exposed.v1.json

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import kotlin.test.*

class AuditRemediationJsonTest {

    @Serializable
    data class Profile(val title: String, val bio: String)

    object Profiles : IntIdTable("audit_profiles") {
        val data = json<Profile>("data", Json)
        val bin = jsonb<Profile>("bin", Json).nullable()
    }

    @OptIn(InternalApi::class)
    @Test
    fun testJsonSqlLiteralEscapingCloneAndCastToJson() {
        val payload = Profile("O'Reilly", "path\\to\\file")

        // H31: Single quotes escaped on PostgreSQL; both backslash & quotes escaped on MySQL
        withDialect(PostgreSQLDialect()) {
            val sqlLit = Profiles.data.columnType.valueToString(payload)
            assertTrue(sqlLit.contains("O''Reilly"))
        }
        withDialect(MysqlDialect()) {
            val sqlLit = Profiles.data.columnType.valueToString(payload)
            assertTrue(sqlLit.contains("O''Reilly"))
            assertTrue(sqlLit.contains("\\\\"))
        }

        // H31: clone() preserves concrete JsonColumnType & JsonBColumnType
        assertTrue(Profiles.data.columnType.clone() is JsonColumnType<*>)
        assertTrue(Profiles.bin.columnType.clone() is JsonBColumnType<*>)

        // H31: castToJson() on nullable JsonBColumnType creates non-binary JsonColumnType preserving nullable
        val casted = Profiles.bin.castToJson()
        val castedType = casted.columnType as JsonColumnType<*>
        assertFalse(castedType.usesBinaryFormat)
        assertTrue(castedType.nullable)
    }

    @Test
    fun testJsonExtractNullSafetyAndQuotesRoundTrip() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            val profile = Profile("O'Reilly's Guide", "Line 1")
            suspendTransaction(db) {
                SchemaUtils.create(Profiles)
                Profiles.insert {
                    it[data] = profile
                    it[bin] = null
                }
            }
            suspendTransaction(db) {
                val missingField = Profiles.data.extract<String>(".missing_key")
                val titleField = Profiles.data.extract<String>(".title")
                val row = Profiles.select(Profiles.data, titleField, missingField).single()
                assertEquals(profile, row[Profiles.data])
                assertEquals("O'Reilly's Guide", row[titleField])
                // H31: Missing JSON path must return null without throwing NPE
                assertNull(row[missingField])
            }
        } finally {
            db.close()
        }
    }
}
