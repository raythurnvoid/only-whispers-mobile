package com.raythurnvoid.onlywhispers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Sends the words from maranza-type to the Dictionary of a computer. Each computer has its own. Main thread only. */
internal object WaitingWords {
    /** A computer accepts one library connection of this phone. */
    private val turn = Mutex()
    private var dial: Job? = null
    private var homesWaiting = 0
    /** While Home is open, the words use its connection. */
    var home: Pair<PairedLaptop, LibraryControl>? = null
    private const val TRIES = 3
    private const val DIAL_MS = 12_000L
    /** The computer allows 12 changes in a minute. */
    private const val PAUSE_MS = 5_000L
    private val REFUSED = listOf("invalid", "duplicate", "too_large")

    /** Home waits for words on their way, but not for the search of a computer that may be gone. */
    suspend fun <T> connectHome(connect: suspend () -> T): T {
        homesWaiting++
        try {
            dial?.cancel()
            turn.lock()
        } finally {
            homesWaiting--
        }
        try {
            return connect()
        } finally {
            turn.unlock()
        }
    }

    /** What fails stays saved until the computer is ready the next time. */
    suspend fun send(pairing: Pairing, laptop: PairedLaptop, connect: suspend (PairedLaptop) -> LibraryControl) {
        var oneByOne = false
        repeat(TRIES) { attempt ->
            if (attempt > 0) delay(PAUSE_MS)
            turn.withLock {
                val words = pairing.words(laptop)
                if (words.isEmpty()) return
                if (homesWaiting > 0) return@withLock
                var own: LibraryControl? = null
                try {
                    val open = home?.takeIf { it.first.id == laptop.id }?.second
                    if (open == null) coroutineScope {
                        dial = launch { withTimeoutOrNull(DIAL_MS) { own = connect(laptop) } }
                    }
                    val link = open ?: own ?: return@withLock
                    if (!link.hello.allowed("changeWords")) {
                        pairing.removeWords(laptop, words)
                        return
                    }
                    for (part in words.chunked(if (oneByOne) 1 else words.size)) {
                        try {
                            // Sending a word again is safe: the computer skips the words that it has.
                            link.text("words.add", JSONObject().put("operation", operationId())
                                .put("d", link.call("changes").getString("d")), "words", part.joinToString("\n"))
                        } catch (error: LaptopException) {
                            if (error.code !in REFUSED) throw error
                            // One bad word stops the whole part. The computer can also close the connection, so open a new one.
                            if (part.size > 1) {
                                oneByOne = true
                                return@withLock
                            }
                        }
                        pairing.removeWords(laptop, part)
                    }
                    return
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val code = (error as? LaptopException)?.code
                    if (code != "busy" && code != "stale") return
                } finally {
                    own?.close()
                }
            }
        }
    }
}
