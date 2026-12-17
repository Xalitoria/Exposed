package org.jetbrains.exposed.v1.core.vendors

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.transactions.currentTransaction
import org.jetbrains.exposed.v1.core.transactions.currentTransactionOrNull
import org.jetbrains.exposed.v1.exceptions.throwUnsupportedException
import org.jetbrains.exposed.v1.core.SqlTypes as Types
import kotlin.uuid.Uuid

internal object H2DataTypeProvider : DataTypeProvider() {
    override fun binaryType(): String = "VARBINARY"

    override fun uuidType(): String = "UUID"

    override fun uuidToDB(value: Uuid): Any = value

    @OptIn(InternalApi::class)
    @Suppress("MagicNumber")
    private val TIMESTAMP_BREAKING_VERSION = Version(2, 4, 240)

    override fun dateTimeType(): String {
        @OptIn(InternalApi::class)
        val currentVersion = (currentDialect as? H2Dialect)?.fullVersion
            ?: (currentTransaction().db.dialect as? H2Dialect)?.fullVersion
            ?: Version.from(currentTransaction().db.fullVersion.substringBefore('(').trim())

        return if (currentVersion.covers(TIMESTAMP_BREAKING_VERSION)) timestampType() else "DATETIME(9)"
    }

    override fun timestampType(): String = "TIMESTAMP(9)"

    override fun timestampWithTimeZoneType(): String = "TIMESTAMP(9) WITH TIME ZONE"

    override fun jsonBType(): String = "JSON"

    override fun hexToDb(hexString: String): String {
        requireValidHexString(hexString)
        return "X'$hexString'"
    }
}

internal object H2FunctionProvider : FunctionProvider() {
    private val DatabaseDialect.isH2Oracle: Boolean
        get() = h2Mode == H2Dialect.H2CompatibilityMode.Oracle

    override fun nextVal(seq: Sequence, builder: QueryBuilder) {
        val h2Dialect = currentDialect as? H2Dialect
            ?: error("H2FunctionProvider.nextVal requires H2Dialect, but was ${currentDialect.name}")
        when (h2Dialect.majorVersion) {
            H2Dialect.H2MajorVersion.Two -> builder {
                append("NEXT VALUE FOR ${seq.identifier}")
            }
        }
    }

    override fun <T> arraySlice(expression: Expression<T>, lower: Int?, upper: Int?, queryBuilder: QueryBuilder) {
        queryBuilder {
            append("ARRAY_SLICE(", expression, ",")
            append(lower?.toString() ?: "1")
            append(",")
            if (upper != null) {
                append(upper.toString())
            } else {
                append("CARDINALITY(", expression, ")")
            }
            append(")")
        }
    }

    override fun <T> jsonCast(expression: Expression<T>, jsonType: IColumnType<*>, queryBuilder: QueryBuilder) {
        queryBuilder {
            append(expression, " FORMAT JSON")
        }
    }

    override fun insert(
        ignore: Boolean,
        table: Table,
        columns: List<Column<*>>,
        expr: String,
        transaction: Transaction
    ): String {
        val uniqueCols = mutableSetOf<Column<*>>()
        table.indices.filter { it.unique }.flatMapTo(uniqueCols) { it.columns }
        table.primaryKey?.columns?.let { primaryKeys ->
            uniqueCols += primaryKeys
        }
        val h2Dialect = (currentDialect as? H2Dialect)
            ?: (transaction.db.dialect as? H2Dialect)
            ?: error("H2FunctionProvider.insert requires H2Dialect, but was ${transaction.db.dialect.name}")
        val version = h2Dialect.version
        val isMySQLMode = h2Dialect.h2Mode == H2Dialect.H2CompatibilityMode.MySQL ||
            h2Dialect.h2Mode == H2Dialect.H2CompatibilityMode.MariaDB
        @Suppress("MagicNumber")
        return when {
            // INSERT IGNORE support added in H2 version 1.4.197 (2018-03-18)
            ignore && uniqueCols.isNotEmpty() && isMySQLMode && version.covers(1, 4, 197) -> {
                super.insert(false, table, columns, expr, transaction).replaceFirst("INSERT", "INSERT IGNORE")
            }
            ignore && uniqueCols.isNotEmpty() && isMySQLMode -> {
                val def = super.insert(false, table, columns, expr, transaction)
                def + " ON DUPLICATE KEY UPDATE " + uniqueCols.joinToString { "${transaction.identity(it)}=VALUES(${transaction.identity(it)})" }
            }
            ignore -> transaction.throwUnsupportedException("INSERT IGNORE supported only on H2 v1.4.197+ with MODE=MYSQL.")
            else -> super.insert(false, table, columns, expr, transaction)
        }
    }

