package org.jetbrains.exposed.v1.core

import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.dao.id.UuidTable
import org.jetbrains.exposed.v1.core.decimal.BigDecimal
import org.jetbrains.exposed.v1.core.statements.api.ExposedBlob
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class CoreSqlDslTest {
    enum class Status { ACTIVE, INACTIVE, ARCHIVED }

    object Players : IntIdTable("players") {
        val uuid = uuid("player_uuid").autoGenerate()
        val name = varchar("name", 64)
        val balance = decimal("balance", 12, 2)
        val status = enumerationByName<Status>("status", 16)
        val statusOrd = enumeration<Status>("status_ord")
        val skin = blob("skin").nullable()
    }

    object Inventory : UuidTable("inventory") {
        val ownerId = reference("owner_id", Players).nullable()
        val itemCount = integer("item_count").default(1)
    }

    @Test
    fun testTableMetadataAndColumnCloning() {
        assertEquals("players", Players.tableName)
        assertEquals("inventory", Inventory.tableName)
        assertFalse(Players.id.columnType.nullable)
        assertTrue(Inventory.ownerId.columnType.nullable)
        // Ensure cloning the referenced column type for nullable FK did not mutate Players.id
        assertFalse(Players.id.columnType.nullable)
    }

    @Test
    fun testEnumColumnConversions() {
        val byName = Players.status.columnType
        assertEquals("ACTIVE", byName.valueToDB(Status.ACTIVE))
        assertEquals(Status.ARCHIVED, byName.valueFromDB("ARCHIVED"))

        val byOrd = Players.statusOrd.columnType
        assertEquals(1, byOrd.valueToDB(Status.INACTIVE))
        assertEquals(Status.INACTIVE, byOrd.valueFromDB(1))
    }

    @Test
    fun testDecimalAndBlobAndUuid() {
        val decType = Players.balance.columnType
        assertEquals(BigDecimal("42.50"), decType.valueFromDB("42.5"))
        assertEquals(BigDecimal("10.00"), decType.valueFromDB(10))

        val blob = ExposedBlob(byteArrayOf(0x0A, 0xFF.toByte(), 0x10))
        assertEquals("0aff10", blob.hexString())
        assertEquals(blob, ExposedBlob(byteArrayOf(0x0A, 0xFF.toByte(), 0x10)))
        assertNotEquals(blob, ExposedBlob(byteArrayOf(0x00)))

        val id = Uuid.random()
        assertEquals(id, Players.uuid.columnType.valueFromDB(id.toString()))
        assertEquals(id, Players.uuid.columnType.valueFromDB(id.toByteArray()))
    }

    @Test
    fun testVersionParsing() {
        val v = Version.from("3.54.1")
        assertTrue(v.covers("3.54.0"))
        assertTrue(v.covers(3, 54, 1))
        assertFalse(v.covers(3, 55, 0))
    }
}
