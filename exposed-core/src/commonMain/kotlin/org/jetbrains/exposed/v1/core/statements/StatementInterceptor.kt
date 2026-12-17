package org.jetbrains.exposed.v1.core.statements

import org.jetbrains.exposed.v1.core.Key
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi

/**
 * Represents the processes that should be performed during a statement's lifecycle events in a transaction.
 *
 * In general, statement execution flow works in the following way:
 * 1) [beforeExecution] of the statement
 * 2) Creation of the prepared statement
 * 3) [afterStatementPrepared] using the prepared statement from step 2
 * 4) Execution of the SQL query
 * 5) [afterExecution]
 */
interface StatementInterceptor {
    /** Performs steps before a statement, from the provided [context], is executed in a [transaction]. */
    fun beforeExecution(transaction: Transaction, context: StatementContext) {}

    /**
     * Performs steps after [preparedStatement] has been created in a [transaction], but before the statement
     * has been executed.
     **/
    fun afterStatementPrepared(transaction: Transaction, preparedStatement: PreparedStatementApi) {}

    /** Performs steps after an [executedStatement], from the provided [contexts], is complete in [transaction]. */
    fun afterExecution(transaction: Transaction, contexts: List<StatementContext>, executedStatement: PreparedStatementApi) {}

    /**
     * Performs steps before a [transaction] is committed.
     *
     * Transaction implementations that maintain a `userData` store may invoke
     * [keepUserDataInTransactionStoreOnCommit] immediately prior to this callback.
     */
    fun beforeCommit(transaction: Transaction) {}

    /** Performs steps after a [transaction] is committed. */
    fun afterCommit(transaction: Transaction) {}

    /** Performs steps before a rollback operation is issued on a [transaction]. */
    fun beforeRollback(transaction: Transaction) {}

    /** Performs steps after a rollback operation is issued on a [transaction]. */
    fun afterRollback(transaction: Transaction) {}

    /**
     * Returns entries from [userData] that should be retained across a commit for transaction implementations
     * that maintain a `userData` store. Not invoked by transaction implementations without a `userData` store
     * (such as `KmpTransaction`).
     */
    fun keepUserDataInTransactionStoreOnCommit(userData: Map<Key<*>, Any?>): Map<Key<*>, Any?> = emptyMap()
}

/**
 * Marker subtype of [StatementInterceptor] retained for API compatibility.
 *
 * Automatic discovery (such as JVM `ServiceLoader`) is not performed in this multiplatform fork;
 * register interceptors explicitly on each transaction (for example via `KmpTransaction.registerInterceptor`).
 */
interface GlobalStatementInterceptor : StatementInterceptor
