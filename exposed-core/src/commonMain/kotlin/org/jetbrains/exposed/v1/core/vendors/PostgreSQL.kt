package org.jetbrains.exposed.v1.core.vendors

import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.functions.vector.VectorDistanceMetric
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.transactions.currentTransaction
import org.jetbrains.exposed.v1.exceptions.throwUnsupportedException
import kotlin.uuid.Uuid

internal object PostgreSQLDataTypeProvider : DataTypeProvider() {
    override fun byteType(): String = "SMALLINT"
    override fun floatType(): String = "REAL"
    override fun ulongType(): String = "BIGINT"
    override fun integerAutoincType(): String = "SERIAL"
    override fun longAutoincType(): String = "BIGSERIAL"
    override fun ulongAutoincType(): String = "BIGSERIAL"
    override fun uuidType(): String = "uuid"
    override fun binaryType(): String = "bytea"
    override fun binaryType(length: Int): String {
        exposedLogger.warn("The length of the binary column is not required.")
        return binaryType()
    }

    override fun blobType(): String = "bytea"
    override fun uuidToDB(value: Uuid): Any = value
    override fun dateTimeType(): String = "TIMESTAMP"
    override fun jsonBType(): String = "JSONB"

    override fun processForDefaultValue(e: Expression<*>): String = when (e) {
        is LiteralOp<*> if (e.columnType.unwrapTransform() is JsonColumnMarker && (currentDialect as? H2Dialect) == null) -> {
            val jsonType = e.columnType.unwrapTransform() as JsonColumnMarker
            val cast = if (jsonType.usesBinaryFormat) "::jsonb" else "::json"
            "${super.processForDefaultValue(e)}$cast"
        }
        is LiteralOp<*> if (
            e.columnType is BlobColumnType && e.columnType.useObjectIdentifier && (currentDialect as? H2Dialect) == null
            ) -> {
            "lo_from_bytea(0, ${super.processForDefaultValue(e)} :: bytea)"
        }
        is LiteralOp<*> if e.columnType is ArrayColumnType<*, *> -> {
            val processed = super.processForDefaultValue(e)
            processed
                .takeUnless { it == "ARRAY[]" }
                ?: run {
                    val cast = e.columnType.delegateType.lowercase()
                    "$processed::$cast[]"
                }
        }
        else -> super.processForDefaultValue(e)
    }

    override fun booleanFromStringToBoolean(value: String): Boolean = when (value) {
        "t", "T" -> true
        "f", "F" -> false
        else -> value.toBoolean()
    }

    override fun hexToDb(hexString: String): String {
        requireValidHexString(hexString)
        return """E'\\x$hexString'"""
    }
}

internal object PostgreSQLFunctionProvider : FunctionProvider() {

    /**
     * **Note:** PostgreSQL's `RANDOM()` does not accept a seed argument; [seed] is ignored.
     * Use `SETSEED(...)` in the session if a deterministic sequence is required.
     */
    override fun random(seed: Int?): String = "RANDOM()"

    override fun nextVal(seq: Sequence, builder: QueryBuilder): Unit = builder {
        append("NEXTVAL('", seq.identifier.escapeSingleQuotes(), "')")
    }

