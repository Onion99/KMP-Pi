@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package dev.pik.tui.core

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.free
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.ptr
import platform.windows.CRITICAL_SECTION
import platform.windows.DeleteCriticalSection
import platform.windows.EnterCriticalSection
import platform.windows.InitializeCriticalSection
import platform.windows.LeaveCriticalSection
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner

private class WindowsCriticalSectionLock : TuiLock {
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

internal actual fun createNativeTuiLock(): TuiLock = WindowsCriticalSectionLock()
