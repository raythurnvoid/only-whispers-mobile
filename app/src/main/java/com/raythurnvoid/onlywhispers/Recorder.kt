package com.raythurnvoid.onlywhispers

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.log10
import java.util.concurrent.atomic.AtomicBoolean

/** Android did not give this app the sound of the microphone. */
class MicrophoneException(cause: Exception) : Exception(cause)

/** Records the microphone into memory only. Nothing is written to the phone's storage. [onSound] gets how loud each half of a part is. */
internal class Recorder(private val onSound: (first: Float, second: Float) -> Unit) {
    @Volatile
    var isStopped = false
        private set
    @Volatile var requestedAt = 0L
        private set
    @Volatile var firstAt = 0L
        private set

    fun stop() {
        isStopped = true
    }

    /** The recording ends with [stop], after ten minutes, or when the scope is cancelled. [take] keeps the sound too. */
    fun start(scope: CoroutineScope, take: TakeSound? = null): ReceiveChannel<ByteArray> {
        val sound = Channel<ByteArray>(Channel.UNLIMITED)
        take?.started = true
        scope.launch(Dispatchers.IO) {
            var microphone: Microphone? = null
            if (!inUse.compareAndSet(false, true)) {
                isStopped = true
                val error = MicrophoneException(IllegalStateException("Recording in progress"))
                take?.end(error)
                sound.close(error)
                return@launch
            }
            try {
                requestedAt = SystemClock.elapsedRealtime()
                microphone = Microphone()
                microphone.start()
                var parts = 0
                while (isActive && !isStopped && parts < MAX_PARTS) {
                    val part = ByteArray(PART_BYTES)
                    val size = microphone.read(part)
                    check(size > 0) { "The microphone stopped." }
                    if (parts == 0) firstAt = SystemClock.elapsedRealtime()
                    val half = size / 4 * 2
                    onSound(level(part, 0, half), level(part, half, size))
                    val bytes = part.copyOf(size)
                    take?.add(bytes)
                    sound.send(bytes)
                    parts++
                }
                take?.end()
                sound.close()
            } catch (error: Exception) {
                val problem = MicrophoneException(error)
                take?.end(problem)
                sound.close(problem)
            } finally {
                isStopped = true
                try {
                    microphone?.close()
                } finally {
                    inUse.set(false)
                }
            }
        }
        return sound
    }

    /** From 0 (-50 dB, a quiet room) to 1 (-8 dB, a very loud voice). In decibels the user sees a quiet voice too. */
    private fun level(part: ByteArray, start: Int, end: Int): Float {
        var sum = 0f
        for (i in start until end - 1 step 2) sum += abs((part[i + 1].toInt() shl 8) or (part[i].toInt() and 0xff))
        val average = sum / ((end - start) / 2) / 32_768
        return ((20 * log10(average) + 50) / 42).coerceIn(0f, 1f)
    }

    private companion object {
        val inUse = AtomicBoolean()
        /** 100 ms of 16 kHz, 16-bit, mono sound. */
        const val PART_BYTES = 3_200
        const val MAX_PARTS = 6_000
    }
}
