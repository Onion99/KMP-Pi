@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package dev.pik.tui.core

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.free
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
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
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

private class LinuxRecursiveMutexLock : TuiLock {
    private val mutex: pthread_mutex_t = nativeHeap.alloc<pthread_mutex_t>().also { m ->
        memScoped {
            val attr = alloc<pthread_mutexattr_t>()
            pthread_mutexattr_init(attr.ptr)
            pthread_mutexattr_settype(attr.ptr, PTHREAD_MUTEX_RECURSIVE.toInt())
            pthread_mutex_init(m.ptr, attr.ptr)
            pthread_mutexattr_destroy(attr.ptr)
        }
    }

    @Suppress("unused")
    private val cleaner = createCleaner(mutex) { m ->
        pthread_mutex_destroy(m.ptr)
        nativeHeap.free(m)
    }

    override fun <T> withLock(block: () -> T): T {
        pthread_mutex_lock(mutex.ptr)
        return try {
            block()
        } finally {
            pthread_mutex_unlock(mutex.ptr)
        }
    }
}

internal actual fun createNativeTuiLock(): TuiLock = LinuxRecursiveMutexLock()
