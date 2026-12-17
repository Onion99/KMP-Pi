package dev.pi.tui.core

internal actual fun createNativeSystemTerminal(columns: Int, rows: Int): Terminal =
    VirtualTerminal(columns = columns, rows = rows, isTty = false)
