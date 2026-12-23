package org.jetbrains.exposed.v1.core.vendors

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.functions.vector.VectorDistanceMetric
import org.jetbrains.exposed.v1.core.statements.MergeStatement
import org.jetbrains.exposed.v1.core.statements.MergeStatement.ClauseAction.DELETE
import org.jetbrains.exposed.v1.core.statements.MergeStatement.ClauseAction.INSERT
import org.jetbrains.exposed.v1.core.statements.MergeStatement.ClauseAction.UPDATE
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.transactions.currentTransaction
import org.jetbrains.exposed.v1.exceptions.throwUnsupportedException
import kotlin.uuid.Uuid

@Suppress("TooManyFunctions")
internal object OracleDataTypeProvider : DataTypeProvider() {
    override fun byteType(): String = if (currentDialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) {
        "TINYINT"
    } else {
        "NUMBER(3)"
    }

    override fun ubyteType(): String = "NUMBER(3)"
    override fun shortType(): String = if (currentDialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) {
        "SMALLINT"
    } else {
        "NUMBER(5)"
    }

    override fun ushortType(): String = "NUMBER(5)"
    override fun integerType(): String = if (currentDialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) {
        "INTEGER"
    } else {
        "NUMBER(10)"
    }

    override fun integerAutoincType(): String = integerType()
    override fun uintegerType(): String = "NUMBER(10)"
    override fun uintegerAutoincType(): String = "NUMBER(10)"
    override fun longType(): String = if (currentDialect.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) {
        "BIGINT"
    } else {
        "NUMBER(19)"
    }

    override fun longAutoincType(): String = longType()
    override fun ulongType(): String = "NUMBER(20)"
    override fun ulongAutoincType(): String = "NUMBER(20)"
    override fun varcharType(colLength: Int): String {
        require(colLength > 0) { "VARCHAR2 column length must be positive, but was $colLength" }
        return "VARCHAR2($colLength CHAR)"
    }
    override fun textType(): String = "CLOB"
    override fun mediumTextType(): String = textType()
    override fun largeTextType(): String = textType()
    override fun timeType(): String = dateTimeType()
    override fun binaryType(): String {
        exposedLogger.error("Binary type is unsupported for Oracle. Please use blob column type instead.")
        error("Binary type is unsupported for Oracle. Please use blob column type instead.")
    }

    override fun binaryType(length: Int): String {
        require(length > 0) { "RAW column length must be positive, but was $length" }
        @Suppress("MagicNumber")
        return if (length <= 2000) "RAW($length)" else binaryType()
    }

    override fun uuidType(): String {
        return if ((currentDialect as? H2Dialect)?.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) {
            "UUID"
        } else {
            "RAW(16)"
        }
    }

    override fun uuidToDB(value: Uuid): Any {
        return if ((currentDialect as? H2Dialect)?.h2Mode == H2Dialect.H2CompatibilityMode.Oracle) {
            H2DataTypeProvider.uuidToDB(value)
        } else {
            super.uuidToDB(value)
        }
    }

    override fun dateTimeType(): String = "TIMESTAMP"
    override fun booleanType(): String = "CHAR(1)"
    override fun booleanToStatementString(bool: Boolean) = if (bool) "1" else "0"
    override fun booleanFromStringToBoolean(value: String): Boolean = try {
        value.toLong() != 0L
    } catch (_: NumberFormatException) {
        try {
            value.lowercase().toBooleanStrict()
        } catch (_: IllegalArgumentException) {
            error("Unexpected value of type Boolean: $value")
        }
    }

    override fun jsonType(): String = "VARCHAR2(4000)"

    override fun hexToDb(hexString: String): String {
        requireValidHexString(hexString)
        return "HEXTORAW('$hexString')"
    }
}

@Suppress("TooManyFunctions")
internal object OracleFunctionProvider : FunctionProvider() {

    /**
     * SQL function that generates a random value uniformly distributed between 0 (inclusive) and 1 (exclusive).
     *
     * **Note:** Oracle ignores the [seed]. You have to use the `dbms_random.seed` function manually.
     */
    override fun random(seed: Int?): String = "dbms_random.value"

    override fun <T : String?> charLength(expr: Expression<T>, queryBuilder: QueryBuilder) = queryBuilder {
        append("LENGTH(", expr, ")")
    }

    override fun <T : String?> substring(
        expr: Expression<T>,
        start: Expression<Int>,
        length: Expression<Int>,
        builder: QueryBuilder,
        prefix: String
    ): Unit = super.substring(expr, start, length, builder, "SUBSTR")

