package org.jetbrains.exposed.v1.json

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ColumnTransformer
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.QueryParameter
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.vendors.MysqlDialect
import org.jetbrains.exposed.v1.core.vendors.PostgreSQLDialect
import org.jetbrains.exposed.v1.core.vendors.withDialect
import kotlin.test.*

class AuditRemediationPass2JsonTest {

    @Serializable
    data class Source(val a: Int)

    @Serializable
    data class Target(val b: String)

    object Docs : Table("p2_docs") {
        val textCol = varchar("text_col", 128)
        val src = json<Source>("src", Json)
        val srcNullable = json<Source>("src_null", Json).nullable()
        val tgt = json<Target>("tgt", Json)
        val strJson = json<String>("str_json", Json)
        val transformed = json<Source>("transformed", Json).transform(
            object : ColumnTransformer<Source, Int> {
                override fun wrap(value: Source): Int = value.a
                override fun unwrap(value: Int): Source = Source(value)
            }
        )
        val binCastTrue = jsonb<Source>("bin_t", Json, castToJsonFormat = true)
        val binCastFalse = jsonb<Source>("bin_f", Json, castToJsonFormat = false)
    }

    @Test
    fun testCastToJsonUsesTargetSerializerAndPreservesNullability() {
        val casted = Docs.src.castToJson<Target>()
        val castedType = assertIs<JsonColumnType<*>>(casted.columnType)
        assertFalse(castedType.nullable)
        val decoded = castedType.valueFromDB("""{"b":"ok"}""")
        assertEquals(Target("ok"), decoded)

        val castedNullable = Docs.srcNullable.castToJson<Target>()
        assertTrue(castedNullable.columnType.nullable)
    }

    @Test
    fun testExtractRejectsNonJsonAndAcceptsTransformedJson() {
        assertFailsWith<IllegalArgumentException> {
            Docs.textCol.extract<String>(".a")
        }
        assertFailsWith<IllegalArgumentException> {
            Extract<String?>(Docs.textCol, ".a", toScalar = true, jsonType = Docs.textCol.columnType, columnType = Docs.textCol.columnType)
        }
        // Transformed JSON column and plain JSON column succeed
        val extracted = Docs.transformed.extract<Int>(".a")
        assertTrue(extracted.columnType.nullable)
        assertNotNull(Docs.src.extract<Source>(".nested", toScalar = false))
    }

    @OptIn(InternalApi::class)
    @Test
    fun testEscapeJsonSqlLiteralRejectsNulAndEscapesByDialect() {
        val ct = assertIs<JsonColumnType<*>>(Docs.src.columnType)

        withDialect(PostgreSQLDialect()) {
            assertFailsWith<IllegalArgumentException> { ct.escapeJsonSqlLiteral("{\"k\":\"a\u0000b\"}") }
            assertEquals("{\"k\":\"it''s\"}", ct.escapeJsonSqlLiteral("{\"k\":\"it's\"}"))
            // ANSI dialect does not escape backslashes or newlines
            assertEquals("{\"k\":\"a\\b\nc\"}", ct.escapeJsonSqlLiteral("{\"k\":\"a\\b\nc\"}"))
            val clean = "{\"k\":\"plain\"}"
            assertSame(clean, ct.escapeJsonSqlLiteral(clean))
        }

        withDialect(MysqlDialect()) {
            assertFailsWith<IllegalArgumentException> { ct.escapeJsonSqlLiteral("abc\u0000") }
            assertEquals("it''s\\\\a\\rb\\nc", ct.escapeJsonSqlLiteral("it's\\a\rb\nc"))
        }
    }

    @Test
    fun testJsonColumnTypeEqualsAndHashCode() {
        val srcType = Docs.src.columnType
        val tgtType = Docs.tgt.columnType
        assertEquals(srcType, srcType.clone())
        assertEquals(srcType.hashCode(), srcType.clone().hashCode())
        assertNotEquals<Any?>(srcType, tgtType)

        val nullableClone = srcType.clone().apply { nullable = true }
        assertNotEquals(srcType, nullableClone)

        val encode: (Source) -> String = { Json.encodeToString(Source.serializer(), it) }
        val decode: (String) -> Source = { Json.decodeFromString(Source.serializer(), it) }
        val bTrue = JsonBColumnType(encode, decode, castToJsonFormat = true)
        val bFalse = JsonBColumnType(encode, decode, castToJsonFormat = false)
        assertEquals(bTrue, bTrue.clone())
        assertEquals(bTrue.hashCode(), bTrue.clone().hashCode())
        assertNotEquals(bTrue, bFalse)
        assertNotEquals<Any>(Docs.binCastTrue.columnType, Docs.binCastFalse.columnType)
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun testContainsSerializesStringCandidateAsJsonString() {
        val op = Docs.strJson.contains("hello")
        val param = assertIs<QueryParameter<*>>(op.candidate)
        val colType = assertIs<JsonColumnType<*>>(param.columnType) as IColumnType<Any>
        assertEquals("\"hello\"", colType.valueToDB(param.value))
    }
}
