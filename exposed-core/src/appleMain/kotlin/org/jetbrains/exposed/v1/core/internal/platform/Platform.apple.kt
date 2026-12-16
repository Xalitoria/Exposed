@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import org.jetbrains.exposed.v1.core.InternalApi
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecSuccess
import platform.Security.kSecRandomDefault
import platform.posix.PTHREAD_MUTEX_RECURSIVE
import platform.posix.pthread_mutex_destroy
import platform.posix.pthread_mutex_init
import platform.posix.pthread_mutex_lock
import platform.posix.pthread_mutex_t
import platform.posix.pthread_mutex_unlock
import platform.posix.pthread_mutexattr_destroy
import platform.posix.pthread_mutexattr_init
import platform.posix.pthread_mutexattr_settype
import platform.posix.pthread_mutexattr_t
import kotlin.native.ref.createCleaner

@InternalApi
actual class PlatformLock actual constructor() {
    private val mutex = nativeHeap.alloc<pthread_mutex_t>().also { m ->
        try {
            memScoped {
                val attr = alloc<pthread_mutexattr_t>()
                check(pthread_mutexattr_init(attr.ptr) == 0) { "pthread_mutexattr_init failed" }
                try {
                    check(pthread_mutexattr_settype(attr.ptr, PTHREAD_MUTEX_RECURSIVE) == 0) {
                        "pthread_mutexattr_settype failed"
                    }
                    check(pthread_mutex_init(m.ptr, attr.ptr) == 0) { "pthread_mutex_init failed" }
                } finally {
                    pthread_mutexattr_destroy(attr.ptr)
                }
            }
        } catch (t: Throwable) {
            nativeHeap.free(m)
            throw t
        }
    }

    @Suppress("unused")
    private val cleaner = createCleaner(mutex) { m ->
        pthread_mutex_destroy(m.ptr)
        nativeHeap.free(m)
    }

    actual fun lock() {
        check(pthread_mutex_lock(mutex.ptr) == 0) { "pthread_mutex_lock failed" }
    }

    actual fun unlock() {
        check(pthread_mutex_unlock(mutex.ptr) == 0) { "pthread_mutex_unlock failed" }
    }
}

@InternalApi
actual fun secureRandomBytes(size: Int): ByteArray {
    require(size >= 0) { "size must be non-negative: $size" }
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned ->
        val status = SecRandomCopyBytes(kSecRandomDefault, size.convert(), pinned.addressOf(0))
        check(status == errSecSuccess) { "SecRandomCopyBytes failed with status=$status" }
    }
    return out
}
