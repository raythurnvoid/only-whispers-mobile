package com.raythurnvoid.onlywhispers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

/** The sound of one take, in memory only. The phone can still write its text when the computer fails. */
internal class TakeSound {
    private val parts = mutableListOf<ByteArray>()
    private var isOver = false
    /** A microphone was opened for this take. It must never open a second one. */
    var started = false
    @Volatile var failure: Exception? = null
        private set
    /** The recording ended, also when it failed. */
    val ended = CompletableDeferred<Unit>()
    /** The text comes from this phone. */
    var isLocal = false

    @Synchronized fun add(part: ByteArray) {
        if (!isOver) parts += part
    }

    fun end(error: Exception? = null) {
        failure = error
        ended.complete(Unit)
    }

    /** The keyboard can send sound for longer than the take lives. */
    @Synchronized fun drop() {
        isOver = true
        parts.clear()
    }

    @get:Synchronized val milliseconds get() = parts.sumOf { it.size } / 32L

    /** A pipe can split a sample of two bytes, so its first byte waits for the next part. */
    @Synchronized fun samples(): Sequence<FloatArray> {
        val parts = parts.toList()
        return sequence {
            var half = ByteArray(0)
            for (part in parts) {
                val bytes = half + part
                yield(FloatArray(bytes.size / 2) {
                    ((bytes[2 * it + 1].toInt() shl 8) or (bytes[2 * it].toInt() and 0xff)) / 32_768f
                })
                half = if (bytes.size % 2 == 0) ByteArray(0) else byteArrayOf(bytes.last())
            }
        }
    }
}

/**
 * In Automatic mode both keyboards try the computer, then this phone. Null when neither can record, empty text for silence.
 * [computer] gives null when no computer answers before the recording. [recordHere] opens the microphone for this phone.
 * [onLocal] runs when this phone takes over, also from a computer that failed.
 */
internal suspend fun textFor(
    take: TakeSound,
    phoneOnly: Boolean,
    computer: suspend () -> String?,
    recordHere: suspend () -> Unit,
    onLocal: () -> Unit = {},
): String? = try {
    val wasReady = PhoneSpeech.hold()
    if (phoneOnly && !wasReady) throw ModelUnavailableException()
    // Also when the user removes the model during the take.
    fun isReady() = wasReady || PhoneSpeech.isReady
    supervisorScope {
        if (wasReady) PhoneSpeech.load()
        val answer = CompletableDeferred<String?>()
        // A failed computer must not end the recording. Closing its connection must not hold up the phone.
        val call = launch {
            try {
                answer.complete(if (phoneOnly) null else computer())
            } catch (error: Exception) {
                answer.completeExceptionally(error)
            }
        }
        val limit = launch {
            fun giveUp() {
                // This is no Cancel by the user: the computer keeps its text.
                if (isReady() && answer.completeExceptionally(NoAnswerException())) call.cancel()
            }
            launch {
                delay(SEARCH_MS)
                if (!take.started) giveUp()
            }
            take.ended.await()
            delay(TEXT_MS + take.milliseconds / 10)
            giveUp()
        }
        var problem: Exception? = null
        try {
            answer.await()?.let { return@supervisorScope it }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (error is LaptopException && error.code == "no_speech") return@supervisorScope ""
            problem = error
        } finally {
            limit.cancel()
        }
        if (!isReady()) {
            if (problem != null) throw problem
            return@supervisorScope null
        }
        take.isLocal = true
        onLocal()
        if (!take.started) {
            problem = null
            recordHere()
        }
        take.ended.await()
        val text = try {
            if (take.milliseconds == 0L) "" else PhoneSpeech.text(take)
        } catch (error: PhoneSpeechException) {
            throw problem ?: error
        }
        // An empty result cannot tell us whether a failed recording lost speech.
        if (text.isEmpty()) {
            take.failure?.let { throw it }
            problem?.let { throw it }
        }
        text
    }
} finally {
    take.drop()
    PhoneSpeech.release()
}

/** For a search without the background checks, and for a computer that connects but does not take the sound. */
private const val SEARCH_MS = 5_000L
/** After Stop, a computer gets this time and one tenth of the length of the take. */
private const val TEXT_MS = 10_000L
