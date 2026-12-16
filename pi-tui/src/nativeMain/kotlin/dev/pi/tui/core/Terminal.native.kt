package dev.pi.tui.core

public actual fun createSystemTerminal(columns: Int, rows: Int): Terminal =
    VirtualTerminal(columns = columns, rows = rows, isTty = false)

internal actual fun createTuiLock(): TuiLock = object : TuiLock {
    override fun <T> withLock(block: () -> T): T = block()
}
