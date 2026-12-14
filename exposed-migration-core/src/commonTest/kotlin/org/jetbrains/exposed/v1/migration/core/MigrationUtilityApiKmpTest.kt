package org.jetbrains.exposed.v1.migration.core

import kotlin.test.Test
import kotlin.test.assertEquals

class MigrationUtilityApiKmpTest {
    private object Helper : MigrationUtilityApi()

    @Test
    fun testFormatMigrationScript() {
        val script = with(Helper) {
            listOf(
                "CREATE TABLE users (id INT PRIMARY KEY)",
                "   ",
                "ALTER TABLE users ADD COLUMN name TEXT;"
            ).formatMigrationScript()
        }
        assertEquals(
            "CREATE TABLE users (id INT PRIMARY KEY);\nALTER TABLE users ADD COLUMN name TEXT;\n",
            script
        )
    }
}
