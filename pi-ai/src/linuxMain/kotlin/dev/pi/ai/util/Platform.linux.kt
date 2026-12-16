@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.posix.gettimeofday
import platform.posix.timeval

internal actual fun createNativeHttpClient(): HttpClient = HttpClient(CIO) {
    engine {
        requestTimeout = 0L
    }
}

internal actual fun nativeCurrentTimeMillis(): Long = memScoped {
    val tv = alloc<timeval>()
    gettimeofday(tv.ptr, null)
    tv.tv_sec * 1000L + tv.tv_usec / 1000L
}
