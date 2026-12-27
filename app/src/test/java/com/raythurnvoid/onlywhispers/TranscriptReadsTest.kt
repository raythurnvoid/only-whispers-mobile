package com.raythurnvoid.onlywhispers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranscriptReadsTest {
    private val writes = mutableListOf<String>()
    private val reads = TranscriptReads { writes.add(it); CopyResult.Copied }
    private val first = TranscriptPart("First. ", "4", null, "two")
    private val last = TranscriptPart("Café 🌻. End.", "4", "one", null)

    @Test
    fun listAndLaterRawSectionBothCopyFromTheStart() = runBlocking {
        val requests = mutableListOf<Pair<String, String?>>()
        for ((entry, field) in listOf(first to "text", last to "raw")) {
            val shown = reads.read { entry }!!
            val result = reads.whole(shown, field) { name, token ->
                requests.add(name to token)
                if (token == null) first else last
            }
            assertEquals(CopyResult.Copied, result)
        }
        assertEquals(listOf("text" to "two", "raw" to null, "raw" to "two"), requests)
        assertEquals(listOf(first.value + last.value, first.value + last.value), writes)
    }

    @Test
    fun newerSentenceWinsWhileWholeCopyWaitsForALaterSection() = runBlocking {
        val pending = CompletableDeferred<TranscriptPart>()
        val full = async(start = CoroutineStart.UNDISPATCHED) {
            reads.whole(first, "text") { _, _ -> pending.await() }
        }
        assertEquals(CopyResult.Copied, reads.copy("A. Café 🌻. End.", 3, 11))
        pending.complete(last)
        assertNull(full.await())
        assertEquals(listOf("Café 🌻."), writes)
    }

    @Test
    fun newTextOrRecordingDiscardsDelayedListReadAndCopy() = runBlocking {
        for (copy in listOf(true, false)) {
            val pending = CompletableDeferred<TranscriptPart>()
            val read = async(start = CoroutineStart.UNDISPATCHED) {
                val item = reads.read { pending.await() } ?: return@async null
                if (copy) reads.whole(item, "text") { _, _ -> last }
                item
            }
            reads.leave()
            pending.complete(first)
            assertNull(read.await())
        }
        assertEquals(emptyList<String>(), writes)
    }

    @Test
    fun pagingKeepsPendingRowCopy() = runBlocking {
        val pending = CompletableDeferred<TranscriptPart>()
        val row = async(start = CoroutineStart.UNDISPATCHED) {
            val shown = reads.read { pending.await() } ?: return@async null
            reads.whole(shown, "text") { _, _ -> last }
        }
        reads.load()
        pending.complete(first)
        assertEquals(CopyResult.Copied, row.await())
        assertEquals(listOf(first.value + last.value), writes)
    }

    @Test
    fun refreshKeepsPendingWholeCopy() = runBlocking {
        val pending = CompletableDeferred<TranscriptPart>()
        val copy = async(start = CoroutineStart.UNDISPATCHED) {
            reads.whole(first, "text") { _, _ -> pending.await() }
        }
        reads.load()
        pending.complete(last)
        assertEquals(CopyResult.Copied, copy.await())
        assertEquals(listOf(first.value + last.value), writes)
    }

    @Test
    fun refreshCannotRescueAnOldCopyAfterNavigationOrRevisionChange() = runBlocking {
        val navigated = reads.whole(first, "text") { _, _ ->
            reads.load()
            reads.leave()
            last
        }
        assertNull(navigated)
        val changed = reads.whole(first, "raw") { _, _ ->
            reads.load()
            last.copy(rev = "5")
        }
        assertEquals(CopyResult.Failed, changed)
        assertEquals(emptyList<String>(), writes)
    }

    @Test
    fun enterEditCancelsAnInFlightWholeCopy() = runBlocking {
        val pending = CompletableDeferred<TranscriptPart>()
        val full = async(start = CoroutineStart.UNDISPATCHED) {
            reads.whole(first, "raw") { _, _ -> pending.await() }
        }
        reads.leave()
        pending.complete(last)
        assertNull(full.await())
        assertEquals(emptyList<String>(), writes)
    }

    @Test
    fun lateConflictDoesNotReplaceNewEditorButRevocationStillWins() = runBlocking {
        val stale = reads.read { reads.leave(); throw LaptopException("stale") }
        assertNull(stale)
        val error = runCatching {
            reads.whole(first, "text") { _, _ -> reads.leave(); throw LaptopException("denied") }
        }.exceptionOrNull()
        assertEquals("denied", (error as LaptopException).code)
    }

    @Test
    fun refuseMixedVersionsOrOversizedPartsAndKeepSelectionAvailable() = runBlocking {
        val stale = reads.whole(first, "text") { _, _ -> last.copy(rev = "5") }
        assertEquals(CopyResult.Failed, stale)
        var pages = 0
        val size = reads.whole(first, "raw") { _, _ ->
            pages++
            TranscriptPart("x".repeat(32768), "4", "earlier", if (pages < 16) "later" else null)
        }
        assertEquals(CopyResult.TooLong, size)
        assertEquals(emptyList<String>(), writes)
        assertEquals(CopyResult.Copied, reads.copy(first.value, 0, 6))
        assertEquals(CopyResult.Copied, reads.copy("Fresh result."))
        assertEquals(listOf("First.", "Fresh result."), writes)
    }
}
