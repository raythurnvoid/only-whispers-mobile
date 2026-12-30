package com.raythurnvoid.onlywhispers

import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeyboardRouteTest {
    private val saved = "192.0.2.5:42158"
    private val vpn = "100.72.1.1:42160"
    private val nearby = "192.0.2.6:42158"
    private fun pc(name: String, preferred: Boolean): PairedLaptop {
        val address = EndpointAddr(SecretKey.generate().public(), null, listOf(saved))
        return PairedLaptop(name, EndpointTicket.fromAddr(address).toString(), preferred, tailscale = vpn)
    }

    private val studio = pc("Studio", true)
    private val office = pc("Office", false)
    private val both = listOf(office, studio)

    @Test(timeout = 5000) fun savedVpnAndAlternativeOverlapButPreferenceWins() = runBlocking {
        val other = CompletableDeferred<Unit>()
        val route = keyboardRoute(both, { ids ->
            assertEquals(studio.id, ids.first())
            mapOf(office.id to nearby)
        }, { true }, { path ->
            if (path.computer == studio) {
                assertEquals("check both saved addresses together", setOf(saved, vpn), path.address.directAddresses().toSet())
                assertEquals(8_000L, path.timeout)
                other.await()
            } else {
                assertEquals(listOf(nearby), path.address.directAddresses())
                other.complete(Unit)
            }
            true
        }) { path, stop -> stop(); path.computer.name }
        assertEquals("a faster alternative cannot beat the preferred VPN", "Studio", route)
    }

    @Test fun directVoiceRouteUsesSavedPriority() = runBlocking {
        val list = listOf(studio.copy(voiceRank = 1), office.copy(voiceRank = 0))
        val name = keyboardRoute(list, { emptyMap() }, { false }, { true }, useVoiceOrder = true) { path, _ ->
            path.computer.label
        }
        assertEquals("Office", name)
    }

    @Test fun noRetryOnceSpeechStarts() {
        for (error in listOf(LostSoundException(), NoTextException("Studio", true, true), LaptopException("busy"))) {
            var sends = 0
            val failure = assertThrows(Exception::class.java) {
                runBlocking {
                    keyboardRoute(both, { emptyMap() }, { true }, { true }) { _, stop ->
                        stop()
                        sends++
                        throw error
                    }
                }
            }
            assertEquals(error.javaClass, failure.javaClass)
            assertEquals(1, sends)
        }
    }

    @Test fun aRefusalIsNotAnUnreachableComputer() {
        for (error in listOf(UnknownPhoneException("Studio"), LaptopException("busy"))) {
            val failure = assertThrows(Exception::class.java) {
                runBlocking {
                    keyboardRoute(both, { emptyMap() }, { true }, {
                        if (it.computer == studio) throw error
                        true
                    }) { _, _ -> error("no speech after refusal") }
                }
            }
            assertEquals(error.javaClass, failure.javaClass)
        }
    }

    @Test fun noNearbyAnswerIsTrustedAndASecondDialCanFailBeforeSpeech() = runBlocking {
        val attempts = mutableListOf<String>()
        val third = pc("Third", false)
        val answer = keyboardRoute(both + third, { mapOf(it.first() to nearby) }, { false }, {
            assertFalse(vpn in it.address.directAddresses())
            it.address.directAddresses() == listOf(nearby)
        }) { path, stop ->
            attempts += path.computer.name
            if (path.computer != third) null else {
                stop()
                "Ready"
            }
        }
        assertEquals("third nearby computer still reachable", "Ready", answer)
        assertEquals(listOf("Studio", "Office", "Third"), attempts)
        val none = keyboardRoute(both, { mapOf(office.id to nearby) }, { true }, { false }) { _, _ ->
            error("a discovery reply is not readiness")
        }
        assertNull(none)
    }

    @Test(timeout = 5000) fun losingAndCancelledChecksClose() = runBlocking {
        for (cancel in listOf(false, true)) {
            val other = CompletableDeferred<Unit>()
            var closed = false
            val job = async {
                keyboardRoute(both, { emptyMap() }, { false }, { path ->
                    if (path.computer == office) try {
                        other.complete(Unit)
                        awaitCancellation()
                    } finally {
                        closed = true
                    }
                    other.await()
                    if (cancel) awaitCancellation()
                    true
                }) { _, stop ->
                    stop()
                    assertTrue("other checks closed before recording", closed)
                    "Ready"
                }
            }
            other.await()
            if (cancel) job.cancelAndJoin() else assertEquals("Ready", job.await())
            assertTrue(closed)
        }
    }
}