    override fun concat(
        separator: String,
        queryBuilder: QueryBuilder,
        vararg expr: Expression<*>
    ): Unit = queryBuilder {
        if (separator == "") {
            expr.appendTo(separator = " || ") { +it }
        } else {
            expr.forEachIndexed { index, expression ->
                if (index > 0) {
                    append(" || ")
                    appendStringArgument(separator)
                    append(" || ")
                }
                append(expression)
            }
        }
    }

    override fun <T : String?> groupConcat(
        expr: GroupConcat<T>,
        queryBuilder: QueryBuilder
    ): Unit = queryBuilder {
        @OptIn(InternalApi::class)
        val tr = currentTransaction()
        if (expr.distinct) tr.throwUnsupportedException("Oracle doesn't support DISTINCT in LISTAGG")
        if (expr.orderBy.size > 1) {
            tr.throwUnsupportedException("Oracle supports only single column in ORDER BY clause in LISTAGG")
        }
        append("LISTAGG(")
        append(expr.expr)
        expr.separator?.let {
            append(", ")
            appendStringArgument(it)
        }
        +")"
        append(" WITHIN GROUP (ORDER BY ")
        val orderBy = expr.orderBy.singleOrNull()
        if (orderBy != null) {
            currentDialect.dataTypeProvider.precessOrderByClause(this, orderBy.first, orderBy.second)
        } else {
            append("NULL")
        }
        append(")")
    }

    override fun <T : String?> locate(
        queryBuilder: QueryBuilder,
        expr: Expression<T>,
        substring: String
    ) = queryBuilder {
        append("INSTR(", expr, ",")
        appendStringArgument(substring)
        append(")")
    }

    override fun <T> date(expr: Expression<T>, queryBuilder: QueryBuilder) = queryBuilder {
        append("CAST(", expr, " AS DATE)")
    }

    override fun <T> time(expr: Expression<T>, queryBuilder: QueryBuilder) = queryBuilder {
        append("('1970-01-01 ' || TO_CHAR(", expr, ", 'HH24:MI:SS.FF6'))")
    }

    override fun <T> year(expr: Expression<T>, queryBuilder: QueryBuilder): Unit = queryBuilder {
        append("Extract(YEAR FROM ")
        append(expr)
        append(")")
    }

    override fun <T> month(expr: Expression<T>, queryBuilder: QueryBuilder): Unit = queryBuilder {
        append("Extract(MONTH FROM ")
        append(expr)
        append(")")
    }

    override fun <T> day(expr: Expression<T>, queryBuilder: QueryBuilder): Unit = queryBuilder {
        append("Extract(DAY FROM ")
        append(expr)
        append(")")
    }

    override fun <T> hour(expr: Expression<T>, queryBuilder: QueryBuilder): Unit = queryBuilder {
        append("Extract(HOUR FROM ")
        append(expr)
        append(")")
    }

    override fun <T> minute(expr: Expression<T>, queryBuilder: QueryBuilder): Unit = queryBuilder {
        append("Extract(MINUTE FROM ")
        append(expr)
        append(")")
    }

    override fun <T> second(expr: Expression<T>, queryBuilder: QueryBuilder): Unit = queryBuilder {
        append("CAST(FLOOR(EXTRACT(SECOND FROM ", expr, ")) AS INTEGER)")
    }

    override fun <T> vectorDistance(
        expression: Expression<T>,
        targetExpression: Expression<T>,
        metric: VectorDistanceMetric,
        queryBuilder: QueryBuilder
    ) {
        queryBuilder {
            +"VECTOR_DISTANCE("
            append(expression)
            +", "
            append(targetExpression)
            +", ${metric.name})"
        }
    }

    override fun <T> jsonExtract(
        expression: Expression<T>,
        vararg path: String,
        toScalar: Boolean,
        jsonType: IColumnType<*>,
        queryBuilder: QueryBuilder
    ) {
        @OptIn(InternalApi::class)
        if (path.size > 1) {
            currentTransaction().throwUnsupportedException("Oracle does not support multiple JSON path arguments")
        }
        queryBuilder {
            append(if (toScalar) "JSON_VALUE" else "JSON_QUERY")
            append("(", expression, ", ")
            // Oracle rejects a bound path with ORA-40454: path expression not a literal
            appendStringLiteral("\$" + path.firstOrNull().orEmpty())
            append(")")
        }
    }

