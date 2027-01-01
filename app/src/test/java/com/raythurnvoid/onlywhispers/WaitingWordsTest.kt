package com.raythurnvoid.onlywhispers

import android.content.Context
import android.content.Intent
import android.os.Looper
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], instrumentedPackages = ["com.raythurnvoid.onlywhispers"], shadows = [TestKey::class])
class WaitingWordsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val clock = shadowOf(Looper.getMainLooper())
    private val pairing = Pairing(app)
    private val studio = pc("Studio")
    private val computer = Computer()
    private val others = mutableMapOf<String, Computer>()
    private var online = true
    private var owner: ServiceController<ReadyService>? = null

    private fun pc(name: String) = PairedLaptop(name, EndpointTicket.fromAddr(
        EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))).toString())

    /** Follows the rules of the desktop app: one connection, all words of a request or none, and no word twice. */
    private class Computer {
        val words = mutableListOf<String>()
        val requests = mutableListOf<List<String>>()
        var actions = """["words","changeWords"]"""
        var connections = 0
        var open = false
        var dial: suspend () -> Unit = {}
        var before: suspend (List<String>) -> Unit = {}
        var after: () -> Unit = {}

        suspend fun connect(): LibraryControl {
            dial()
            if (open) throw LaptopException("busy")
            open = true
            connections++
            return object : LibraryControl {
                private var closed = false
                override val hello = JSONObject("""{"actions":$actions,"d":"1"}""")
                override suspend fun watch(): Nothing = awaitCancellation()
                override suspend fun close() {
                    if (!closed) open = false
                    closed = true
                }
                override suspend fun call(op: String, fields: JSONObject, block: ByteArray?): JSONObject {
                    if (closed) throw NoAnswerException()
                    return JSONObject().put("d", "${words.size + 2}")
                }
                override suspend fun text(op: String, base: JSONObject, field: String, value: String): JSONObject {
                    if (closed) throw NoAnswerException()
                    assertEquals("words.add", op)
                    if (base.getString("d") != "${words.size + 2}") throw LaptopException("stale")
                    val sent = spellings(value)
                    requests += sent
                    try {
                        before(sent)
                    } catch (error: LaptopException) {
                        if (error.code == "invalid") close()
                        throw error
                    }
                    val fresh = sent.filter { word -> words.none { it.equals(word, ignoreCase = true) } }
                    words += fresh
                    after()
                    return JSONObject().put("added", fresh.size)
                }
            }
        }
    }

    private fun start() {
        val controller = Robolectric.buildService(ReadyService::class.java).create()
        val prepare: suspend (Context, ReadyComputers) -> Unit = { _, computers ->
            computers.refresh { if (online) KeyboardPath(it, it.address, Laptop.RELAY_MS) else null }
        }
        val connect: suspend (Context, Pairing, PairedLaptop) -> LibraryControl = { _, _, laptop -> (others[laptop.id] ?: computer).connect() }
        ReflectionHelpers.setField(controller.get(), "prepare", prepare)
        ReflectionHelpers.setField(controller.get(), "connect", connect)
        controller.get().onStartCommand(Intent(), 0, 1)
        owner = controller
        clock.idle()
    }

    private fun stop() {
        owner?.destroy()
        owner = null
        clock.idle()
    }

    /** As [VoiceService] does it. */
    private fun add(word: String) {
        assertTrue(pairing.addWord(word))
        ReadyService.sendWords(app)
        clock.idle()
    }

    private fun nextCheck() = clock.idleFor(Duration.ofSeconds(31))

    /** The computer goes away and comes back. */
    private fun reconnect() {
        online = false
        nextCheck()
        online = true
        nextCheck()
    }

    @After fun close() = stop()

    @Test fun anOfflineWordSurvivesARestartAndIsSentOnce() {
        pairing.add(studio)
        online = false
        start()
        add("Kiita")
        nextCheck()
        assertEquals("nobody to send it to", 0, computer.connections)
        stop()
        assertEquals("saved without the service", listOf("Kiita"), Pairing(app).words(studio))
        start()
        online = true
        nextCheck()
        assertEquals("sent when the computer is back", listOf("Kiita"), computer.words)
        assertTrue(pairing.words(studio).isEmpty())
        reconnect()
        stop()
        start()
        assertEquals("only once", listOf(listOf("Kiita")), computer.requests)
    }

    @Test fun aReadyComputerGetsTheWordAtOnce() {
        pairing.add(studio)
        start()
        add("Kiita")
        assertEquals(listOf("Kiita"), computer.words)
        assertFalse("the connection is closed", computer.open)
    }

    @Test fun eachComputerHasItsOwnWaitingWords() {
        val office = pc("Office")
        pairing.add(studio)
        pairing.add(office)
        assertTrue(pairing.addWord("Kiita"))
        assertTrue("the same word again", pairing.addWord("Kiita"))
        pairing.removeWords(studio, listOf("Kiita"))
        assertTrue(pairing.words(studio).isEmpty())
        assertEquals("kept once", listOf("Kiita"), pairing.words(office))
    }

    @Test fun aWordThatTheComputerHasEndsTheWait() {
        pairing.add(studio)
        computer.words += "kiita"
        start()
        add("Kiita")
        assertEquals(listOf("kiita"), computer.words)
        assertTrue("no change is also done", pairing.words(studio).isEmpty())
        computer.before = { throw LaptopException("duplicate") }
        add("Blue")
        assertTrue("the computer has two spellings of it", pairing.words(studio).isEmpty())
    }

    @Test fun aRefusedWordDoesNotTakeTheOthersWithIt() {
        pairing.add(studio)
        for (word in listOf("First", "Bad", "Last")) pairing.addWord(word)
        computer.before = { if ("Bad" in it) throw LaptopException("invalid") }
        start()
        clock.idleFor(Duration.ofSeconds(11))
        reconnect()
        assertEquals(listOf("First", "Last"), computer.words)
        assertTrue("the refused word is not tried again", pairing.words(studio).isEmpty())
    }

    @Test fun aLostAnswerDoesNotAddTheWordTwice() {
        pairing.add(studio)
        computer.after = { throw NoAnswerException() }
        start()
        add("Kiita")
        assertEquals("not sure, so keep it", listOf("Kiita"), pairing.words(studio))
        nextCheck()
        assertEquals("wait for the next connection", 1, computer.requests.size)
        computer.after = {}
        reconnect()
        assertEquals(2, computer.requests.size)
        assertEquals(listOf("Kiita"), computer.words)
        assertTrue(pairing.words(studio).isEmpty())
    }

    @Test fun aComputerThatAllowsNoChangesIsNotAskedAgain() {
        pairing.add(studio)
        computer.actions = """["words"]"""
        start()
        add("Kiita")
        assertTrue(pairing.words(studio).isEmpty())
        reconnect()
        assertEquals(1, computer.connections)
        assertTrue(computer.requests.isEmpty())
    }

    @Test fun aComputerThatRefusesWhileItClosesGetsTheWordLater() {
        pairing.add(studio)
        computer.dial = { throw LaptopException("denied") }
        start()
        add("Kiita")
        assertEquals("this is not a No to the word", listOf("Kiita"), pairing.words(studio))
        computer.dial = {}
        reconnect()
        assertEquals(listOf("Kiita"), computer.words)
    }

    @Test fun aBusyComputerGetsThreeTriesForEachConnection() {
        pairing.add(studio)
        computer.before = { throw LaptopException("busy") }
        start()
        add("Kiita")
        clock.idleFor(Duration.ofSeconds(60))
        assertEquals(3, computer.requests.size)
        assertEquals(listOf("Kiita"), pairing.words(studio))
        computer.before = {}
        reconnect()
        assertEquals(listOf("Kiita"), computer.words)
    }

    @Test fun removingAPairingRemovesItsWaitingWords() {
        val office = pc("Office")
        pairing.add(studio)
        pairing.add(office)
        pairing.addWord("Kiita")
        assertTrue(pairing.remove(studio.id))
        assertTrue(pairing.words(studio).isEmpty())
        assertEquals(listOf("Kiita"), pairing.words(office))
        pairing.add(studio)
        assertTrue("also after pairing again", pairing.words(studio).isEmpty())
    }

    private fun home(): LibraryScreen {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        clock.idle()
        val home = ReflectionHelpers.getField<LibraryScreen>(activity, "home")
        home.leave()
        clock.idle()
        val connect: suspend (List<PairedLaptop>, (PairedLaptop) -> Unit) -> LibraryControl = { candidates, connected ->
            connected(candidates.first())
            computer.connect()
        }
        ReflectionHelpers.setField(home, "connect", connect)
        return home
    }

    @Test fun homeSendsTheWordsOverItsOwnConnection() {
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        pairing.add(studio)
        pairing.addWord("Kiita")
        val home = home()
        home.open(pairing.laptops().single())
        clock.idle()
        assertEquals("when Home opens", listOf("Kiita"), computer.words)
        start()
        add("Blue")
        assertEquals("while Home is open", listOf("Kiita", "Blue"), computer.words)
        assertEquals(1, computer.connections)
        assertTrue("Home stays connected", computer.open)
        home.leave()
        clock.idle()
        add("Green")
        assertEquals("after Home closes", listOf("Kiita", "Blue", "Green"), computer.words)
        assertEquals(2, computer.connections)
    }

    @Test fun homeDoesNotWaitForAComputerThatIsGone() {
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        val office = pc("Office")
        val desk = pc("Desk")
        for (laptop in listOf(studio, office, desk)) pairing.add(laptop)
        for (laptop in listOf(office, desk)) others[laptop.id] = Computer().apply { dial = { awaitCancellation() } }
        val home = home()
        computer.dial = { awaitCancellation() }
        start()
        add("Kiita")
        assertEquals("nobody answers", 0, computer.connections)
        computer.dial = {}
        home.open(pairing.laptops().single { it.id == studio.id })
        clock.idle()
        assertEquals("Home is open at once and sends the word", listOf("Kiita"), computer.words)
        for (other in others.values) other.dial = {}
        clock.idleFor(Duration.ofSeconds(11))
        for (other in others.values) assertEquals("the others get it after that", listOf("Kiita"), other.words)
        home.leave()
        clock.idle()
    }

    @Test fun homeWaitsUntilTheWordsAreSent() {
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        pairing.add(studio)
        val home = home()
        val answer = CompletableDeferred<Unit>()
        computer.before = { answer.await() }
        start()
        add("Kiita")
        assertTrue(computer.open)
        home.open(pairing.laptops().single())
        clock.idle()
        assertEquals("a second connection would be refused", 1, computer.connections)
        answer.complete(Unit)
        clock.idle()
        assertEquals(2, computer.connections)
        assertTrue(computer.open)
        home.leave()
        clock.idle()
    }
}
