package com.raythurnvoid.onlywhispers

import android.media.MediaDataSource
import android.media.MediaPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** MediaPlayer can seek without a file or a copy of the recording. */
internal suspend fun Library.play(item: JSONObject, expanded: Boolean, elapsed: (Int) -> Unit) {
    val reply = call("audio.open", JSONObject().target(item).view(expanded))
    val length = reply.getString("byteLength").toLong()
    if (reply.getString("format") !in listOf("wav", "webm") || length <= 0) throw LaptopException("audio_gone")
    val stopped = AtomicBoolean()
    val reading = Job(currentCoroutineContext()[Job])
    val data = object : MediaDataSource() {
        private var start = 0L
        private var cached = ByteArray(0)
        override fun getSize() = length
        @Synchronized override fun close() {
            stopped.set(true)
            cached.fill(0)
            cached = ByteArray(0)
        }
        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (stopped.get() || position < 0) throw IOException()
            if (position >= length) return -1
            if (size == 0) return 0
            return try {
                if (position < start || position >= start + cached.size) {
                    cached = runBlocking(Dispatchers.IO + reading) { read(position, 65536) }
                    start = position
                }
                if (cached.isEmpty() || stopped.get()) throw IOException()
                val from = (position - start).toInt()
                val count = minOf(size, cached.size - from)
                cached.copyInto(buffer, offset, from, from + count)
                count
            } catch (_: Exception) {
                throw IOException()
            }
        }
    }
    val player = MediaPlayer()
    val complete = CompletableDeferred<Unit>()
    try {
        var started = false
        player.setOnPreparedListener {
            if (!stopped.get()) {
                it.start()
                started = true
            }
        }
        player.setOnCompletionListener { complete.complete(Unit) }
        player.setOnErrorListener { _, _, _ ->
            complete.completeExceptionally(LaptopException("audio_gone"))
            true
        }
        withContext(Dispatchers.IO) {
            player.setDataSource(data)
            player.prepareAsync()
        }
        while (!complete.isCompleted) {
            if (started) elapsed(player.currentPosition / 1000)
            delay(250)
        }
        complete.await()
    } finally {
        stopped.set(true)
        reading.cancel()
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            player.release()
            data.close()
        }
    }
}
