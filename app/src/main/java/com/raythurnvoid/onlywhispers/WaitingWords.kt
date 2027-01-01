package com.raythurnvoid.onlywhispers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Sends the words from maranza-type to the Dictionary of a computer. Each computer has its own. Main thread only. */
internal object WaitingWords {
    /** A computer accepts one library connection of this phone. Home holds this while it connects. */
    val turn = Mutex()
    /** While Home is open, the words use its connection. */
    var home: Pair<PairedLaptop, LibraryControl>? = null
    private const val TRIES = 3
    /** The computer allows 12 changes in a minute. */
    private const val PAUSE_MS = 5_000L
    private val REFUSED = listOf("invalid", "duplicate", "too_large")

    /** What fails stays saved until the computer is ready the next time. */
    suspend fun send(pairing: Pairing, laptop: PairedLaptop, connect: suspend (PairedLaptop) -> LibraryControl) {
        var oneByOne = false
        repeat(TRIES) { attempt ->
            if (attempt > 0) delay(PAUSE_MS)
            turn.withLock {
                val words = pairing.words(laptop)
                if (words.isEmpty()) return
                var own: LibraryControl? = null
                try {
                    val open = home?.takeIf { it.first.id == laptop.id }?.second
                    if (open == null) withTimeoutOrNull(Laptop.RELAY_MS) { own = connect(laptop) }
                    val link = open ?: own ?: return
                    if (!link.hello.allowed("changeWords")) throw LaptopException("denied")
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
                    if (code == "denied") pairing.removeWords(laptop, words)
                    if (code != "busy" && code != "stale") return
                } finally {
                    own?.close()
                }
            }
        }
    }
}