    override fun update(
        targets: Join,
        columnsAndValues: List<Pair<Column<*>, Any?>>,
        limit: Int?,
        where: Op<Boolean>?,
        transaction: Transaction
    ): String = with(QueryBuilder(true)) {
        if (limit != null) {
            transaction.throwUnsupportedException("H2 doesn't support LIMIT in UPDATE with join clause.")
        }
        if (where != null && !transaction.db.dialect.isH2Oracle) {
            transaction.throwUnsupportedException("H2 doesn't support WHERE in UPDATE with join clause.")
        }
        val tableToUpdate = columnsAndValues.map { it.first.table }.distinct().singleOrNull()
            ?: transaction.throwUnsupportedException(
                "H2 doesn't support UPDATE with join clause that uses columns from multiple tables."
            )
        val joinPart = targets.joinParts.singleOrNull()
            ?: transaction.throwUnsupportedException(
                "H2 doesn't support UPDATE with join clause that uses multiple tables to join."
            )
        targets.checkJoinTypes(StatementType.UPDATE)

        appendMergeIntoUsingJoinClause(tableToUpdate, targets, joinPart, transaction)
        +" WHEN MATCHED THEN UPDATE SET "
        columnsAndValues.appendTo(this) { (col, value) ->
            append("${transaction.fullIdentity(col)}=")
            registerArgument(col, value)
        }

        where?.let {
            +" WHERE "
            +it
        }
        toString()
    }

    private fun QueryBuilder.appendMergeIntoUsingJoinClause(
        target: Table,
        join: Join,
        joinPart: Join.JoinPart,
        transaction: Transaction
    ) {
        +"MERGE INTO "
        target.describe(transaction, this)
        +" USING "
        (joinPart.joinPart.takeIf { it != target } ?: join.table).describe(transaction, this)
        +" ON "
        joinPart.appendConditions(this)
    }

    override fun delete(
        ignore: Boolean,
        targets: Join,
        targetTables: List<Table>,
        where: Op<Boolean>?,
        limit: Int?,
        transaction: Transaction
    ): String {
        if (ignore) {
            transaction.throwUnsupportedException("H2 doesn't support IGNORE in DELETE from join relation")
        }
        if (limit != null) {
            transaction.throwUnsupportedException("H2 doesn't support LIMIT in DELETE from join relation")
        }
        val tableToDelete = targetTables.singleOrNull()
            ?: transaction.throwUnsupportedException(
                "H2 doesn't support DELETE from join relation with multiple tables to delete from"
            )
        val joinPart = targets.joinParts.singleOrNull()
            ?: transaction.throwUnsupportedException(
                "H2 doesn't support DELETE from join relation that uses multiple tables to join"
            )
        targets.checkJoinTypes(StatementType.DELETE)

        return with(QueryBuilder(true)) {
            appendMergeIntoUsingJoinClause(tableToDelete, targets, joinPart, transaction)
            +" WHEN MATCHED"
            where?.let {
                +" AND "
                +it
            }
            +" THEN DELETE"
            toString()
        }
    }

    /**
     * Implementation of [FunctionProvider.locate]
     * Note: search is case-sensitive
     * */
    override fun <T : String?> locate(
        queryBuilder: QueryBuilder,
        expr: Expression<T>,
        substring: String
    ) = queryBuilder {
        append("LOCATE(")
        appendStringArgument(substring)
        append(",", expr, ")")
    }

    override fun explain(
        analyze: Boolean,
        options: String?,
        internalStatement: String,
        transaction: Transaction
    ): String {
        if (options != null) {
            transaction.throwUnsupportedException("H2 does not support options other than ANALYZE in EXPLAIN queries.")
        }
        return super.explain(analyze, null, internalStatement, transaction)
    }

