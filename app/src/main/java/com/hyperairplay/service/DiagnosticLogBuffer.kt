package com.hyperairplay.service

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

object DiagnosticLogBuffer {
    private const val MAX_LINES = 250
    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun append(line: String) {
        val stamped = synchronized(lock) {
            val ts = fmt.format(Date())
            val entry = "$ts $line"
            if (lines.size >= MAX_LINES) {
                lines.removeFirst()
            }
            lines.addLast(entry)
            entry
        }
        for (l in listeners) {
            runCatching { l() }
        }
    }

    fun snapshotText(): String = synchronized(lock) {
        lines.joinToString("\n")
    }

    fun clear() {
        synchronized(lock) { lines.clear() }
        for (l in listeners) {
            runCatching { l() }
        }
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }
}
