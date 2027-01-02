@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package dev.pik.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.cio.CIO
import io.ktor.http.Url
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.free
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import platform.posix.PTHREAD_MUTEX_RECURSIVE
import platform.posix.gettimeofday
import platform.posix.pthread_mutex_destroy
import platform.posix.pthread_mutex_init
import platform.posix.pthread_mutex_lock
import platform.posix.pthread_mutex_t
import platform.posix.pthread_mutex_unlock
import platform.posix.pthread_mutexattr_destroy
import platform.posix.pthread_mutexattr_init
import platform.posix.pthread_mutexattr_settype
import platform.posix.pthread_mutexattr_t
import platform.posix.timeval
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

internal actual fun createNativeHttpClient(): HttpClient = HttpClient(CIO) {
    followRedirects = false
    engine {
        requestTimeout = 0L
        val noProxyAll = (getEnv("NO_PROXY") ?: getEnv("no_proxy"))
            ?.split(',')?.any { it.trim() == "*" } == true
        if (!noProxyAll) {
            listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
                .firstNotNullOfOrNull { name -> getEnv(name)?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } }
                ?.let { proxyUrl -> runCatching { proxy = ProxyBuilder.http(Url(proxyUrl)) } }
        }
    }
}

internal actual fun nativeCurrentTimeMillis(): Long = memScoped {
    val tv = alloc<timeval>()
    gettimeofday(tv.ptr, null)
    tv.tv_sec * 1000L + tv.tv_usec / 1000L
}

private class LinuxPikLock : PikLock {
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

internal actual fun createNativePikLock(): PikLock = LinuxPikLock()