    override fun <T> date(expr: Expression<T>, queryBuilder: QueryBuilder) = queryBuilder {
        append("CAST(", expr, " AS DATE)")
    }

    override fun <T> time(expr: Expression<T>, queryBuilder: QueryBuilder) = queryBuilder {
        append("FORMATDATETIME(", expr, ", 'HH:mm:ss.SSSSSSSSS')")
    }
}

/**
 * H2 dialect implementation.
 */
open class H2Dialect : VendorDialect(dialectName, H2DataTypeProvider, H2FunctionProvider) {

    @OptIn(InternalApi::class)
    override fun toString(): String {
        val mode = if (currentTransactionOrNull() != null) h2Mode else null
        return "H2Dialect[$dialectName, $mode]"
    }

    /** Represents the major version number x.0.0 of the H2 Database. */
    enum class H2MajorVersion {
        /** H2 database version 2.0.0+. */
        Two,
    }

    @OptIn(InternalApi::class)
    internal val version: Version by lazy {
        currentTransaction().db.version
    }

    @OptIn(InternalApi::class)
    internal val fullVersion: Version by lazy {
        Version.from(currentTransaction().db.fullVersion.substringBefore('(').trim())
    }

    /**
     * Returns the [H2MajorVersion] for the current H2 database being used.
     *
     * @throws IllegalStateException If the major version is not 2.x.x.
     */
    val majorVersion: H2MajorVersion by lazy {
        when {
            version.major == 2 -> H2MajorVersion.Two
            else -> error("Unsupported H2 version: $version")
        }
    }

    /**
     * Indicates whether the H2 Database Engine version is greater than or equal to 2.0.
     *
     * @throws IllegalStateException If the major version is not 2.x.x.
     */
    val isSecondVersion: Boolean get() = majorVersion == H2MajorVersion.Two

    /** H2 database compatibility modes that emulate the behavior of other specific databases. */
    enum class H2CompatibilityMode {
        MySQL, MariaDB, SQLServer, Oracle, PostgreSQL
    }

    /** The specific database name that an H2 compatibility mode delegates to. */
    val delegatedDialectNameProvider: DialectNameProvider? by lazy {
        when (h2Mode) {
            H2CompatibilityMode.MySQL -> MysqlDialect
            H2CompatibilityMode.MariaDB -> MariaDBDialect
            H2CompatibilityMode.PostgreSQL -> PostgreSQLDialect
            H2CompatibilityMode.Oracle -> OracleDialect
            H2CompatibilityMode.SQLServer -> SQLServerDialect
            else -> null
        }
    }

    @OptIn(InternalApi::class)
    private val delegatedDialect: DatabaseDialect? by lazy {
        delegatedDialectNameProvider?.dialectName?.lowercase()?.let {
            DatabaseApi.dialects[it]?.invoke() ?: error("Can't resolve dialect for $it")
        }
    }

    private fun resolveDelegatedDialect(): DatabaseDialect? = delegatedDialect

    /** The regular H2 mode implementation of [FunctionProvider] instead of a delegated mode implementation. */
    val originalFunctionProvider: FunctionProvider = H2FunctionProvider

    override val functionProvider: FunctionProvider by lazy {
        resolveDelegatedDialect()?.takeIf { it !is MysqlDialect }?.functionProvider ?: originalFunctionProvider
    }

    /** The regular H2 mode implementation of [DataTypeProvider] instead of a delegated mode implementation. */
    val originalDataTypeProvider: DataTypeProvider = H2DataTypeProvider

    override val dataTypeProvider: DataTypeProvider by lazy {
        resolveDelegatedDialect()?.takeIf { it !is MysqlDialect }?.dataTypeProvider ?: originalDataTypeProvider
    }

