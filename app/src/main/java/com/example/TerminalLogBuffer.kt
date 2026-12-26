package com.example

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class EntryKind {
    RX,
    TX,
    SYS,
    ERR,
}

enum class LineEnding(val label: String, val sequence: String) {
    LF("LF", "\n"),
    CRLF("CRLF", "\r\n"),
    CR("CR", "\r"),
    NONE("None", "");

    companion object {
        fun fromName(name: String?): LineEnding =
            entries.firstOrNull { it.name == name } ?: LF
    }
}

data class LogEntry(
    val timestampMs: Long,
    val kind: EntryKind,
    val text: String,
)

/**
 * Bounded in-memory ring buffer for terminal lines. Keeps memory tiny even during
 * sustained high-rate Pico output while allowing instant retroactive timestamp toggling
 * and plain-text clipboard export.
 */
class TerminalLogBuffer(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxChars: Int = DEFAULT_MAX_CHARS,
) {
    private val items = ArrayDeque<LogEntry>()
    private var totalChars = 0

    val size: Int
        get() = items.size

    fun isEmpty(): Boolean = items.isEmpty()

    fun add(entry: LogEntry) {
        items.addLast(entry)
        totalChars += entry.text.length
        while (items.size > maxEntries || (totalChars > maxChars && items.size > 1)) {
            val removed = items.removeFirst()
            totalChars -= removed.text.length
        }
    }

    fun clear() {
        items.clear()
        totalChars = 0
    }

    fun snapshot(): List<LogEntry> = items.toList()

    fun toPlainText(showTimestamps: Boolean): String {
        if (items.isEmpty()) return ""
        val sb = StringBuilder(totalChars + items.size * 18)
        items.forEachIndexed { index, entry ->
            if (index > 0) sb.append('\n')
            sb.append(formatLine(entry, showTimestamps))
        }
        return sb.toString()
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 2000
        const val DEFAULT_MAX_CHARS = 200_000

        private val timeFormat = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat =
                SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        }

        fun formatTimestamp(timestampMs: Long): String =
            timeFormat.get()?.format(Date(timestampMs)) ?: "00:00:00.000"

        fun formatPrefix(entry: LogEntry): String = when (entry.kind) {
            EntryKind.TX -> "> "
            EntryKind.SYS -> "# "
            EntryKind.ERR -> "! "
            EntryKind.RX -> ""
        }

        fun formatLine(entry: LogEntry, showTimestamps: Boolean): String {
            val prefix = formatPrefix(entry)
            return if (showTimestamps) {
                "[${formatTimestamp(entry.timestampMs)}] $prefix${entry.text}"
            } else {
                "$prefix${entry.text}"
            }
        }
    }
}
