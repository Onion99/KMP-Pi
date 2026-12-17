package dev.pi.tui.core

internal expect fun createNativeTuiLock(): TuiLock

internal expect fun createNativeSystemTerminal(columns: Int, rows: Int): Terminal

public actual fun createSystemTerminal(columns: Int, rows: Int): Terminal =
    createNativeSystemTerminal(columns = columns, rows = rows)

internal actual fun createTuiLock(): TuiLock = createNativeTuiLock()
