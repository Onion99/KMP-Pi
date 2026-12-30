package dev.pik.tui.core

import java.util.concurrent.locks.ReentrantLock

public actual fun createSystemTerminal(columns: Int, rows: Int): Terminal =
    VirtualTerminal(columns = columns, rows = rows, isTty = false)

internal actual fun createTuiLock(): TuiLock = object : TuiLock {
    private val lock = ReentrantLock()
    override fun <T> withLock(block: () -> T): T {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }
}
