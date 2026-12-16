@file:OptIn(ExperimentalForeignApi::class)

package dev.pi.ai.util

import io.ktor.client.HttpClient
import io.ktor.client.engine.winhttp.WinHttp
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import platform.windows.FILETIME
import platform.windows.GetSystemTimeAsFileTime

private const val WINDOWS_TO_UNIX_EPOCH_HUNDRED_NS: Long = 116_444_736_000_000_000L

internal actual fun createNativeHttpClient(): HttpClient = HttpClient(WinHttp)

internal actual fun nativeCurrentTimeMillis(): Long = memScoped {
    val ft = alloc<FILETIME>()
    GetSystemTimeAsFileTime(ft.ptr)
    val high = ft.dwHighDateTime.toLong() and 0xFFFFFFFFL
    val low = ft.dwLowDateTime.toLong() and 0xFFFFFFFFL
    val hundredNs = (high shl 32) or low
    (hundredNs - WINDOWS_TO_UNIX_EPOCH_HUNDRED_NS) / 10_000L
}