    /** The H2 database compatibility mode retrieved from metadata. */
    val h2Mode: H2CompatibilityMode? by lazy {
        @OptIn(InternalApi::class)
        val modeValue = currentTransaction().db.dialectMode
        when {
            modeValue == null -> null
            modeValue.equals("MySQL", ignoreCase = true) -> H2CompatibilityMode.MySQL
            modeValue.equals("MariaDB", ignoreCase = true) -> H2CompatibilityMode.MariaDB
            modeValue.equals("MSSQLServer", ignoreCase = true) -> H2CompatibilityMode.SQLServer
            modeValue.equals("Oracle", ignoreCase = true) -> H2CompatibilityMode.Oracle
            modeValue.equals("PostgreSQL", ignoreCase = true) -> H2CompatibilityMode.PostgreSQL
            else -> null
        }
    }

    override val name: String
        get() {
            @OptIn(InternalApi::class)
            val mode = if (currentTransactionOrNull() != null) h2Mode else null
            return when (mode) {
                null -> dialectName
                else -> "$dialectName (${mode.name} Mode)"
            }
        }

    override val supportsMultipleGeneratedKeys: Boolean by lazy { resolveDelegatedDialect()?.supportsMultipleGeneratedKeys ?: false }
    override val supportsOnlyIdentifiersInGeneratedKeys: Boolean by lazy { resolveDelegatedDialect()?.supportsOnlyIdentifiersInGeneratedKeys ?: true }
    override val supportsIfNotExists: Boolean by lazy { resolveDelegatedDialect()?.supportsIfNotExists ?: super.supportsIfNotExists }
    override val supportsCreateSequence: Boolean by lazy { resolveDelegatedDialect()?.supportsCreateSequence ?: super.supportsCreateSequence }
    override val needsSequenceToAutoInc: Boolean by lazy { resolveDelegatedDialect()?.needsSequenceToAutoInc ?: super.needsSequenceToAutoInc }
    override val defaultReferenceOption: ReferenceOption by lazy { resolveDelegatedDialect()?.defaultReferenceOption ?: super.defaultReferenceOption }
    override val supportsSequenceAsGeneratedKeys: Boolean by lazy {
        resolveDelegatedDialect()?.supportsSequenceAsGeneratedKeys ?: super.supportsSequenceAsGeneratedKeys
    }
    override val supportsTernaryAffectedRowValues: Boolean by lazy {
        resolveDelegatedDialect()?.supportsTernaryAffectedRowValues ?: super.supportsTernaryAffectedRowValues
    }
    override val supportsCreateSchema: Boolean by lazy { resolveDelegatedDialect()?.supportsCreateSchema ?: super.supportsCreateSchema }
    override val supportsSubqueryUnions: Boolean by lazy { resolveDelegatedDialect()?.supportsSubqueryUnions ?: super.supportsSubqueryUnions }
    override val supportsDualTableConcept: Boolean by lazy { resolveDelegatedDialect()?.supportsDualTableConcept ?: super.supportsDualTableConcept }
    override val supportsOrderByNullsFirstLast: Boolean by lazy { resolveDelegatedDialect()?.supportsOrderByNullsFirstLast ?: super.supportsOrderByNullsFirstLast }
    override val supportsWindowFrameGroupsMode: Boolean by lazy { resolveDelegatedDialect()?.supportsWindowFrameGroupsMode ?: super.supportsWindowFrameGroupsMode }
    override val supportsColumnTypeChange: Boolean get() = true

    @Deprecated(
        "The parameter was moved to ExposedDatabaseMetadata.",
        ReplaceWith("TransactionManager.current().db.supportsSelectForUpdate")
    )
    override val supportsSelectForUpdate: Boolean get() = true

    override fun isAllowedAsColumnDefault(e: Expression<*>): Boolean = true

    override fun createIndex(index: Index): String {
        if (
            h2Mode == H2CompatibilityMode.Oracle &&
            index.columns.any { it.columnType is TextColumnType }
        ) {
            exposedLogger.warn("Index on ${index.table.tableName} for ${index.columns.joinToString { it.name }} can't be created on CLOB in H2")
            return ""
        }
        if (index.indexType != null) {
            exposedLogger.warn(
                "Index of type ${index.indexType} on ${index.table.tableName} for ${index.columns.joinToString { it.name }} can't be created in H2"
            )
            return ""
        }
        val functions = index.functions
        if (!functions.isNullOrEmpty()) {
            exposedLogger.warn(
                "Functional index on ${index.table.tableName} using ${functions.joinToString { it.toString() }} can't be created in H2"
            )
            return ""
        }
        return super.createIndex(index)
    }

