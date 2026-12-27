package com.raythurnvoid.onlywhispers

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptCopyTest {
    private val writes = mutableListOf<String>()

    private fun save(value: String): CopyResult {
        writes.add(value)
        return CopyResult.Copied
    }

    @Test
    fun fullCopyKeepsEverythingIncludingSpaces() {
        val text = "  Start.\n" + "middle ".repeat(12000) + "End.  "
        assertEquals(CopyResult.Copied, copyText(text, write = ::save))
        assertEquals(listOf(text), writes)
    }

    @Test
    fun selectionCopiesOnlyTheChosenSentenceInEitherDirection() {
        val sentence = "Café. 雨が降る 🌦️"
        val text = "Before. $sentence After."
        val start = text.indexOf(sentence)
        val end = start + sentence.length
        assertEquals(CopyResult.Copied, copyText(text, start, end, ::save))
        assertEquals(CopyResult.Copied, copyText(text, end, start, ::save))
        assertEquals(listOf(sentence, sentence), writes)
    }

    @Test
    fun refusedWholeAndRangeWriteNothingUntilASmallerCopy() {
        val text = "Small. " + "x".repeat(530000)
        assertEquals(CopyResult.TooLong, copyText(text, write = ::save))
        assertEquals(CopyResult.TooLong, copyText(text, 7, text.length, ::save))
        assertEquals(emptyList<String>(), writes)
        assertEquals(CopyResult.Copied, copyText(text, 0, 6, ::save))
        assertEquals(listOf("Small."), writes)
    }

    @Test
    fun deniedClipboardAndMissingSelectionNeverReportSuccess() {
        assertEquals(CopyResult.Failed, copyText("No", 1, 1, ::save))
        assertEquals(CopyResult.Failed, copyText("No", -1, -1, ::save))
        assertEquals(CopyResult.Failed, copyText("No") { throw SecurityException() })
        assertEquals(CopyResult.Failed, copyText("No") { CopyResult.Failed })
        assertEquals(CopyResult.TooLong, copyText("No", 0, 1) { CopyResult.TooLong })
        assertEquals(emptyList<String>(), writes)
    }
}
