package org.jetbrains.exposed.v1.driver.sqlite

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AuditRemediationPass3SqliteJvmTest {

    @Test
    fun testJvmRejectsDangerousXerialPragmasEvenWhenAllowUriIsTrue() {
        val forbidden = listOf(
            "file::memory:?enable_load_extension=true",
            "file::memory:?ENABLE_LOAD_EXTENSION=true",
            "file::memory:?Enable_Load_Extension=1",
            "file::memory:?%65nable_load_extension=true",
            "file::memory:?%45nable_load_extension=true",
            "file::memory:?cache=shared&enable_load_extension=true#frag",
            "file::memory:?cache=shared#frag&enable_load_extension=true",
            "file::memory:?%20enable_load_extension%20=true",
            ":memory:?enable_load_extension=true",
            "file::memory:?open_mode=65",
            "file::memory:?OPEN_MODE=65",
            "file::memory:?%6fpen_mode=65",
            "file::memory:?temp_store_directory=/tmp",
            "file::memory:?TEMP_STORE_DIRECTORY=/tmp",
            "file::memory:?%74emp_store_directory=/tmp",
            "file::memory:?enable_load_extension#frag"
        )
        for (path in forbidden) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for: $path") {
                SqliteDriver(SqliteDriverConfig(path = path, allowUri = true))
            }
        }

        assertFailsWith<IllegalArgumentException> {
            SqliteDriver(SqliteDriverConfig("app.db?enable_load_extension=true", allowUri = false))
        }
        assertFailsWith<IllegalArgumentException> {
            SqliteDriver(SqliteDriverConfig("  :resource:foo.db", allowUri = true))
        }
    }

    @Test
    fun testJvmAllowsBenignUriParamsAndRespectsZeroBusyTimeout() = runTest {
        val benign = SqliteDriver(SqliteDriverConfig("file::memory:?cache=shared#section", allowUri = true))
        benign.close()

        val driver = SqliteDriver(SqliteDriverConfig(":memory:", busyTimeoutMs = 0))
        try {
            val conn = driver.openConnection()
            try {
                val stmt = conn.prepareStatement("PRAGMA busy_timeout")
                val values = mutableListOf<Long>()
                stmt.executeQuery().use { res ->
                    res.mapRows { it.getObject(1, Long::class) ?: -1L }.collect { v -> if (v != null) values.add(v) }
                }
                stmt.close()
                assertEquals(listOf(0L), values)
            } finally {
                driver.releaseConnection(conn)
            }
        } finally {
            driver.close()
        }
    }
}
