@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package dev.pik.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.winhttp.WinHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.http.Url
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.free
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import platform.windows.CRITICAL_SECTION
import platform.windows.DeleteCriticalSection
import platform.windows.EnterCriticalSection
import platform.windows.FILETIME
import platform.windows.GetSystemTimeAsFileTime
import platform.windows.InitializeCriticalSection
import platform.windows.LeaveCriticalSection
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

private const val WINDOWS_TO_UNIX_EPOCH_HUNDRED_NS: Long = 116_444_736_000_000_000L

internal actual fun createNativeHttpClient(): HttpClient = HttpClient(WinHttp) {
    followRedirects = false
    install(HttpTimeout) {
        requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
        connectTimeoutMillis = 30_000L
    }
    engine {
        val noProxyAll = (getEnv("NO_PROXY") ?: getEnv("no_proxy"))
            ?.split(',')?.any { it.trim() == "*" } == true
        if (!noProxyAll) {
            val proxyUrl = getEnv("HTTPS_PROXY")
                ?: getEnv("https_proxy")
                ?: getEnv("HTTP_PROXY")
                ?: getEnv("http_proxy")
            if (!proxyUrl.isNullOrBlank()) {
                runCatching { proxy = ProxyBuilder.http(Url(proxyUrl.trim())) }
            }
        }
    }
}

internal actual fun nativeCurrentTimeMillis(): Long = memScoped {
    val ft = alloc<FILETIME>()
    GetSystemTimeAsFileTime(ft.ptr)
    val high = ft.dwHighDateTime.toLong() and 0xFFFFFFFFL
    val low = ft.dwLowDateTime.toLong() and 0xFFFFFFFFL
    val hundredNs = (high shl 32) or low
    (hundredNs - WINDOWS_TO_UNIX_EPOCH_HUNDRED_NS) / 10_000L
}

private class WindowsPikLock : PikLock {
    private val section: CRITICAL_SECTION = nativeHeap.alloc<CRITICAL_SECTION>().also { cs ->
        InitializeCriticalSection(cs.ptr)
    }

    @Suppress("unused")
    private val cleaner = createCleaner(section) { cs ->
        DeleteCriticalSection(cs.ptr)
        nativeHeap.free(cs)
    }

    override fun <T> withLock(block: () -> T): T {
        EnterCriticalSection(section.ptr)
        return try {
            block()
        } finally {
            LeaveCriticalSection(section.ptr)
        }
    }
}

internal actual fun createNativePikLock(): PikLock = WindowsPikLock()