    override fun jsonExists(
        expression: Expression<*>,
        vararg path: String,
        optional: String?,
        jsonType: IColumnType<*>,
        queryBuilder: QueryBuilder
    ) {
        @OptIn(InternalApi::class)
        if (path.size > 1) {
            currentTransaction().throwUnsupportedException("Oracle does not support multiple JSON path arguments")
        }
        queryBuilder {
            append("JSON_EXISTS(", expression, ", ")
            // Oracle rejects a bound path with ORA-40454: path expression not a literal
            appendStringLiteral("\$" + path.firstOrNull().orEmpty())
            optional?.let {
                require(ORACLE_JSON_EXISTS_OPTIONAL_REGEX.matches(it)) {
                    "Invalid Oracle JSON_EXISTS optional clause"
                }
                append(" ${it.trim()}")
            }
            append(")")
        }
    }

    override fun insertMultiRowValues(
        ignore: Boolean,
        table: Table,
        columns: List<Column<*>>,
        expr: String,
        valuesSize: Int,
        transaction: Transaction
    ): String {
        val autoIncColumn = table.autoIncColumn
        val nextValExpression = autoIncColumn?.autoIncColumnType?.nextValExpression?.takeIf { autoIncColumn !in columns }
        if (valuesSize <= 1 || nextValExpression == null) {
            return super.insertMultiRowValues(ignore, table, columns, expr, valuesSize, transaction)
        }
        if (ignore) {
            transaction.throwUnsupportedException("There's no generic SQL for INSERT IGNORE. There must be vendor specific implementation.")
        }
        if (columns.isEmpty()) {
            return "INSERT INTO ${transaction.identity(table)} (${transaction.identity(autoIncColumn)}) " +
                "SELECT $nextValExpression FROM DUAL CONNECT BY LEVEL <= $valuesSize"
        }

        // Oracle requires special handling of sequence.NEXTVAL since Exposed does not map these to IDENTITY columns;
        // otherwise Oracle 12c+ could use INSERT ALL INTO ... INTO ... INTO ...
        val columnsExpr = (columns + autoIncColumn).joinToString(prefix = "(", postfix = ")") { transaction.identity(it) }
        val exprColumns = columns.joinToString { transaction.identity(it) }
        val newExpr = "SELECT DATA.*, $nextValExpression FROM ($expr) DATA($exprColumns)"

        return "INSERT INTO ${transaction.identity(table)} $columnsExpr $newExpr"
    }

    override fun update(
        target: Table,
        columnsAndValues: List<Pair<Column<*>, Any?>>,
        limit: Int?,
        where: Op<Boolean>?,
        transaction: Transaction
    ): String {
        val wrappedWhere = if (where != null && limit != null) {
            object : Op<Boolean>() {
                override fun toQueryBuilder(queryBuilder: QueryBuilder) {
                    queryBuilder.append('(', where, ')')
                }
            }
        } else {
            where
        }
        val def = super.update(target, columnsAndValues, null, wrappedWhere, transaction)
        return def.appendLimitClause(limit, endsWithWhere = where != null)
    }

    override fun update(
        targets: Join,
        columnsAndValues: List<Pair<Column<*>, Any?>>,
        limit: Int?,
        where: Op<Boolean>?,
        transaction: Transaction
    ): String = with(QueryBuilder(true)) {
        if (columnsAndValues.map { it.first.table }.distinct().size != 1) {
            transaction.throwUnsupportedException("Oracle supports a join updates with a single table columns to update.")
        }
        targets.checkJoinTypes(StatementType.UPDATE)
        +"UPDATE ("
        val columnsToSelect = columnsAndValues.flatMap {
            listOfNotNull(it.first, it.second as? Expression<*>)
        }.mapIndexed { index, expression ->
            expression to ((expression as? ExpressionWithColumnType<*>)?.alias("c$index") ?: expression.alias("c$index"))
        }.toMap()

        +"SELECT "
        columnsToSelect.values.appendTo { +it }
        +" FROM "
        targets.describe(transaction, this)
        where?.let {
            +" WHERE "
            +it
        }
        +") x"

        columnsAndValues.appendTo(this, prefix = " SET ") { (col, value) ->
            val alias = columnsToSelect.getValue(col)
            +alias.alias
            +"="
            (value as? Expression<*>)?.let {
                +columnsToSelect.getValue(it).alias
            } ?: registerArgument(col, value)
        }

        limit?.let {
            +" WHERE ROWNUM <= $it"
        }

        toString()
    }

    override fun QueryBuilder.appendUpsertSource(
        data: List<Pair<Column<*>, Any?>>,
        dataColumns: List<Column<*>>,
        transaction: Transaction
    ) {
        data.appendTo(prefix = "(SELECT ", postfix = " FROM DUAL) S") { (column, value) ->
            registerArgument(column, value)
            +" AS "
            append(transaction.identity(column))
        }
    }