    override fun <T : String?> groupConcat(expr: GroupConcat<T>, queryBuilder: QueryBuilder) {
        @OptIn(InternalApi::class)
        val tr = currentTransaction()
        return when (expr.separator) {
            null -> tr.throwUnsupportedException("PostgreSQL requires explicit separator in STRING_AGG function.")
            else -> queryBuilder {
                append("STRING_AGG(")
                if (expr.distinct) append(" DISTINCT ")
                append(expr.expr, ", ")
                appendStringArgument(expr.separator)
                if (expr.orderBy.isNotEmpty()) {
                    expr.orderBy.appendTo(prefix = " ORDER BY ") { (col, order) ->
                        currentDialect.dataTypeProvider.precessOrderByClause(this, col, order)
                    }
                }
                append(")")
            }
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
        append("POSITION(")
        appendStringArgument(substring)
        append(" IN ", expr, ")")
    }

    override fun <T : String?> regexp(
        expr1: Expression<T>,
        pattern: Expression<String>,
        caseSensitive: Boolean,
        queryBuilder: QueryBuilder
    ): Unit = queryBuilder {
        append(expr1)
        if (caseSensitive) {
            append(" ~ ")
        } else {
            append(" ~* ")
        }
        append(pattern)
    }

    override fun <T> date(expr: Expression<T>, queryBuilder: QueryBuilder) = queryBuilder {
        append("CAST(", expr, " AS DATE)")
    }

    override fun <T> time(expr: Expression<T>, queryBuilder: QueryBuilder) = queryBuilder {
        append("TO_CHAR(", expr, ", 'HH24:MI:SS.US')")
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

    override fun <T> arraySlice(expression: Expression<T>, lower: Int?, upper: Int?, queryBuilder: QueryBuilder) {
        queryBuilder {
            append(expression, "[")
            lower?.let { +it.toString() }
            +":"
            upper?.let { +it.toString() }
            +"]"
        }
    }

    override fun <T> vectorDistance(
        expression: Expression<T>,
        targetExpression: Expression<T>,
        metric: VectorDistanceMetric,
        queryBuilder: QueryBuilder
    ) {
        queryBuilder {
            append(expression)
            when (metric) {
                VectorDistanceMetric.COSINE -> +" <=> "
                VectorDistanceMetric.EUCLIDEAN -> +" <-> "
                VectorDistanceMetric.DOT -> +" <#> "
            }
            append(targetExpression)
        }
    }

    override fun <T> jsonCast(expression: Expression<T>, jsonType: IColumnType<*>, queryBuilder: QueryBuilder) {
        queryBuilder {
            append(expression, "::json")
        }
    }

    override fun <T> jsonExtract(
        expression: Expression<T>,
        vararg path: String,
        toScalar: Boolean,
        jsonType: IColumnType<*>,
        queryBuilder: QueryBuilder
    ) = queryBuilder {
        if (path.isEmpty()) {
            if (toScalar) {
                append("(", expression, ") #>> '{}'")
            } else {
                append(expression)
            }
        } else {
            val isJsonB = (jsonType.unwrapTransform() as? JsonColumnMarker)?.usesBinaryFormat == true
            append(if (isJsonB) "JSONB_EXTRACT_PATH" else "JSON_EXTRACT_PATH")
            if (toScalar) append("_TEXT")
            append("(", expression, ", ")
            // a literal, not a bound parameter: PostgreSQL matches a GROUP BY expression to the select list by its text,
            // so a separate parameter in each clause is never recognized as the same expression (EXPOSED-1117)
            path.appendTo { appendStringLiteral(it) }
            append(")")
        }
    }

    override fun jsonContains(
        target: Expression<*>,
        candidate: Expression<*>,
        path: String?,
        jsonType: IColumnType<*>,
        queryBuilder: QueryBuilder
    ) {
        @OptIn(InternalApi::class)
        path?.let {
            currentTransaction().throwUnsupportedException("PostgreSQL does not support a JSON path argument")
        }
        val isNotJsonB = (jsonType.unwrapTransform() as? JsonColumnMarker)?.usesBinaryFormat != true
        val candidateNeedsCast = candidate !is QueryParameter<*> ||
            (candidate.columnType.unwrapTransform() as? JsonColumnMarker)?.usesBinaryFormat != true
        queryBuilder {
            append(target)
            if (isNotJsonB) append("::jsonb")
            append(" @> ", candidate)
            if (isNotJsonB || candidateNeedsCast) append("::jsonb")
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
            currentTransaction().throwUnsupportedException("PostgreSQL does not support multiple JSON path arguments")
        }
        val isNotJsonB = (jsonType.unwrapTransform() as? JsonColumnMarker)?.usesBinaryFormat != true
        queryBuilder {
            append("JSONB_PATH_EXISTS(")
            if (isNotJsonB) {
                append("CAST(", expression, " as jsonb), ")
            } else {
                append(expression, ", ")
            }
            appendCastStringArgument("\$" + (path.firstOrNull() ?: ""), "jsonpath")
            optional?.let {
                append(", ")
                appendCastStringArgument(it, "jsonb")
            }
            append(")")
        }
    }

    /**
     * Binds [value] as a parameter cast to [type], since a bound parameter is not resolved to the type that the
     * function expects the way an untyped string literal is.
     *
     * On [PostgreSQLNGDialect], parameters are first pinned to `text` so PostgreSQL can infer `jsonpath` or `jsonb`.
     */
    private fun QueryBuilder.appendCastStringArgument(value: String, type: String) {
        if (currentDialect is PostgreSQLNGDialect) {
            append("CAST(")
            appendStringArgument(value)
            append(" AS text)")
        } else {
            appendStringArgument(value)
        }
        append("::", type)
    }

    private const val ON_CONFLICT_IGNORE = "ON CONFLICT DO NOTHING"

    override fun insert(
        ignore: Boolean,
        table: Table,
        columns: List<Column<*>>,
        expr: String,
        transaction: Transaction
    ): String {
        val def = super.insert(false, table, columns, expr, transaction)
        return if (ignore) "$def $ON_CONFLICT_IGNORE" else def
    }

    override fun update(
        target: Table,
        columnsAndValues: List<Pair<Column<*>, Any?>>,
        limit: Int?,
        where: Op<Boolean>?,
        transaction: Transaction
    ): String {
        if (limit != null) {
            transaction.throwUnsupportedException("PostgreSQL doesn't support LIMIT in UPDATE clause.")
        }
        return super.update(target, columnsAndValues, null, where, transaction)
    }

    override fun update(
        targets: Join,
        columnsAndValues: List<Pair<Column<*>, Any?>>,
        limit: Int?,
        where: Op<Boolean>?,
        transaction: Transaction
    ): String = with(QueryBuilder(true)) {
        if (limit != null) {
            transaction.throwUnsupportedException("PostgreSQL doesn't support LIMIT in UPDATE clause.")
        }
        val tableToUpdate = columnsAndValues.map { it.first.table }.distinct().singleOrNull()
            ?: transaction.throwUnsupportedException("PostgreSQL supports a join updates with a single table columns to update.")
        targets.checkJoinTypes(StatementType.UPDATE)
        +"UPDATE "
        tableToUpdate.describe(transaction, this)
        +" SET "
        columnsAndValues.appendTo(this) { (col, value) ->
            append("${transaction.identity(col)}=")
            registerArgument(col, value)
        }

        +" FROM "
        appendJoinPartWithWhere(tableToUpdate, targets, transaction, filterTargetTable = true, where = where)
        toString()
    }

    override fun upsert(
        table: Table,
        data: List<Pair<Column<*>, Any?>>,
        expression: String,
        onUpdate: List<Pair<Column<*>, Any?>>,
        keyColumns: List<Column<*>>,
        where: Op<Boolean>?,
        transaction: Transaction
    ): String {
        if (keyColumns.isEmpty()) {
            transaction.throwUnsupportedException("UPSERT requires a unique key or constraint as a conflict target")
        }

        return with(QueryBuilder(true)) {
            +insert(false, table, data.map { it.first }, expression, transaction)

            +" ON CONFLICT "
            keyColumns.appendTo(prefix = "(", postfix = ")") { column ->
                append(transaction.identity(column))
            }

            +" DO UPDATE SET "
            onUpdate.appendTo { (columnToUpdate, updateExpression) ->
                append("${transaction.identity(columnToUpdate)}=")
                registerArgument(columnToUpdate, updateExpression)
            }

            where?.let {
                +" WHERE "
                +it
            }
            toString()
        }
    }

    override fun insertValue(columnName: String, queryBuilder: QueryBuilder) {
        queryBuilder { +"EXCLUDED.$columnName" }
    }

    override fun delete(
        ignore: Boolean,
        table: Table,
        where: String?,
        limit: Int?,
        transaction: Transaction
    ): String {
        if (limit != null) {
            transaction.throwUnsupportedException("PostgreSQL doesn't support LIMIT in DELETE clause.")
        }
        return super.delete(ignore, table, where, null, transaction)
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
            transaction.throwUnsupportedException("PostgreSQL doesn't support IGNORE in DELETE from join relation")
        }
        if (limit != null) {
            transaction.throwUnsupportedException("PostgreSQL doesn't support LIMIT in DELETE from join relation")
        }
        val tableToDelete = targetTables.singleOrNull()
            ?: transaction.throwUnsupportedException(
                "PostgreSQL doesn't support DELETE from join relation with multiple tables to delete from"
            )
        targets.checkJoinTypes(StatementType.DELETE)

        return with(QueryBuilder(true)) {
            +"DELETE FROM "
            tableToDelete.describe(transaction, this)
            +" USING "
            appendJoinPartWithWhere(tableToDelete, targets, transaction, where = where)
            toString()
        }
    }

    override fun explain(
        analyze: Boolean,
        options: String?,
        internalStatement: String,
        transaction: Transaction
    ): String {
        if (options != null) {
            validateExplainOptions(options, allowAnalyze = false)
            if (analyze) {
                return "EXPLAIN (ANALYZE TRUE, ${options.trim()}) $internalStatement"
            }
        }
        return super.explain(analyze, options, internalStatement, transaction)
    }

    override fun StringBuilder.appendOptionsToExplain(options: String) {
        validateExplainOptions(options, allowAnalyze = false)
        append("(${options.trim()}) ")
    }

    override fun returning(
        mainSql: String,
        returning: List<Expression<*>>,
        transaction: Transaction
    ): String {
        return with(QueryBuilder(true)) {
            +"$mainSql RETURNING "
            returning.appendTo { +it }
            toString()
        }
    }
}

/**
 * PostgreSQL dialect implementation.
 */
open class PostgreSQLDialect(override val name: String = dialectName) : VendorDialect(dialectName, PostgreSQLDataTypeProvider, PostgreSQLFunctionProvider) {
    override val supportsSubqueryUnions: Boolean = true

