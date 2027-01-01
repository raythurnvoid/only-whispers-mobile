package com.raythurnvoid.onlywhispers

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.ParcelFileDescriptor
import com.raythurnvoid.onlywhispers.voice.IVoiceInput
import com.raythurnvoid.onlywhispers.voice.IVoiceInputCallback
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.ReceiveChannel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowApplicationPackageManager
import org.robolectric.shadows.ShadowBinder
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.concurrent.thread

/** Robolectric does not know signing certificates by their SHA-256. */
@Implements(className = "android.app.ApplicationPackageManager")
class TestCertificates : ShadowApplicationPackageManager() {
    @Implementation fun hasSigningCertificate(name: String, certificate: ByteArray, type: Int) =
        name == signed?.first && certificate.joinToString("") { "%02x".format(it) } == signed?.second
    companion object { var signed: Pair<String, String>? = null }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], instrumentedPackages = ["com.raythurnvoid.onlywhispers"],
    shadows = [TestKey::class, TestCertificates::class])
class VoiceServiceTest {
    private val keyboard = "com.raythurnvoid.maranzatype.offline"
    private val certificate = "3f573c4d4916acf265008b59e9c4b1c071fe56867959305b22c4593695115ee2"
    private val app = RuntimeEnvironment.getApplication()
    private val clock = shadowOf(Looper.getMainLooper())
    private val owner = Robolectric.buildService(VoiceService::class.java).create()
    private val service = owner.get()
    private val voice = IVoiceInput.Stub.asInterface(service.onBind(Intent()))
    private val calls = mutableListOf<String>()
    /** The write end of the keyboard. Reading a pipe of Robolectric does not wait for sound. */
    private var pipe = PipedOutputStream()
    private val callback = object : IVoiceInputCallback.Stub() {
        override fun onListen(sound: ParcelFileDescriptor, computer: String) {
            calls += "listen $computer"
        }
        override fun onText(text: String) { calls += "text $text" }
        override fun onNoComputer() { calls += "no computer" }
        override fun onProblem(message: String, canSayAgain: Boolean) { calls += "problem $message $canSayAgain" }
    }
    private val studio = PairedLaptop("Studio", EndpointTicket.fromAddr(
        EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))).toString())

    @After fun close() {
        VoiceService.hasJustSearched() // not for the next test
    }

    private fun caller(name: String = keyboard, signer: String = certificate) {
        ShadowBinder.setCallingUid(12_345)
        shadowOf(app.packageManager).setPackagesForUid(12_345, name)
        TestCertificates.signed = name to signer
    }

    private fun connect(answer: suspend (() -> Boolean, suspend (PairedLaptop) -> ReceiveChannel<ByteArray>) -> String?) {
        val connect: suspend (Context, Pairing, List<PairedLaptop>, () -> Boolean,
            suspend (PairedLaptop) -> ReceiveChannel<ByteArray>) -> String? = { _, _, _, cancelled, start -> answer(cancelled, start) }
        ReflectionHelpers.setField(service, "connect", connect)
        val openPipe: () -> Pair<InputStream, ParcelFileDescriptor> = {
            pipe = PipedOutputStream()
            PipedInputStream(pipe) to ParcelFileDescriptor.createPipe()[1]
        }
        ReflectionHelpers.setField(service, "openPipe", openPipe)
    }

    /** The pipe is read on another thread. */
    private fun waitFor(done: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000
        while (!done() && System.nanoTime() < until) {
            clock.idle()
            Thread.sleep(5)
        }
        assertTrue("took too long: $calls", done())
    }

    @Test fun onlyTheSignedKeyboardMayUseIt() {
        var used = false
        connect { _, _ -> used = true; null }
        Pairing(app).add(studio)
        for ((name, signer) in listOf("other.keyboard" to certificate, keyboard to "00".repeat(32))) {
            caller(name, signer)
            assertThrows(SecurityException::class.java) { voice.start(callback) }
            assertThrows(SecurityException::class.java) { voice.prepare() }
            assertThrows(SecurityException::class.java) { voice.cancel() }
            assertThrows(SecurityException::class.java) { voice.computers() }
            assertThrows(SecurityException::class.java) { voice.setComputerOrder("", intArrayOf()) }
            assertThrows(SecurityException::class.java) { voice.addWord("Kiita") }
        }
        clock.idle()
        assertTrue("a stranger added a word", Pairing(app).words(studio).isEmpty())
        assertFalse("a stranger reached the computer", used)
        caller()
        voice.start(callback)
        clock.idle()
        assertTrue(used)
        assertEquals(listOf("no computer"), calls)
    }

    @Test fun onlyASearchWithoutARecordingCounts() {
        caller()
        VoiceService.hasJustSearched()
        fun take(answer: suspend (suspend (PairedLaptop) -> ReceiveChannel<ByteArray>) -> String?) {
            connect { _, start -> answer(start) }
            voice.start(callback)
            clock.idle()
        }
        take { null }
        assertTrue("nobody answered", VoiceService.hasJustSearched())
        assertFalse("only once", VoiceService.hasJustSearched())
        take { throw LaptopException("unknown_phone") }
        assertTrue("the computer refused", VoiceService.hasJustSearched())
        take { awaitCancellation() }
        voice.cancel()
        clock.idle()
        assertFalse("Cancel", VoiceService.hasJustSearched())
        take { null }
        voice.cancel()
        clock.idle()
        assertFalse("Cancel after the answer", VoiceService.hasJustSearched())
        take { start -> start(studio); throw LostSoundException() }
        assertFalse("the microphone was open", VoiceService.hasJustSearched())
    }

    @Test fun orderSurvivesReopeningAndRejectsAnOldList() {
        caller()
        val pairing = Pairing(app)
        fun add(name: String) = pairing.add(PairedLaptop(name, EndpointTicket.fromAddr(
            EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.6:42158"))).toString()))
        pairing.add(studio)
        add("Office")
        val menu = voice.computers()
        assertArrayEquals(arrayOf("Studio", "Office"), menu.getStringArray("names"))
        val revision = menu.getString("revision")!!
        assertFalse(voice.setComputerOrder(revision, intArrayOf(1, 1)))
        assertTrue(voice.setComputerOrder(revision, intArrayOf(1, 0)))
        assertEquals(listOf("Office", "Studio"), Pairing(app).laptops().voiceOrder().map { it.label })
        assertTrue(pairing.laptops().single { it.selected }.id == studio.id)
        val old = voice.computers()
        add("Desk")
        assertFalse(voice.setComputerOrder(old.getString("revision")!!, intArrayOf(1, 0)))
        assertArrayEquals(arrayOf("Office", "Studio", "Desk"), voice.computers().getStringArray("names"))
    }

    @Test fun sendsAllSoundInOrderAndReturnsTheTextUnchanged() {
        val heard = ByteArrayOutputStream()
        connect { _, start ->
            for (part in start(studio)) heard.write(part)
            "First line\n  second, LINE\u0007"
        }
        caller()
        voice.start(callback)
        clock.idle()
        assertEquals("ask for sound only when a computer waits", listOf("listen Studio"), calls)
        val sound = ByteArray(50_001) { (it % 251).toByte() }
        thread { pipe.use { it.write(sound) } }
        waitFor { calls.size == 2 }
        assertArrayEquals(sound, heard.toByteArray())
        assertEquals("text First line\n  second, LINE", calls[1])
    }

    @Test fun cancelDiscardsButALostKeyboardKeepsTheTextOnTheComputer() {
        val discards = mutableListOf<Boolean>()
        connect { cancelled, start ->
            try {
                for (part in start(studio)) Unit
                "Finished"
            } finally {
                discards += cancelled()
            }
        }
        caller()
        voice.start(callback)
        clock.idle()
        voice.cancel()
        clock.idle()
        assertEquals("cancel discards", listOf(true), discards)
        voice.start(callback)
        clock.idle()
        owner.destroy()
        clock.idle()
        assertEquals("a lost keyboard does not discard", listOf(true, false), discards)
        assertEquals("no answer after the end", listOf("listen Studio", "listen Studio"), calls)
        pipe.close()
    }

    @Test fun saysWhatWentWrong() {
        connect { _, _ -> throw LostSoundException() }
        caller()
        voice.start(callback)
        clock.idle()
        assertEquals(listOf("problem ${app.getString(R.string.lost_say_again)} ${app.canSayAgain(LostSoundException())}"), calls)
    }

    @Test fun aWordCanBeTheFirstCallAndTheKeyboardCanDisconnectAtOnce() {
        caller()
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        assertFalse("no computer to keep it for", voice.addWord("Kiita"))
        Pairing(app).add(studio)
        for (word in listOf("", " ", "one,two", "one\ntwo")) assertFalse(voice.addWord(word))
        assertTrue(voice.addWord("Kiita"))
        assertEquals("saved before the answer", listOf("Kiita"), Pairing(app).words(studio))
        clock.idle()
        owner.destroy()
        clock.idle()
        assertEquals("look for the computer now", ReadyService::class.java.name,
            shadowOf(app).nextStartedService?.component?.className)
        assertEquals(listOf("Kiita"), Pairing(app).words(studio))
    }

    @Test fun aWordDoesNotUndoStopInTheNotification() {
        caller()
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        Pairing(app).add(studio)
        Robolectric.buildService(ReadyService::class.java).create().get()
            .onStartCommand(Intent().setAction("stop"), 0, 1)
        assertTrue(voice.addWord("Kiita"))
        clock.idle()
        assertNull("the user stopped the checks", shadowOf(app).nextStartedService)
        voice.prepare()
        clock.idle()
        assertNull("still stopped", shadowOf(app).nextStartedService)
        assertEquals(listOf("Kiita"), Pairing(app).words(studio))
    }

    @Test fun openingTheKeyboardDoesNotUndoStopInTheNotification() {
        caller()
        shadowOf(app).grantPermissions(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        voice.prepare()
        clock.idle()
        assertNull("nothing to check without a computer", shadowOf(app).nextStartedService)
        Pairing(app).add(studio)
        voice.prepare()
        clock.idle()
        assertEquals(ReadyService::class.java.name, shadowOf(app).nextStartedService?.component?.className)
        Robolectric.buildService(ReadyService::class.java).create().get()
            .onStartCommand(Intent().setAction("stop"), 0, 1)
        voice.prepare()
        clock.idle()
        assertNull("the user stopped the checks", shadowOf(app).nextStartedService)
        ReadyService.start(app)
        assertNotNull("a tap on the microphone starts them again", shadowOf(app).nextStartedService)
        voice.prepare()
        clock.idle()
        assertNotNull(shadowOf(app).nextStartedService)
    }
}
