package com.raythurnvoid.onlywhispers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One take. Opening the picker can interrupt a search, never a stream. Runs on the keyboard thread. */
internal class KeyboardRoute {
    private var choice: CompletableDeferred<Unit>? = null
    private var attempt: Deferred<String>? = null
    val picking get() = choice != null
    var destination: PairedLaptop? = null
        private set

    fun pick() {
        choice = CompletableDeferred()
        if (destination == null) {
            attempt?.cancel()
            attempt = null
        }
    }

    fun resume() {
        choice?.complete(Unit)
        choice = null
    }

    suspend fun handOff(computer: PairedLaptop) {
        currentCoroutineContext().ensureActive()
        destination = computer
    }

    suspend fun run(send: suspend () -> String): String = coroutineScope {
        var text: String? = null
        while (text == null) {
            while (picking) choice?.await()
            val search = async {
                try {
                    send()
                } catch (error: Exception) {
                    ensureActive() // Ignore a late failure from a cancelled connection too.
                    throw error
                }
            }
            attempt = search
            search.join()
            if (attempt != null) text = search.await()
        }
        text
    }
}