    override fun delete(
        ignore: Boolean,
        table: Table,
        where: String?,
        limit: Int?,
        transaction: Transaction
    ): String {
        val wrappedWhere = if (where != null && limit != null) "($where)" else where
        val def = super.delete(ignore, table, wrappedWhere, null, transaction)
        return def.appendLimitClause(limit, endsWithWhere = where != null)
    }

    private fun String.appendLimitClause(limit: Int?, endsWithWhere: Boolean): String {
        return when {
            limit != null && endsWithWhere -> "$this AND ROWNUM <= $limit"
            limit != null -> "$this WHERE ROWNUM <= $limit"
            else -> this
        }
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
            transaction.throwUnsupportedException("Oracle doesn't support IGNORE in DELETE from join relation")
        }
        val tableToDelete = targetTables.singleOrNull()
            ?: transaction.throwUnsupportedException(
                "Oracle doesn't support DELETE from join relation with multiple tables to delete from"
            )
        targets.checkJoinTypes(StatementType.DELETE)

        return with(QueryBuilder(true)) {
            +"DELETE (SELECT "
            tableToDelete.columns.appendTo { +it }
            +" FROM "
            targets.describe(transaction, this)
            where?.let {
                +" WHERE "
                +it
            }
            +") x"
            limit?.let {
                +" WHERE ROWNUM <= $it"
            }
            toString()
        }
    }

    override fun queryLimitAndOffset(size: Int?, offset: Long, alreadyOrdered: Boolean): String = buildString {
        validateLimitAndOffset(size, offset)
        if (offset > 0) {
            append("OFFSET $offset ROWS")
        }
        size?.let {
            if (offset > 0) append(" ")
            append("FETCH FIRST $size ROWS ONLY")
        }
    }

    override fun explain(
        analyze: Boolean,
        options: String?,
        internalStatement: String,
        transaction: Transaction
    ): String {
        transaction.throwUnsupportedException(
            "EXPLAIN queries are not currently supported for Oracle."
        )
    }

    override fun merge(dest: Table, source: Table, transaction: Transaction, clauses: List<MergeStatement.Clause>, on: Op<Boolean>?): String {
        validateMergeCommandClauses(transaction, clauses)
        return super.merge(dest, source, transaction, clauses, on)
    }

    override fun mergeSelect(
        dest: Table,
        source: QueryAlias,
        transaction: Transaction,
        clauses: List<MergeStatement.Clause>,
        on: Op<Boolean>,
        prepared: Boolean
    ): String {
        validateMergeCommandClauses(transaction, clauses)
        return super.mergeSelect(dest, source, transaction, clauses, on, prepared)
    }
}

private fun validateMergeCommandClauses(transaction: Transaction, clauses: List<MergeStatement.Clause>) {
    when {
        clauses.count { it.action == INSERT } > 1 ->
            transaction.throwUnsupportedException("Multiple insert clauses are not supported by DB.")
        clauses.count { it.action == UPDATE } > 1 ->
            transaction.throwUnsupportedException("Multiple update clauses are not supported by DB.")
        clauses.count { it.action == DELETE } > 0 ->
            transaction.throwUnsupportedException("Delete clauses are not supported by DB. You must use 'delete where' inside 'update' clause")
    }
}

/**
 * Oracle dialect implementation.
 */
open class OracleDialect : VendorDialect(dialectName, OracleDataTypeProvider, OracleFunctionProvider) {
    override val supportsIfNotExists: Boolean = false
    override val needsSequenceToAutoInc: Boolean = true
    override val defaultReferenceOption: ReferenceOption = ReferenceOption.NO_ACTION
    override val needsQuotesWhenSymbolsInNames: Boolean = false
    override val supportsMultipleGeneratedKeys: Boolean = false
    override val supportsOnlyIdentifiersInGeneratedKeys: Boolean = true
    override val supportsDualTableConcept: Boolean = true
    override val supportsOrderByNullsFirstLast: Boolean = true
    override val supportsOnUpdate: Boolean = false
    override val supportsSetDefaultReferenceOption: Boolean = false

    @Deprecated(
        "The parameter was moved to ExposedDatabaseMetadata.",
        ReplaceWith("TransactionManager.current().db.supportsSelectForUpdate")
    )
    override val supportsSelectForUpdate: Boolean = true

    // Preventing the deletion of a parent row if a child row references it is the default behaviour in Oracle.
    override val supportsRestrictReferenceOption: Boolean = false

