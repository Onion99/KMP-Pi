package dev.pi.tui.core

internal expect fun createNativeTuiLock(): TuiLock

public actual fun createSystemTerminal(columns: Int, rows: Int): Terminal =
    VirtualTerminal(columns = columns, rows = rows, isTty = false)

internal actual fun createTuiLock(): TuiLock = createNativeTuiLock()
