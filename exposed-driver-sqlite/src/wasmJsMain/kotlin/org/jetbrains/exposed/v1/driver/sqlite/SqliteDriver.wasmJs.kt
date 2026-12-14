package org.jetbrains.exposed.v1.driver.sqlite

import org.jetbrains.exposed.v1.driver.spi.SqlDriver

actual class SqliteDriver actual constructor(
    config: SqliteDriverConfig
) : SqlDriver by BridgedSqliteDriver(config)