    override fun dropIndex(tableName: String, indexName: String, isUnique: Boolean, isPartialOrFunctional: Boolean): String {
        return if (isUnique) {
            "ALTER TABLE IF EXISTS ${identifierManager.quoteIfNecessary(tableName)} " +
                "DROP CONSTRAINT IF EXISTS ${identifierManager.cutIfNecessaryAndQuote(indexName)}"
        } else {
            "DROP INDEX IF EXISTS ${identifierManager.cutIfNecessaryAndQuote(indexName)}"
        }
    }

    override fun createDatabase(name: String): String {
        @OptIn(InternalApi::class)
        return "CREATE SCHEMA IF NOT EXISTS ${identifierManager.quoteSingleIdentifier(name.inProperCase())}"
    }

    override fun listDatabases(): String = "SHOW SCHEMAS"

    override fun modifyColumn(column: Column<*>, columnDiff: ColumnDiff): List<String> {
        @OptIn(InternalApi::class)
        return listOf("ALTER TABLE ${currentTransaction().identity(column.table)} ALTER COLUMN ${column.descriptionDdl(true)}")
    }

    override fun dropDatabase(name: String): String {
        @OptIn(InternalApi::class)
        return "DROP SCHEMA IF EXISTS ${identifierManager.quoteSingleIdentifier(name.inProperCase())}"
    }

    @Suppress("CyclomaticComplexMethod", "DEPRECATION")
    @Deprecated(
        "This method was moved to ExposedDatabaseMetadata and should not be used anymore from here.",
        ReplaceWith("currentDialectMetadata.areEquivalentColumnTypes(columnMetadataSqlType, columnMetadataJdbcType, columnType)")
    )
    override fun areEquivalentColumnTypes(columnMetadataSqlType: String, columnMetadataJdbcType: Int, columnType: String): Boolean {
        if (super.areEquivalentColumnTypes(columnMetadataSqlType, columnMetadataJdbcType, columnType)) {
            return true
        }

        val columnMetadataSqlType = columnMetadataSqlType.uppercase()
        val columnType = columnType.uppercase()

        if (columnMetadataJdbcType == Types.ARRAY) {
            val baseType = columnMetadataSqlType.substringBefore(" ARRAY")
            return areEquivalentColumnTypes(baseType, Types.OTHER, columnType.substringBefore(" ARRAY")) &&
                areEquivalentColumnTypes(columnMetadataSqlType.replaceBefore("ARRAY", ""), Types.OTHER, columnType.replaceBefore("ARRAY", ""))
        }

        if (columnType == "TEXT" && columnMetadataSqlType == "VARCHAR") {
            return true
        }

        if (VARCHAR_REGEX.matches(columnMetadataSqlType) && VARCHAR_REGEX.matches(columnType)) {
            return true
        }

        if (VARBINARY_REGEX.matches(columnMetadataSqlType) && VARBINARY_REGEX.matches(columnType)) {
            return true
        }

        return when (h2Mode) {
            H2CompatibilityMode.PostgreSQL -> {
                when {
                    // Auto-increment difference is dealt with elsewhere
                    (columnType == "SERIAL" && columnMetadataSqlType == "INT") || (columnType == "BIGSERIAL" && columnMetadataSqlType == "BIGINT") -> true
                    else -> false
                }
            }
            H2CompatibilityMode.Oracle -> {
                when {
                    columnType == "DATE" && columnMetadataSqlType == "TIMESTAMP(0)" -> true
                    // Unlike Oracle, H2 Oracle mode does not distinguish between VARCHAR2(4000) and VARCHAR2(4000 CHAR).
                    // It treats the length as a character count and does not enforce a separate byte limit.
                    VARCHAR2_REGEX.matches(columnMetadataSqlType) && VARCHAR2_REGEX.matches(columnType) -> true
                    else -> {
                        // H2 maps NUMBER to NUMERIC
                        val numberMatch = NUMBER_REGEX.find(columnType)
                        val numericMatch = NUMERIC_REGEX.find(columnMetadataSqlType)
                        if (numberMatch != null && numericMatch != null) {
                            numberMatch.groupValues[1] == numericMatch.groupValues[1] // compare precision
                        } else {
                            false
                        }
                    }
                }
            }
            H2CompatibilityMode.SQLServer ->
                when {
                    columnType.equals("uniqueidentifier", ignoreCase = true) && columnMetadataSqlType == "UUID" -> true
                    // Auto-increment difference is dealt with elsewhere
                    columnType.contains(" IDENTITY") ->
                        areEquivalentColumnTypes(columnMetadataSqlType, columnMetadataJdbcType, columnType.substringBefore(" IDENTITY"))
                    // H2 maps DATETIME2 to TIMESTAMP
                    DATETIME2_REGEX.matches(columnType) && TIMESTAMP_REGEX.matches(columnMetadataSqlType) -> true
                    // H2 maps NVARCHAR to VARCHAR
                    NVARCHAR_REGEX.matches(columnType) && VARCHAR_REGEX.matches(columnMetadataSqlType) -> true
                    else -> false
                }
            null, H2CompatibilityMode.MySQL, H2CompatibilityMode.MariaDB ->
                when {
                    // Auto-increment difference is dealt with elsewhere
                    columnType.contains(" AUTO_INCREMENT") ->
                        areEquivalentColumnTypes(columnMetadataSqlType, columnMetadataJdbcType, columnType.substringBefore(" AUTO_INCREMENT"))
                    // H2 maps DATETIME to TIMESTAMP
                    DATETIME_REGEX.matches(columnType) && TIMESTAMP_REGEX.matches(columnMetadataSqlType) -> true
                    else -> false
                }
        }
    }

