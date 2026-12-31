package com.raythurnvoid.onlywhispers

import android.content.Context
import android.util.Log

/**
 * Only in the test build (-PmadeUpSound). It plays the made-up sentence of speech.pcm, then silence. This build has no
 * code for the real microphone, so no test can record the room.
 */
internal class Microphone : AutoCloseable {
    // The file is compressed in the APK, so a read from it can stop early.
    private val sound = Microphone::class.java.getResourceAsStream("/speech.pcm")!!.use { it.readBytes() }.inputStream()

    fun start() {
        Log.i("LostFocus", "sound starts")
    }

    fun read(part: ByteArray): Int {
        // 16 kHz, 16-bit, mono sound has 32 bytes for each millisecond.
        Thread.sleep(part.size / 32L)
        part.fill(0)
        sound.read(part)
        return part.size
    }

    override fun close() {
        // With "first has text" of LostFocusActivity this shows how long the user waits.
        Log.i("LostFocus", "sound ends")
        sound.close()
    }

    companion object {
        const val real = false
        fun isAllowed(context: Context) = true
    }
}
