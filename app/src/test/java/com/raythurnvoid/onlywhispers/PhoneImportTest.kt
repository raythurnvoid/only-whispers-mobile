package com.raythurnvoid.onlywhispers

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class PhoneImportTest {
    @Test fun cancelDuringReadStopsTheNextBlock() = cancelDuringRead(false)

    @Test fun cancelAtEndOfFileStopsFinish() = cancelDuringRead(true)

    private fun cancelDuringRead(last: Boolean) = runBlocking {
        var cancelled = false
        var sent = 0
        var finished = false
        val stream = object : ByteArrayInputStream(byteArrayOf(1, 2)) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if ((count < 0) == last) cancelled = true
                return count
            }
        }
        try {
            sendFile(stream, null, 2, { cancelled }) { pos, data ->
                sent++
                pos + data.size
            }
            finished = true
        } catch (error: LaptopException) {
            assertEquals("cancelled", error.code)
        }
        assertEquals("no block after Cancel", if (last) 1 else 0, sent)
        assertTrue("never finish after Cancel", !finished)
    }

    @Test
    fun unknownSizeAndShortReadsSendTheSameBytesInOrder() = runBlocking {
        val input = ByteArray(150000) { (it % 239).toByte() }
        var sent = 0
        val length = sendFile(ByteArrayInputStream(input), null, 150001) { offset, data ->
            assertEquals(sent.toLong(), offset)
            assertTrue(data.size in 1..65536)
            assertTrue(input.copyOfRange(sent, sent + data.size).contentEquals(data))
            sent += data.size
            sent.toLong()
        }
        assertEquals(150000L, length)
    }

    @Test
    fun aChangedLengthOrOffsetStopsBeforeFinish() {
        val input = ByteArray(8)
        for ((size, budget) in listOf(9L to 10L, 7L to 10L, null to 7L)) {
            assertThrows(LaptopException::class.java) {
                runBlocking {
                    sendFile(ByteArrayInputStream(input), size, budget) { pos, data -> pos + data.size }
                }
            }
        }
        assertThrows(NoAnswerException::class.java) {
            runBlocking { sendFile(ByteArrayInputStream(input), null, 8) { _, _ -> 7L } }
        }
    }
}
