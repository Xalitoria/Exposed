@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package org.jetbrains.exposed.v1.core.internal.platform

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import org.jetbrains.exposed.v1.core.InternalApi
import platform.windows.BCRYPT_USE_SYSTEM_PREFERRED_RNG
import platform.windows.BCryptGenRandom
import platform.windows.CRITICAL_SECTION
import platform.windows.DeleteCriticalSection
import platform.windows.EnterCriticalSection
import platform.windows.InitializeCriticalSection
import platform.windows.LeaveCriticalSection
import kotlin.native.ref.createCleaner

@InternalApi
actual class PlatformLock actual constructor() {
    private val cs = nativeHeap.alloc<CRITICAL_SECTION>().also { section ->
        InitializeCriticalSection(section.ptr)
    }

    @Suppress("unused")
    private val cleaner = try {
        createCleaner(cs) { section ->
            DeleteCriticalSection(section.ptr)
            nativeHeap.free(section)
        }
    } catch (t: Throwable) {
        DeleteCriticalSection(cs.ptr)
        nativeHeap.free(cs)
        throw t
    }

    actual fun lock() {
        EnterCriticalSection(cs.ptr)
    }

    actual fun unlock() {
        LeaveCriticalSection(cs.ptr)
    }
}

@InternalApi
actual fun secureRandomBytes(size: Int): ByteArray {
    require(size >= 0) { "size must be non-negative: $size" }
    if (size == 0) return ByteArray(0)
    val out = ByteArray(size)
    out.usePinned { pinned ->
        val status = BCryptGenRandom(
            null,
            pinned.addressOf(0).reinterpret(),
            size.convert(),
            BCRYPT_USE_SYSTEM_PREFERRED_RNG.convert()
        )
        check(status == 0) { "BCryptGenRandom failed with NTSTATUS=$status" }
    }
    return out
}
