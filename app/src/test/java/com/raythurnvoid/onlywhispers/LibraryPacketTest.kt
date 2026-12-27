package com.raythurnvoid.onlywhispers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer

class LibraryPacketTest {
    @Test
    fun rejectsBadSizesBeforeAllocating() {
        fun size(n: Int) = librarySize(ByteBuffer.allocate(4).putInt(n).array())
        assertEquals(2, size(2))
        assertEquals(262144, size(262144))
        for (n in listOf(-1, 0, 1, 262145, Int.MAX_VALUE)) {
            assertThrows(NoAnswerException::class.java) { size(n) }
        }
    }
}
