package org.jetbrains.exposed.v1.driver

import org.jetbrains.exposed.v1.core.DatabaseApi
import org.jetbrains.exposed.v1.core.DatabaseConfig
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.Version
import org.jetbrains.exposed.v1.core.statements.api.IdentifierManagerApi
import org.jetbrains.exposed.v1.core.transactions.DatabasesManagerImpl
import org.jetbrains.exposed.v1.core.transactions.TransactionManagerApi
import org.jetbrains.exposed.v1.core.transactions.TransactionManagersContainerImpl
import org.jetbrains.exposed.v1.core.vendors.DatabaseDialect
import org.jetbrains.exposed.v1.driver.spi.IsolationLevel
import org.jetbrains.exposed.v1.driver.spi.SqlDriver
import kotlin.reflect.KClass

/**
 * Pure Kotlin Multiplatform database handle backed by any [SqlDriver].
 */
class KmpDatabase internal constructor(
    val driver: SqlDriver,
    config: DatabaseConfig
) : DatabaseApi(resolvedVendor = driver.vendor, config = config) {

    override val url: String get() = driver.url
    override val vendor: String get() = driver.vendor
    override val dialect: DatabaseDialect get() = config.explicitDialect ?: driver.dialect
    override val dialectMode: String? get() = driver.dialectMode
    override val version: Version get() = driver.version
    override val fullVersion: String get() = driver.fullVersion
    override val supportsAlterTableWithAddColumn: Boolean get() = driver.supportsAlterTableWithAddColumn
    override val supportsAlterTableWithDropColumn: Boolean get() = driver.supportsAlterTableWithDropColumn
    override val supportsMultipleResultSets: Boolean get() = driver.supportsMultipleResultSets
    override val supportsSelectForUpdate: Boolean get() = driver.supportsSelectForUpdate
    override val identifierManager: IdentifierManagerApi get() = driver.identifierManager

    /**
     * Closes the underlying [SqlDriver] and unregisters this database instance.
     */
    suspend fun close() {
        KmpTransactionManager.closeAndUnregister(this)
        driver.close()
    }

    companion object {
        /**
         * Connects Exposed to the given [driver] using optional [config] and registers it
         * with [KmpTransactionManager].
         */
        fun connect(
            driver: SqlDriver,
            config: DatabaseConfig = DatabaseConfig(),
            defaultIsolation: IsolationLevel = IsolationLevel.fromCode(config.defaultIsolationLevel)
        ): KmpDatabase {
            val db = KmpDatabase(driver, config)
            val manager = KmpTransactionManager(db, defaultIsolation)
            KmpTransactionManager.register(db, manager)
            return db
        }
    }
}

@OptIn(InternalApi::class)
internal object KmpDatabasesManager : DatabasesManagerImpl<KmpDatabase>()

@OptIn(InternalApi::class)
internal object KmpTransactionManagersContainer : TransactionManagersContainerImpl<KmpDatabase>(KmpDatabasesManager) {
    override fun transactionClass(): KClass<out Transaction> = KmpTransaction::class
}

/**
 * Transaction manager for [KmpDatabase] instances.
 */
class KmpTransactionManager(
    val db: KmpDatabase,
    var defaultIsolationLevel: Int = IsolationLevel.READ_COMMITTED.code,
    override var defaultReadOnly: Boolean = db.config.defaultReadOnly,
    override var defaultMaxAttempts: Int = db.config.defaultMaxAttempts,
    override var defaultMinRetryDelay: Long = db.config.defaultMinRetryDelay,
    override var defaultMaxRetryDelay: Long = db.config.defaultMaxRetryDelay,
) : TransactionManagerApi {

    constructor(db: KmpDatabase, isolationLevel: IsolationLevel) : this(
        db = db,
        defaultIsolationLevel = isolationLevel.code
    )

    companion object {
        @OptIn(InternalApi::class)
        var defaultDatabase: KmpDatabase?
            get() = KmpDatabasesManager.getDefaultDatabase()
            set(value) {
                KmpDatabasesManager.setDefaultDatabase(value)
            }

        @OptIn(InternalApi::class)
        fun primaryDatabase(): KmpDatabase? = KmpDatabasesManager.getPrimaryDatabase()

        @OptIn(InternalApi::class)
        fun managerFor(db: KmpDatabase): KmpTransactionManager =
            KmpTransactionManagersContainer.getTransactionManager(db) as? KmpTransactionManager
                ?: error("Database $db is not registered with KmpTransactionManager")

        @OptIn(InternalApi::class)
        fun currentManager(): KmpTransactionManager =
            KmpTransactionManagersContainer.getCurrentTransactionManager() as KmpTransactionManager

        @OptIn(InternalApi::class)
        fun register(db: KmpDatabase, manager: KmpTransactionManager) {
            KmpTransactionManagersContainer.registerDatabaseManager(db, manager)
        }

        @OptIn(InternalApi::class)
        fun closeAndUnregister(db: KmpDatabase) {
            KmpTransactionManagersContainer.closeAndUnregisterDatabase(db)
        }
    }
}
