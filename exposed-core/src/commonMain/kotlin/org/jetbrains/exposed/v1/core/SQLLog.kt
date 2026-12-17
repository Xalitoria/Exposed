package org.jetbrains.exposed.v1.core

import org.jetbrains.exposed.v1.core.internal.platform.PlatformLock
import org.jetbrains.exposed.v1.core.internal.platform.withLock
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.core.statements.expandArgs

/** Base class representing a provider of log messages. */
interface SqlLogger {
    /** Determines how a log message is routed. */
    fun log(context: StatementContext, transaction: Transaction)
}

/** Returns an [ExposedLogger] named specifically for Exposed log messages. */
val exposedLogger: ExposedLogger
    get() = ExposedLoggerFactory.getExposedLogger()

/** Class representing a provider of log messages sent to standard output stream. */
object StdOutSqlLogger : SqlLogger {
    /** Prints a log message containing the string representation of a complete SQL statement. */
    override fun log(context: StatementContext, transaction: Transaction) {
        println("SQL: ${context.expandArgs(transaction)}")
    }
}

/** Class representing a provider of log messages at DEBUG level. */
object Slf4jSqlDebugLogger : SqlLogger {
    /**
     * Logs a message containing the string representation of a complete SQL statement.
     *
     * **Note:** This is only logged if DEBUG level is currently enabled.
     */
    override fun log(context: StatementContext, transaction: Transaction) {
        val logger = exposedLogger
        if (logger.isDebugEnabled) {
            logger.debug(context.expandArgs(transaction))
        }
    }
}

/** Class representing one or more [SqlLogger]s. */
class CompositeSqlLogger : SqlLogger, StatementInterceptor {
    @OptIn(InternalApi::class)
    private val lock = PlatformLock()
    private val loggers: ArrayList<SqlLogger> = ArrayList(2)

    /** Adds an [SqlLogger] instance. */
    @OptIn(InternalApi::class)
    fun addLogger(logger: SqlLogger) {
        lock.withLock {
            loggers.add(logger)
        }
    }

    /** Removes an [SqlLogger] instance. */
    @OptIn(InternalApi::class)
    fun removeLogger(logger: SqlLogger) {
        lock.withLock {
            loggers.remove(logger)
        }
    }

    @OptIn(InternalApi::class)
    override fun log(context: StatementContext, transaction: Transaction) {
        val snapshot = lock.withLock {
            if (loggers.isEmpty()) emptyList() else loggers.toList()
        }
        for (logger in snapshot) {
            logger.log(context, transaction)
        }
    }

    override fun afterExecution(transaction: Transaction, contexts: List<StatementContext>, executedStatement: PreparedStatementApi) {
        contexts.forEach {
            log(it, transaction)
        }
    }
}