    override val supportsOrderByNullsFirstLast: Boolean = true

    override val requiresAutoCommitOnCreateDrop: Boolean = true

    override val supportsWindowFrameGroupsMode: Boolean = true

    @Deprecated(
        "The parameter was moved to ExposedDatabaseMetadata.",
        ReplaceWith("TransactionManager.current().db.supportsSelectForUpdate")
    )
    override val supportsSelectForUpdate: Boolean = true

    override fun isAllowedAsColumnDefault(e: Expression<*>): Boolean = true

    override fun modifyColumn(column: Column<*>, columnDiff: ColumnDiff): List<String> {
        @OptIn(InternalApi::class)
        val transaction = currentTransaction()
        val colName = transaction.identity(column)
        val needsFallbackSequence = columnDiff.autoInc && column.autoIncColumnType != null && column.autoIncColumnType?.sequence == null
        val quotedFallbackSequenceName = if (needsFallbackSequence) {
            val fallbackSequenceName = fallbackSequenceName(tableName = column.table.tableName, columnName = column.name)
            identifierManager.cutIfNecessaryAndQuote(fallbackSequenceName)
        } else {
            null
        }
        val alterColumnParts = buildList {
            if (columnDiff.autoInc && column.autoIncColumnType != null) {
                if (quotedFallbackSequenceName == null) {
                    add("ALTER COLUMN $colName TYPE ${column.columnType.sqlType()}")
                    add("ALTER COLUMN $colName DROP DEFAULT")
                } else {
                    if (columnDiff.type || columnDiff.sizeAndScale) {
                        add("ALTER COLUMN $colName TYPE ${column.columnType.rawSqlType().sqlType()}")
                    }
                    add("ALTER COLUMN $colName SET DEFAULT nextval('${quotedFallbackSequenceName.escapeSingleQuotes()}')")
                }
            } else if (columnDiff.autoInc && column.autoIncColumnType == null) {
                // based on logic in SchemaUtils.isIncorrectAutoInc this should only be possible if the existing
                // column in database is auto-incrementing while defined table is not
                add("ALTER COLUMN $colName TYPE ${column.columnType.sqlType()}")
                add("ALTER COLUMN $colName DROP DEFAULT")
            } else if (columnDiff.type || columnDiff.sizeAndScale) {
                add("ALTER COLUMN $colName TYPE ${column.columnType.rawSqlType().sqlType()}")
            }

            if (columnDiff.nullability) {
                val nullability = if (column.columnType.nullable) "DROP" else "SET"
                add("ALTER COLUMN $colName $nullability NOT NULL")
            }
            if (columnDiff.defaults) {
                column.dbDefaultValue?.let {
                    add("ALTER COLUMN $colName SET DEFAULT ${PostgreSQLDataTypeProvider.processForDefaultValue(it)}")
                } ?: run {
                    add("ALTER COLUMN $colName DROP DEFAULT")
                }
            }
        }

        val list = mutableListOf<String>()
        if (alterColumnParts.isNotEmpty()) {
            list += "ALTER TABLE ${transaction.identity(column.table)} ${alterColumnParts.joinToString()}"
        }
        if (quotedFallbackSequenceName != null) {
            list.add("ALTER SEQUENCE $quotedFallbackSequenceName OWNED BY ${transaction.fullIdentity(column)}")
        }
        if (columnDiff.comment) {
            list.addAll(setColumnComment(column, column.columnComment))
        }
        return list
    }

