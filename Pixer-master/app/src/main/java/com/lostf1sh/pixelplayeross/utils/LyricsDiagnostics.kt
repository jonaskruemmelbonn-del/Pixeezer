package com.lostf1sh.pixelplayeross.utils

/** Tiny hook so low-level lyrics code can surface a short status message to the UI (temporary diagnostics). */
object LyricsDiagnostics {
    @Volatile
    var sink: ((String) -> Unit)? = null

    fun report(message: String) {
        sink?.invoke(message)
    }
}
