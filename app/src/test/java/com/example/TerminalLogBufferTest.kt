package com.example

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLogBufferTest {

    @Test
    fun formatsPlainTextWithAndWithoutTimestamps() {
        val buffer = TerminalLogBuffer()
        buffer.add(LogEntry(timestampMs = 0L, kind = EntryKind.RX, text = "hello pico"))
        buffer.add(LogEntry(timestampMs = 0L, kind = EntryKind.TX, text = "ping"))

        val withoutTime = buffer.toPlainText(showTimestamps = false)
        assertEquals("hello pico\n> ping", withoutTime)

        val withTime = buffer.toPlainText(showTimestamps = true)
        assertTrue(withTime.contains("] hello pico"))
        assertTrue(withTime.contains("] > ping"))
    }

    @Test
    fun enforcesMaxEntryBound() {
        val buffer = TerminalLogBuffer(maxEntries = 3, maxChars = 10_000)
        buffer.add(LogEntry(1L, EntryKind.RX, "one"))
        buffer.add(LogEntry(2L, EntryKind.RX, "two"))
        buffer.add(LogEntry(3L, EntryKind.RX, "three"))
        buffer.add(LogEntry(4L, EntryKind.RX, "four"))

        assertEquals(3, buffer.size)
        assertEquals("two\nthree\nfour", buffer.toPlainText(showTimestamps = false))
    }

    @Test
    fun clearEmptiesBuffer() {
        val buffer = TerminalLogBuffer()
        buffer.add(LogEntry(1L, EntryKind.SYS, "connected"))
        assertFalse(buffer.isEmpty())
        buffer.clear()
        assertTrue(buffer.isEmpty())
        assertEquals("", buffer.toPlainText(showTimestamps = false))
    }
}
