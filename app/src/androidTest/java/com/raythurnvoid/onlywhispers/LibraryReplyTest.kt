package com.raythurnvoid.onlywhispers

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LibraryReplyTest {
    @Test
    fun acceptsOnlyTheExpectedReply() {
        val valid = """{"v":1,"n":1,"ok":true,"actions":["home"]}"""
        assertTrue(libraryReply(valid.toByteArray(), 1).allowed("home"))
        for (bad in listOf(valid.replace("1", "2"), valid.dropLast(1) + ""","n":1}""", valid + valid)) {
            assertTrue(runCatching { libraryReply(bad.toByteArray(), 1) }.isFailure)
        }
        assertTrue(runCatching { libraryReply(valid.toByteArray(), 2) }.isFailure)
        val old = """{"v":1,"n":1,"ok":false,"error":"unsupported"}"""
        val error = runCatching { libraryReply(old.toByteArray(), 1) }.exceptionOrNull()
        assertEquals("unsupported", (error as LaptopException).code)
    }
}
