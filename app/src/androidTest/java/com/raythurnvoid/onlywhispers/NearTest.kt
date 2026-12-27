package com.raythurnvoid.onlywhispers

import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import computer.iroh.Connection
import computer.iroh.Endpoint
import computer.iroh.EndpointAddr
import computer.iroh.EndpointOptions
import computer.iroh.EndpointTicket
import computer.iroh.IrohAndroid
import computer.iroh.RecvStream
import computer.iroh.RelayMode
import computer.iroh.SecretKey
import computer.iroh.SendStream
import computer.iroh.presetMinimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer

/** Pairing nearby, the phone side. The other side is a laptop inside this test, so it can also play a stranger. */
@RunWith(AndroidJUnit4::class)
class NearTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val phoneKey = SecretKey.generate()
    private val phoneId = phoneKey.public().toString()
    private val saved = mutableListOf<PairedLaptop>()
    private lateinit var phone: Job

    /** One connection to the laptop of the test. */
    private inner class Side(val id: String, val ticket: String, val connection: Connection, val send: SendStream, val recv: RecvStream) {
        suspend fun read(): JSONObject = JSONObject(String(recv.readExact(ByteBuffer.wrap(recv.readExact(4u)).int.toUInt())))

        suspend fun write(vararg values: Pair<String, String>) {
            val bytes = JSONObject(mapOf(*values)).toString().toByteArray()
            send.writeAll(ByteBuffer.allocate(4 + bytes.size).putInt(bytes.size).put(bytes).array())
        }

        /** The first three messages, as in the contract. Returns the digits of the laptop. */
        suspend fun start(): String {
            val commit = read().getString("commit")
            val own = newRandom()
            write("random" to own)
            val random = read().getString("random")
            assertEquals(commit, commitOf(random))
            return pairingDigits(connection.remoteId().toString(), id, random, own)
        }

        suspend fun refuse() = connection.close(403, "not paired".toByteArray())
        suspend fun end(): String = withTimeout(5_000) { connection.closed() }
    }

    /** Runs the phone against [laptop]. Returns the error of the phone, or null. */
    private fun pair(
        isSame: suspend (String) -> Boolean = { true },
        save: (PairedLaptop) -> Unit = { saved += it },
        connect: suspend (PairedLaptop) -> Unit = { Laptop.pairNear(context, phoneKey, it, isSame, save) },
        laptop: suspend Side.() -> Unit,
    ): Exception? = runBlocking {
        IrohAndroid.installAndroidContext(context)
        val endpoint = Endpoint.bind(
            EndpointOptions(
                preset = presetMinimal(),
                bindAddr = "127.0.0.1:0",
                alpns = listOf("only-whispers/pair-near/1".toByteArray()),
                relayMode = RelayMode.disabled(),
            ),
        )
        try {
            val ticket = EndpointTicket.fromAddr(EndpointAddr(endpoint.id(), null, endpoint.boundSockets())).toString()
            val side = async {
                val connection = endpoint.acceptNext()!!.accept().connect()
                val stream = connection.acceptBi()
                Side(endpoint.id().toString(), ticket, connection, stream.send(), stream.recv()).laptop()
            }
            var error: Exception? = null
            phone = launch {
                try {
                    connect(PairedLaptop("Laptop", ticket))
                } catch (problem: Exception) {
                    error = problem
                }
            }
            side.await()
            phone.join()
            error
        } finally {
            endpoint.shutdown()
            endpoint.close()
        }
    }

    /** The same with the real screen and the real list of laptops. */
    private inner class Screen {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(
            Intent(context, NearActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as NearActivity
        val text get() = onMain { activity.findViewById<TextView>(R.id.message).text.toString() }
        val showsDigits get() = onMain { activity.findViewById<View>(R.id.compare).visibility == View.VISIBLE }

        fun <T : Any> onMain(work: () -> T): T {
            lateinit var result: T
            instrumentation.runOnMainSync { result = work() }
            return result
        }

        fun tap(button: Int) {
            onMain { activity.findViewById<View>(button).performClick() }
        }

        suspend fun until(condition: () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(20) }

        /** The digits are there for longer than a second, then the user taps "Codes match". */
        suspend fun confirm() {
            until { showsDigits }
            delay(1_100)
            tap(R.id.same)
        }
    }

    private fun onScreen(laptop: suspend Side.(Screen) -> Unit) {
        val screen = Screen()
        lateinit var id: String
        try {
            pair(connect = { screen.onMain { screen.activity.pair(it) } }) {
                id = this.id
                laptop(screen)
            }
        } finally {
            screen.onMain { screen.activity.finish() }
            Pairing(context).remove(id)
        }
    }

    private fun Side.isSaved() = Pairing(context).laptops().any { it.id == id }

    @Test
    fun theExampleOfTheContract() {
        val own = "a481bfbf4b0640f280161404f64f4a03"
        assertEquals("303768504126eb3d1c6d3c6b9ccd07395ed5ebd69115a4528f887afee42551a8", commitOf(own))
        assertEquals("066487", pairingDigits("1f".repeat(32), "2e".repeat(32), own, "00112233445566778899aabbccddeeff"))
    }

    @Test
    fun bothConfirm() {
        val shown = CompletableDeferred<String>()
        val error = pair(isSame = { shown.complete(it) }) {
            val digits = start()
            assertEquals(digits, shown.await())
            assertFalse(read().getString("name").isEmpty())
            assertTrue("nothing is saved before the laptop confirms", saved.isEmpty())
            write("name" to "My\nlaptop", "ticket" to ticket)
            assertTrue(end().contains("paired"))
            assertEquals(1, saved.size)
        }
        assertEquals(null, error)
        assertEquals("Mylaptop", saved.single().name)
    }

    /** The name of the phone goes out only after the user confirmed. */
    @Test
    fun theDigitsDiffer() {
        // The end of the connection can come before the last message, so wait until the laptop has it.
        val hasAll = CompletableDeferred<Unit>()
        val error = pair(isSame = { hasAll.await(); false }) {
            start()
            hasAll.complete(Unit)
            assertTrue(runCatching { read() }.isFailure)
            assertTrue(end().contains("cancelled"))
        }
        assertTrue("$error", error is OtherDigitsException)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun theLaptopRefusesDuringTheComparison() {
        val error = pair(isSame = { awaitCancellation() }) {
            start()
            refuse()
        }
        assertTrue("$error", error is NotPairedException)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun theLaptopRefusesAfterThePhoneConfirmed() {
        val error = pair {
            start()
            read()
            refuse()
        }
        assertTrue("$error", error is NotPairedException)
        assertTrue(saved.isEmpty())
    }

    /** "They don't match" on the laptop after "Codes match" on both sides. The phone has the last message, or not. */
    @Test
    fun theLaptopRefusesRightAfterItsLastMessage() {
        for (waitMs in listOf(0L, 0L, 1L, 5L, 200L)) {
            saved.clear()
            val error = pair {
                start()
                read()
                write("name" to "Laptop", "ticket" to ticket)
                delay(waitMs)
                refuse()
            }
            assertTrue("$error", error == null || error is NotPairedException)
            assertEquals("it says what it saved", if (error == null) 1 else 0, saved.size)
        }
    }

    @Test
    fun theConnectionEndsDuringTheComparison() {
        val error = pair(isSame = { awaitCancellation() }) {
            start()
            connection.close(0, ByteArray(0))
        }
        assertTrue("$error", error is LostPairingException)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun aTicketOfAnotherLaptopIsNotSaved() {
        val error = pair {
            start()
            read()
            val other = EndpointAddr(SecretKey.generate().public(), null, listOf("127.0.0.1:42158"))
            write("name" to "Laptop", "ticket" to EndpointTicket.fromAddr(other).toString())
            assertTrue(end().contains("cancelled"))
        }
        assertTrue("$error", error is NotPairedException)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun thePhoneCannotSave() {
        val error = pair(save = { throw IllegalStateException("disk full") }) {
            start()
            read()
            write("name" to "Laptop", "ticket" to ticket)
            assertTrue(end().contains("cancelled"))
        }
        assertTrue("$error", error is IllegalStateException)
    }

    @Test
    fun aWrongRandomNumberIsRefused() {
        for (wrong in listOf("", "0".repeat(31), "A".repeat(32), "0".repeat(33))) {
            val error = pair(isSame = { throw AssertionError("shows digits") }) {
                read()
                write("random" to wrong)
                assertTrue(end().contains("cancelled"))
            }
            assertTrue("$error", error is NotPairedException)
        }
    }

    /** Cancel, or the user leaves the screen, while the laptop has not confirmed yet. */
    @Test
    fun cancelAfterCodesMatch() {
        val error = pair {
            start()
            read()
            phone.cancel()
            assertTrue(end().contains("cancelled"))
        }
        assertTrue("$error", error is CancellationException)
        assertTrue(saved.isEmpty())
    }

    /** A false laptop could fill the memory of the phone with streams that nobody reads. */
    @Test
    fun aLaptopThatOpensAStreamIsStopped() {
        // Before its random number, while the digits are on the screen, and after "Codes match".
        for (step in 0..2) for (twoWay in listOf(false, true)) {
            val error = pair(isSame = { step == 2 || awaitCancellation() }) {
                if (step == 0) read() else start()
                if (step == 2) read()
                (if (twoWay) connection.openBi().send() else connection.openUni()).writeAll(ByteArray(10))
                assertTrue(end().contains("cancelled"))
            }
            assertTrue("$error", error is NotPairedException)
        }
    }

    @Test
    fun bothConfirmOnTheScreen() = onScreen { screen ->
        start()
        screen.confirm()
        read()
        write("name" to "Laptop", "ticket" to ticket)
        assertTrue(end().contains("paired"))
        assertTrue(isSaved())
    }

    /** Back is a Cancel. Android can need long until it ends the screen, and the answer of the laptop can come before. */
    @Test
    fun backStopsThePairingAtOnce() = onScreen { screen ->
        start()
        screen.confirm()
        read()
        screen.onMain { screen.activity.finish() }
        runCatching { write("name" to "Laptop", "ticket" to ticket) }
        val end = end()
        assertTrue(end, end.contains("cancelled"))
        assertFalse(isSaved())
    }

    @Test
    fun oldDigitsGoAwayAtOnce() {
        onScreen { screen ->
            start()
            screen.until { screen.showsDigits }
            screen.tap(R.id.other)
            assertEquals(context.getString(R.string.other_digits), screen.text)
            assertFalse("They don't match", screen.showsDigits)
        }
        onScreen { screen ->
            start()
            screen.confirm()
            read()
            screen.tap(R.id.other)
            assertFalse("Cancel", screen.showsDigits)
            assertFalse("Cancel is not a mismatch", screen.text == context.getString(R.string.other_digits))
        }
    }

    /** The user sees only after "Codes match" that the digits differ. The other side confirms at once. */
    @Test
    fun cancelCountsUntilTheLaptopIsSaved() = onScreen { screen ->
        start()
        screen.confirm()
        read()
        screen.tap(R.id.other)
        runCatching { write("name" to "Laptop", "ticket" to ticket) }
        val end = end()
        assertTrue(end, end.contains("cancelled"))
        assertFalse(isSaved())
    }

    /** The phone cannot write into its folder, as with a full storage. */
    @Test
    fun aLaptopThatIsNotWrittenIsNotPaired() = onScreen { screen ->
        val folder = File(context.dataDir, "shared_prefs")
        start()
        screen.confirm()
        read()
        assertTrue(folder.setWritable(false))
        try {
            write("name" to "Laptop", "ticket" to ticket)
            val end = end()
            assertTrue(end, end.contains("cancelled"))
            assertFalse(isSaved())
            screen.until { screen.text == context.getString(R.string.not_saved) }
        } finally {
            folder.setWritable(true)
        }
    }

    /** A stranger can take the place of the laptop at the moment of the tap. */
    @Test
    fun aTapRightAfterTheDigitsAppearDoesNotCount() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val screen = instrumentation.startActivitySync(
            Intent(context, NearActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        ) as NearActivity
        try {
            lateinit var answer: Deferred<Boolean>
            instrumentation.runOnMainSync {
                answer = MainScope().async(Dispatchers.Main.immediate) { screen.isSame("Laptop", "123456") }
                screen.findViewById<View>(R.id.same).performClick()
            }
            assertFalse("the early tap counts", answer.isCompleted)
            Thread.sleep(1_100)
            instrumentation.runOnMainSync { screen.findViewById<View>(R.id.same).performClick() }
            assertTrue(runBlocking { withTimeout(1_000) { answer.await() } })
        } finally {
            instrumentation.runOnMainSync { screen.finish() }
        }
    }

    // --- Somebody in the middle. They want the phone to show the digits that the real laptop shows. ---

    @Test
    fun theStrangerCannotChooseTheirNumberAfterTheOneOfThePhone() {
        // Only 4 of the 6 digits, so that the test is fast.
        val wanted = "1234"
        val shown = mutableListOf<String>()
        pair(isSame = { shown += it; false }) {
            val commit = read().getString("commit")
            // Is the number visible already, or does the phone send it before it has the one of the laptop?
            val seen = if (RANDOM.matches(commit)) commit else withTimeoutOrNull(2_000) { read().getString("random") }
            val chosen = generateSequence(0) { it + 1 }.map { it.toString(16).padStart(32, '0') }
                .first { seen == null || pairingDigits(phoneId, id, seen, it).startsWith(wanted) }
            write("random" to chosen)
            end()
        }
        assertEquals(1, shown.size)
        assertFalse("the phone shows the digits that the stranger wanted", shown.single().startsWith(wanted))
    }

    /** The stranger passes on both random numbers unchanged. Only the IDs are different. */
    @Test
    fun theDigitsHoldTheIdsOfTheConnection() {
        val laptopId = SecretKey.generate().public().toString()
        var onLaptop = ""
        val shown = mutableListOf<String>()
        val hasAll = CompletableDeferred<Unit>()
        pair(isSame = { shown += it; hasAll.await(); false }) {
            read()
            val fromLaptop = newRandom()
            write("random" to fromLaptop)
            // The stranger connects to the laptop with their own ID.
            onLaptop = pairingDigits(id, laptopId, read().getString("random"), fromLaptop)
            hasAll.complete(Unit)
            end()
        }
        assertNotEquals(onLaptop, shown.single())
    }
}