    override fun isAllowedAsColumnDefault(e: Expression<*>): Boolean = true

    override fun dropIndex(tableName: String, indexName: String, isUnique: Boolean, isPartialOrFunctional: Boolean): String {
        return if (isUnique && !isPartialOrFunctional) {
            super.dropIndex(tableName, indexName, isUnique = true, isPartialOrFunctional = false)
        } else {
            "DROP INDEX ${identifierManager.cutIfNecessaryAndQuote(indexName)}"
        }
    }

    override fun modifyColumn(column: Column<*>, columnDiff: ColumnDiff): List<String> {
        @OptIn(InternalApi::class)
        val tableName = currentTransaction().identity(column.table)
        val modifyStmt = "ALTER TABLE $tableName MODIFY ${column.descriptionDdl(modify = true, includeNullability = columnDiff.nullability)}"
        return if (columnDiff.comment) {
            listOf(modifyStmt) + setColumnComment(column, column.columnComment)
        } else {
            listOf(modifyStmt)
        }
    }

    override fun createDatabase(name: String): String {
        @OptIn(InternalApi::class)
        return "CREATE DATABASE ${identifierManager.quoteSingleIdentifier(name.inProperCase())}"
    }

    override fun listDatabases(): String = error("This operation is not supported by Oracle dialect")

    /**
     * Returns `DROP DATABASE`. Oracle does not accept a database name argument in `DROP DATABASE`
     * (it drops the currently mounted exclusive database), so [name] is ignored.
     */
    override fun dropDatabase(name: String): String {
        if (name.isNotEmpty()) {
            exposedLogger.warn("Oracle DROP DATABASE does not accept a database name; ignoring '$name'")
        }
        return "DROP DATABASE"
    }

    override fun setSchema(schema: Schema): String = "ALTER SESSION SET CURRENT_SCHEMA = ${schema.identifier}"

    override fun createSchema(schema: Schema): String = buildString {
        if ((schema.quota == null) xor (schema.on == null)) {
            @Suppress("UseRequire")
            throw IllegalArgumentException("You must either provide both <quota> and <on> options or none of them")
        }
        val password = requireNotNull(schema.password) {
            "Oracle schema creation requires a non-null password"
        }
        require(password.isNotEmpty() && '\u0000' !in password && '"' !in password && '\r' !in password && '\n' !in password) {
            "Oracle schema password must be non-empty and must not contain double quotes, NUL, or newline characters"
        }
        schema.quota?.let { quota ->
            require(ORACLE_QUOTA_REGEX.matches(quota)) { "Invalid Oracle quota specification: $quota" }
        }

        append("CREATE USER ", schema.identifier)
        append(" IDENTIFIED BY \"", password, "\"")
        appendIfNotNull(" DEFAULT TABLESPACE", schema.defaultTablespace?.let { identifierManager.quoteSingleIdentifier(it) })
        appendIfNotNull(" TEMPORARY TABLESPACE", schema.temporaryTablespace?.let { identifierManager.quoteSingleIdentifier(it) })
        appendIfNotNull(" QUOTA", schema.quota)
        appendIfNotNull(" ON", schema.on?.let { identifierManager.quoteSingleIdentifier(it) })
    }

    override fun dropSchema(schema: Schema, cascade: Boolean): String = buildString {
        append("DROP USER ", schema.identifier)

        if (cascade) {
            append(" CASCADE")
        }
    }

    override fun setColumnComment(column: Column<*>, comment: String?): List<String> {
        @OptIn(InternalApi::class)
        val tr = currentTransaction()
        val fullColumnIdentity = tr.fullIdentity(column)

        val commentStr = comment?.escapeSingleQuotes() ?: ""

        return listOf("COMMENT ON COLUMN $fullColumnIdentity IS '$commentStr'")
    }

    companion object : DialectNameProvider("Oracle") {
        private val ORACLE_QUOTA_REGEX = Regex("^(?:UNLIMITED|[0-9]+[KMGTPE]?)$", RegexOption.IGNORE_CASE)
    }
}

private val ORACLE_JSON_EXISTS_OPTIONAL_REGEX = Regex(
    "^[ \\t]*(?:(?:ERROR|TRUE|FALSE)[ \\t]+ON[ \\t]+ERROR(?:[ \\t]+(?:ERROR|TRUE|FALSE)[ \\t]+ON[ \\t]+EMPTY)?|(?:ERROR|TRUE|FALSE)[ \\t]+ON[ \\t]+EMPTY)[ \\t]*$",
    RegexOption.IGNORE_CASE
)