    override fun setColumnComment(column: Column<*>, comment: String?): List<String> {
        @OptIn(InternalApi::class)
        val tr = currentTransaction()
        val tableName = tr.identity(column.table)
        // H2 only supports inline comments in MySQL/MariaDB compatibility mode; clearing requires COMMENT ON COLUMN ... IS NULL
        return if (h2Mode == H2CompatibilityMode.MySQL || h2Mode == H2CompatibilityMode.MariaDB) {
            if (comment == null) {
                listOf("COMMENT ON COLUMN ${tr.fullIdentity(column)} IS NULL")
            } else {
                val columnDef = column.withComment(comment).descriptionDdl(modify = true)
                listOf("ALTER TABLE $tableName ALTER COLUMN $columnDef")
            }
        } else {
            if (comment != null) {
                exposedLogger.warn("H2 supports comments on columns only in MySQL/MariaDB mode. The comment on column of table $tableName could not be added.")
            }
            emptyList()
        }
    }

    companion object : DialectNameProvider("H2") {
        internal val VARCHAR_REGEX = Regex("VARCHAR(?:\\((?:MAX|\\d+)\\))?")
        internal val VARBINARY_REGEX = Regex("VARBINARY(?:\\((?:MAX|\\d+)\\))?")
        internal val VARCHAR2_REGEX = Regex("VARCHAR2(?:\\((?:MAX|\\d+)(?:\\s+CHAR)?\\))?")
        internal val NUMBER_REGEX = Regex("NUMBER(?:\\((\\d+)(?:,\\s?(\\d+))?\\))?")
        internal val NUMERIC_REGEX = Regex("NUMERIC(?:\\((\\d+)(?:,\\s?(\\d+))?\\))?")
        internal val DATETIME2_REGEX = Regex("DATETIME2(?:\\(\\d+\\))?")
        internal val DATETIME_REGEX = Regex("DATETIME(?:\\(\\d+\\))?")
        internal val TIMESTAMP_REGEX = Regex("TIMESTAMP(?:\\(\\d+\\))?")
        internal val NVARCHAR_REGEX = Regex("NVARCHAR(?:\\((\\d+|MAX)\\))?")
    }
}

/** The current H2 database compatibility mode or `null` if the current database is not H2. */
val DatabaseDialect.h2Mode: H2Dialect.H2CompatibilityMode? get() = (this as? H2Dialect)?.h2Mode
