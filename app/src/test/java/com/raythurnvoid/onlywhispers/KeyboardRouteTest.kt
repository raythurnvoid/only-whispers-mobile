package com.raythurnvoid.onlywhispers

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class KeyboardRouteTest {
    private val first = PairedLaptop("Studio", "", selected = true)
    private val other = PairedLaptop("Office", "")
    private val route = KeyboardRoute()

    @Test(timeout = 5000) fun stopDuringChoiceKeepsAllUnsentSoundAndRejectsLateConnection() = runBlocking {
        val sound = Channel<Int>(Channel.UNLIMITED)
        val started = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        val sent = mutableListOf<PairedLaptop>()
        val result = async {
            route.run {
                val target = if (started.complete(Unit)) {
                    // This connection finishes after cancellation.
                    withContext(NonCancellable) { late.await() }
                    first
                } else other
                route.handOff(target)
                sent += target
                sound.toList().joinToString()
            }
        }
        sound.send(1)
        started.await()
        route.pick()
        sound.send(2)
        sound.close()
        route.resume()
        late.complete(Unit)
        val text = result.await()
        assertEquals("only Office receives the unsent take", listOf(other), sent)
        assertEquals("1, 2", text)
        assertEquals(other, route.destination)
    }

    @Test(timeout = 5000) fun oldSearchFailureDoesNotCancelTheNewChoice() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val result = async {
            route.run {
                if (started.complete(Unit)) {
                    try {
                        awaitCancellation()
                    } finally {
                        throw NoAnswerException()
                    }
                }
                route.handOff(other)
                "Only Office"
            }
        }
        started.await()
        route.pick()
        route.resume()
        assertEquals("Only Office", result.await())
    }

    @Test(timeout = 5000) fun openingChoicesAfterHandoffKeepsTheOriginalResult() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<String>()
        var sends = 0
        val result = async {
            route.run {
                route.handOff(first)
                sends++
                started.complete(Unit)
                stop.await()
            }
        }
        started.await()
        route.pick()
        stop.complete("One result")
        assertEquals("One result", result.await())
        assertEquals(1, sends)
    }

    @Test(timeout = 5000) fun cancelWithPickerOpenDoesNotRestart() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var attempts = 0
        val result = async {
            route.run {
                attempts++
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        route.pick()
        result.cancelAndJoin()
        route.resume()
        assertEquals(1, attempts)
        assertNull(route.destination)
    }

    @Test fun noRetryAfterHandoff() {
        for (error in listOf(LostSoundException(), NoTextException(first.name, true, true),
            UnknownPhoneException(first.name), LaptopException("busy"), LaptopException("model_setup"))) {
            var sends = 0
            val failure = assertThrows(Exception::class.java) {
                runBlocking {
                    val take = KeyboardRoute()
                    take.run {
                        take.handOff(first)
                        sends++
                        throw error
                    }
                }
            }
            assertEquals(error.javaClass, failure.javaClass)
            if (error is LaptopException) assertEquals(error.code, (failure as LaptopException).code)
            assertEquals(1, sends)
        }
    }
}