    override fun createDatabase(name: String): String {
        @OptIn(InternalApi::class)
        return "CREATE DATABASE ${identifierManager.quoteSingleIdentifier(name.inProperCase())}"
    }

    override fun listDatabases(): String = "SELECT datname FROM pg_database"

    override fun dropDatabase(name: String): String {
        @OptIn(InternalApi::class)
        return "DROP DATABASE ${identifierManager.quoteSingleIdentifier(name.inProperCase())}"
    }

    override fun setSchema(schema: Schema): String = "SET search_path TO ${schema.identifier}"

    override fun createIndexWithType(name: String, table: String, columns: String, type: String, filterCondition: String): String {
        validateIndexType(type)
        return "CREATE INDEX $name ON $table USING $type $columns$filterCondition"
    }

    override fun dropIndex(tableName: String, indexName: String, isUnique: Boolean, isPartialOrFunctional: Boolean): String {
        return if (isUnique && !isPartialOrFunctional) {
            "ALTER TABLE IF EXISTS ${identifierManager.quoteIfNecessary(tableName)} DROP CONSTRAINT IF EXISTS ${identifierManager.cutIfNecessaryAndQuote(indexName)}"
        } else {
            "DROP INDEX IF EXISTS ${identifierManager.cutIfNecessaryAndQuote(indexName)}"
        }
    }

    override fun setColumnComment(column: Column<*>, comment: String?): List<String> {
        @OptIn(InternalApi::class)
        val tr = currentTransaction()
        val fullColumnIdentity = tr.fullIdentity(column)

        return if (comment != null) {
            listOf("COMMENT ON COLUMN $fullColumnIdentity IS '${comment.escapeSingleQuotes()}'")
        } else {
            listOf("COMMENT ON COLUMN $fullColumnIdentity IS NULL")
        }
    }

    companion object : DialectNameProvider("PostgreSQL")
}

/**
 * PostgreSQL dialect variant that explicitly pins `jsonpath`/`jsonb` string parameters to `text`.
 */
open class PostgreSQLNGDialect : PostgreSQLDialect(dialectName) {
    override val requiresAutoCommitOnCreateDrop: Boolean = true

    companion object : DialectNameProvider("PostgreSQLNG")
}
