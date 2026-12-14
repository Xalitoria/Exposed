package org.jetbrains.exposed.v1.json

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.driver.*
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import kotlin.test.Test
import kotlin.test.assertEquals

class JsonColumnKmpTest {
    @Serializable
    data class ItemMetadata(val enchantment: String, val level: Int, val tags: List<String>)

    object Items : IntIdTable("items") {
        val name = varchar("name", 64)
        val meta = json<ItemMetadata>("meta", Json)
    }

    @Test
    fun testJsonSerializationRoundTrip() = runTest {
        val driver = SqliteDriver(":memory:")
        val db = KmpDatabase.connect(driver)
        try {
            val expected = ItemMetadata("Sharpness", 5, listOf("weapon", "legendary"))
            suspendTransaction(db) {
                SchemaUtils.create(Items)
                Items.insert {
                    it[name] = "Diamond Sword"
                    it[meta] = expected
                }
            }
            suspendTransaction(db) {
                val row = Items.selectAll().single()
                assertEquals("Diamond Sword", row[Items.name])
                assertEquals(expected, row[Items.meta])
            }
        } finally {
            db.close()
        }
    }
}
