package org.jetbrains.exposed.v1.core.transactions.suspend

import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.internal.platform.TransactionContextElementKey
import kotlin.coroutines.CoroutineContext
import org.jetbrains.exposed.v1.core.internal.platform.TransactionContextElement as PlatformTransactionContextElement

/**
 * Creates a platform-aware [CoroutineContext.Element] that propagates [transaction] across coroutine suspension points.
 * @suppress
 */
@InternalApi
fun TransactionContextElement(transaction: Transaction): CoroutineContext.Element =
    PlatformTransactionContextElement(transaction)

/** @suppress */
@InternalApi
val TransactionContextElementKeyRef: CoroutineContext.Key<PlatformTransactionContextElement> =
    TransactionContextElementKey
