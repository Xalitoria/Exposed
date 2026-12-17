package org.jetbrains.exposed.v1.json

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ColumnTransformer
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryParameter
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.stringParam
import org.jetbrains.exposed.v1.core.transactions.withThreadLocalTransaction
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import org.jetbrains.exposed.v1.driver.KmpDatabase
import org.jetbrains.exposed.v1.driver.selectAll
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import org.jetbrains.exposed.v1.driver.suspendTransaction
import kotlin.test.*

class AuditRemediationPass3JsonTest {

    @Serializable
    data class Payload(val x: Int)

    private val strictJson = Json { ignoreUnknownKeys = false }
    private val lenientJson = Json { ignoreUnknownKeys = true }

    object Docs : Table("p3_json_docs") {
        val strictBin = jsonb<Payload>("strict_bin", Json { ignoreUnknownKeys = false })
        val customJson = json<Payload>(
            "custom_json",
            serialize = { """{"x":${it.x * 10}}""" },
            deserialize = { Payload(Json.decodeFromString(Payload.serializer(), it).x / 10) }
        )
        val payload = json<Payload>("payload", Json)
        val payloadNullable = json<Payload>("payload_null", Json).nullable()
        val strJson = json<String>("str_json", Json)
        val transformedBin = jsonb<Payload>("transformed_bin", Json).transform(
            object : ColumnTransformer<Payload, Int> {
                override fun wrap(value: Payload): Int = value.x
                override fun unwrap(value: Int): Payload = Payload(value)
            }
        )
        val doubleTransformedBin = jsonb<Payload>("double_transformed_bin", Json).transform(
            object : ColumnTransformer<Payload, Int> {
                override fun wrap(value: Payload): Int = value.x
                override fun unwrap(value: Int): Payload = Payload(value)
            }
        ).transform(
            object : ColumnTransformer<Int, String> {
                override fun wrap(value: Int): String = value.toString()
                override fun unwrap(value: String): Int = value.toInt()
            }
        )
    }

    @OptIn(InternalApi::class)
    @Test
    fun testTransformedJsonbUnwrapsMarkerAndEmitsSqliteJsonCast() = runTest {
        // P3-H32: nested ColumnWithTransform wrapping jsonb passes marker check and emits JSON(...) on SQLite
        assertNotNull(Docs.transformedBin.extract<Int>(".x"))
        assertNotNull(Docs.doubleTransformedBin.extract<Int>(".x"))

        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            suspendTransaction(db) {
                val sql = withThreadLocalTransaction(this) {
                    Docs.selectAll().prepareSQL(this, prepared = false)
                }
                assertTrue(sql.contains("JSON(p3_json_docs.transformed_bin)"), "Expected JSON() cast in: $sql")
                assertTrue(sql.contains("JSON(p3_json_docs.double_transformed_bin)"), "Expected JSON() cast in: $sql")
            }
        } finally {
            db.close()
        }
    }

    @OptIn(InternalApi::class)
    @Test
    fun testEscapeJsonSqlLiteralDelegatesToCoreAndEscapesSubOnMysql() {
        // P3-M30
        val ct = assertIs<JsonColumnType<*>>(Docs.payload.columnType)
        withDialect(MysqlDialect()) {
            assertEquals("a\\Zb", ct.escapeJsonSqlLiteral("a\u001ab"))
            assertEquals("it''s\\\\r\\rn\\nz\\Z", ct.escapeJsonSqlLiteral("it's\\r\rn\nz\u001a"))
            assertFailsWith<IllegalArgumentException> { ct.escapeJsonSqlLiteral("a\u0000b") }
        }
        withDialect(PostgreSQLDialect()) {
            assertEquals("a\u001ab''", ct.escapeJsonSqlLiteral("a\u001ab'"))
            assertFailsWith<IllegalArgumentException> { ct.escapeJsonSqlLiteral("a\u0000b") }
        }
    }

    @Test
    fun testContainsAcceptsMatchingTypedCandidatesAndExpressionFragments() {
        // P3-M66: matching typed values (non-null & nullable) and raw Expression fragments compile;
        // mismatched types such as Docs.payload.contains(123) are now rejected at compile time.
        assertIs<QueryParameter<*>>(Docs.strJson.contains("hello").candidate)
        assertIs<QueryParameter<*>>(Docs.payload.contains(Payload(1)).candidate)
        assertIs<QueryParameter<*>>(Docs.payloadNullable.contains(Payload(2)).candidate)
        assertIs<QueryParameter<*>>(Docs.payload.contains(stringParam("""{"x":1}""")).candidate)
    }

    @Test
    fun testCastToJsonRespectsExplicitJsonConfigAndDocumentsOneArgOverload() {
        // P3-M67: null jsonConfig preserves existing serializer/config
        val defaultCast = assertIs<JsonColumnType<*>>(Docs.strictBin.castToJson().columnType)
        assertFailsWith<SerializationException> {
            defaultCast.valueFromDB("""{"x":5,"unknown":true}""")
        }
        assertEquals(Payload(5), defaultCast.valueFromDB("""{"x":5}"""))

        // Explicit non-null jsonConfig rebuilds JsonColumnType with that config
        val lenientCast = assertIs<JsonColumnType<*>>(Docs.strictBin.castToJson(lenientJson).columnType)
        assertEquals(Payload(5), lenientCast.valueFromDB("""{"x":5,"unknown":true}"""))

        // Custom serializer preserved when jsonConfig is omitted
        @Suppress("UNCHECKED_CAST")
        val customPreserved = assertIs<JsonColumnType<*>>(Docs.customJson.castToJson().columnType) as JsonColumnType<Payload>
        assertEquals("""{"x":30}""", customPreserved.notNullValueToDB(Payload(3)))

        // 1-type-arg castToJson<T>() rebuilds using default serializer<T>() (drops custom serializer)
        @Suppress("UNCHECKED_CAST")
        val rebuiltOneArg = assertIs<JsonColumnType<*>>(Docs.customJson.castToJson<Payload>(strictJson).columnType) as JsonColumnType<Payload>
        assertEquals("""{"x":3}""", rebuiltOneArg.notNullValueToDB(Payload(3)))
    }

    @Test
    fun testValueFromDbRejectsUnexpectedNonStringNonByteArrayValues() {
        // P3-L41
        val ct = assertIs<JsonColumnType<*>>(Docs.payload.columnType)
        assertEquals(Payload(7), ct.valueFromDB("""{"x":7}"""))
        assertEquals(Payload(8), ct.valueFromDB("""{"x":8}""".encodeToByteArray()))
        assertFailsWith<IllegalStateException> { ct.valueFromDB(123) }
        assertFailsWith<IllegalStateException> { ct.valueFromDB(Payload(1)) }
        assertFailsWith<IllegalStateException> { ct.valueFromDB(Any()) }
    }
}
