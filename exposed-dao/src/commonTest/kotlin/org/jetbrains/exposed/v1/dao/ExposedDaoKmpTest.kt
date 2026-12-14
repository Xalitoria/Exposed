package org.jetbrains.exposed.v1.dao

import kotlinx.coroutines.test.runTest
import org.jetbrains.exposed.v1.core.dao.id.EntityID
import org.jetbrains.exposed.v1.core.dao.id.IntIdTable
import org.jetbrains.exposed.v1.core.dao.id.UuidTable
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.driver.KmpDatabase
import org.jetbrains.exposed.v1.driver.SchemaUtils
import org.jetbrains.exposed.v1.driver.sqlite.SqliteDriver
import org.jetbrains.exposed.v1.driver.suspendTransaction
import kotlin.test.*
import kotlin.uuid.Uuid

class ExposedDaoKmpTest {

    object Worlds : IntIdTable("worlds") {
        val name = varchar("name", 64)
        val seed = long("seed")
    }

    object Players : UuidTable("dao_players") {
        val name = varchar("name", 64)
        val level = integer("level")
        val worldId = reference("world_id", Worlds)
    }

    class World(id: EntityID<Int>) : IntEntity(id) {
        companion object : IntEntityClass<World>(Worlds, ::World)

        var name by Worlds.name
        var seed by Worlds.seed

        suspend fun players(): List<Player> = referrers(Player, Players.worldId)
    }

    class Player(id: EntityID<Uuid>) : UuidEntity(id) {
        companion object : UuidEntityClass<Player>(Players, ::Player)

        var name by Players.name
        var level by Players.level
        var worldId by Players.worldId

        suspend fun world(): World = referenced(World, Players.worldId)
    }

    @Test
    fun testDaoCrudRelationshipsAndCache() = runTest {
        val db = KmpDatabase.connect(SqliteDriver(":memory:"))
        try {
            var overworldId = 0
            lateinit var steveId: Uuid

            suspendTransaction(db) {
                SchemaUtils.create(Worlds, Players)

                val overworld = World.new {
                    name = "Overworld"
                    seed = 123456789L
                }
                overworldId = overworld.id.value

                val steve = Player.new {
                    name = "Steve"
                    level = 10
                    worldId = overworld.id
                }
                steveId = steve.id.value

                Player.new {
                    name = "Alex"
                    level = 25
                    worldId = overworld.id
                }

                // Identity map cache check within same transaction
                assertSame(overworld, World.findById(overworldId))
            }

            suspendTransaction(db) {
                val loadedWorld = World.findById(overworldId)
                assertNotNull(loadedWorld)
                assertEquals("Overworld", loadedWorld.name)
                assertEquals(123456789L, loadedWorld.seed)

                val worldPlayers = loadedWorld.players()
                assertEquals(2, worldPlayers.size)

                val highLevel = Player.find { Players.level greaterEq 20 }
                assertEquals(listOf("Alex"), highLevel.map { it.name })

                // Update via findByIdAndUpdate
                val updated = Player.findByIdAndUpdate(steveId) {
                    it.level = 30
                }
                assertNotNull(updated)
                assertEquals(30, updated.level)
                assertEquals("Overworld", updated.world().name)

                // Mutate + flushEntityCache
                loadedWorld.name = "Overworld Prime"
                flushEntityCache()
            }

            suspendTransaction(db) {
                val world = World.findById(overworldId)!!
                assertEquals("Overworld Prime", world.name)

                val steve = Player.findById(steveId)!!
                assertEquals(30, steve.level)

                steve.delete()
                assertNull(Player.findById(steveId))
                assertEquals(1L, Player.count())
            }
        } finally {
            db.close()
        }
    }
}
