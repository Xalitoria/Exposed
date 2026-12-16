package org.jetbrains.exposed.v1.core

import org.jetbrains.exposed.v1.core.internal.platform.ConcurrentMap
import kotlin.concurrent.atomics.AtomicBoolean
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
    isTraceEnabled: Boolean = false,
    isDebugEnabled: Boolean = false,
    isInfoEnabled: Boolean = false,
    isWarnEnabled: Boolean = true,
    isErrorEnabled: Boolean = true,
) : ExposedLogger {
    private val traceEnabled = AtomicBoolean(isTraceEnabled)
    private val debugEnabled = AtomicBoolean(isDebugEnabled)
    private val infoEnabled = AtomicBoolean(isInfoEnabled)
    private val warnEnabled = AtomicBoolean(isWarnEnabled)
    private val errorEnabled = AtomicBoolean(isErrorEnabled)

    override var isTraceEnabled: Boolean
        get() = traceEnabled.load()
        set(value) { traceEnabled.store(value) }
    override var isDebugEnabled: Boolean
        get() = debugEnabled.load()
        set(value) { debugEnabled.store(value) }
    override var isInfoEnabled: Boolean
        get() = infoEnabled.load()
        set(value) { infoEnabled.store(value) }
    override var isWarnEnabled: Boolean
        get() = warnEnabled.load()
        set(value) { warnEnabled.store(value) }
    override var isErrorEnabled: Boolean
        get() = errorEnabled.load()
        set(value) { errorEnabled.store(value) }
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
    private const val MAX_DEFAULT_LOGGERS = 256
    private const val DEFAULT_EXPOSED_LOGGER_NAME = "Exposed"

    private val defaultLoggers = ConcurrentMap<String, ExposedLogger>()
    private val defaultExposedLogger: ExposedLogger = DefaultExposedLogger(DEFAULT_EXPOSED_LOGGER_NAME).also {
        defaultLoggers[DEFAULT_EXPOSED_LOGGER_NAME] = it
    }
    private val factoryRef = AtomicReference<((String) -> ExposedLogger)?>(null)
    private val cachedCustomExposedLogger = AtomicReference<Pair<(String) -> ExposedLogger, ExposedLogger>?>(null)

    var factory: (String) -> ExposedLogger
        get() = factoryRef.load() ?: ::getOrCreateDefaultLogger
        set(value) {
            cachedCustomExposedLogger.store(null)
            factoryRef.store(value)
        }

    fun getLogger(name: String): ExposedLogger {
        val custom = factoryRef.load()
        if (custom != null) return custom(name)
        return getOrCreateDefaultLogger(name)
    }

    internal fun getExposedLogger(): ExposedLogger {
        val custom = factoryRef.load() ?: return defaultExposedLogger
        val cached = cachedCustomExposedLogger.load()
        if (cached != null && cached.first === custom) return cached.second
        val created = custom(DEFAULT_EXPOSED_LOGGER_NAME)
        cachedCustomExposedLogger.store(custom to created)
        return created
    }

    private fun getOrCreateDefaultLogger(name: String): ExposedLogger {
        defaultLoggers[name]?.let { return it }
        val created = DefaultExposedLogger(name)
        if (defaultLoggers.size >= MAX_DEFAULT_LOGGERS) {
            return created
        }
        return defaultLoggers.putIfAbsent(name, created) ?: created
    }
}
