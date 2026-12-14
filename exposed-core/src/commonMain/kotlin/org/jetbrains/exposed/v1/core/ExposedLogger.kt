package org.jetbrains.exposed.v1.core

import org.jetbrains.exposed.v1.core.internal.platform.ConcurrentMap
import kotlin.concurrent.atomics.AtomicReference

/**
 * Pure Kotlin Multiplatform logging interface for Exposed.
 */
interface ExposedLogger {
    val name: String
    val isTraceEnabled: Boolean get() = false
    val isDebugEnabled: Boolean get() = false
    val isInfoEnabled: Boolean get() = true
    val isWarnEnabled: Boolean get() = true
    val isErrorEnabled: Boolean get() = true

    fun trace(message: String) {}
    fun debug(message: String) {}
    fun info(message: String) {}
    fun warn(message: String) {}
    fun warn(message: String, cause: Throwable) {}
    fun error(message: String) {}
    fun error(message: String, cause: Throwable) {}
}

/**
 * Default lightweight multiplatform logger writing WARN and ERROR messages to standard output.
 */
class DefaultExposedLogger(
    override val name: String,
    override var isTraceEnabled: Boolean = false,
    override var isDebugEnabled: Boolean = false,
    override var isInfoEnabled: Boolean = false,
    override var isWarnEnabled: Boolean = true,
    override var isErrorEnabled: Boolean = true,
) : ExposedLogger {
    override fun trace(message: String) {
        if (isTraceEnabled) println("[TRACE] [$name] $message")
    }

    override fun debug(message: String) {
        if (isDebugEnabled) println("[DEBUG] [$name] $message")
    }

    override fun info(message: String) {
        if (isInfoEnabled) println("[INFO] [$name] $message")
    }

    override fun warn(message: String) {
        if (isWarnEnabled) println("[WARN] [$name] $message")
    }

    override fun warn(message: String, cause: Throwable) {
        if (isWarnEnabled) {
            println("[WARN] [$name] $message")
            cause.printStackTrace()
        }
    }

    override fun error(message: String) {
        if (isErrorEnabled) println("[ERROR] [$name] $message")
    }

    override fun error(message: String, cause: Throwable) {
        if (isErrorEnabled) {
            println("[ERROR] [$name] $message")
            cause.printStackTrace()
        }
    }
}

/**
 * Pluggable logger factory for Exposed. Applications can override [factory] to route Exposed logs
 * into any logging framework on any platform.
 */
@OptIn(InternalApi::class)
object ExposedLoggerFactory {
    private val defaultLoggers = ConcurrentMap<String, ExposedLogger>()
    private val factoryRef = AtomicReference<((String) -> ExposedLogger)?>(null)

    var factory: (String) -> ExposedLogger
        get() = factoryRef.load() ?: { name ->
            defaultLoggers[name] ?: run {
                val created = DefaultExposedLogger(name)
                defaultLoggers.putIfAbsent(name, created) ?: created
            }
        }
        set(value) {
            factoryRef.store(value)
        }

    fun getLogger(name: String): ExposedLogger {
        val custom = factoryRef.load()
        if (custom != null) return custom(name)
        defaultLoggers[name]?.let { return it }
        val created = DefaultExposedLogger(name)
        return defaultLoggers.putIfAbsent(name, created) ?: created
    }
}
