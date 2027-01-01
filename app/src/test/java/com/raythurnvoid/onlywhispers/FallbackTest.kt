package com.raythurnvoid.onlywhispers

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import com.raythurnvoid.onlywhispers.voice.IVoiceInput
import com.raythurnvoid.onlywhispers.voice.IVoiceInputCallback
import computer.iroh.EndpointAddr
import computer.iroh.EndpointTicket
import computer.iroh.SecretKey
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** A speech model that only counts its sound. */
internal class TestEngine : SpeechEngine {
    var loadError: Exception? = null
    var language: String? = "en"
    var answer: () -> String = { "From the phone" }
    /** Holds the engine at the first part of the next text. */
    @Volatile var gate: CountDownLatch? = null
    /** The samples of each try. */
    val heard = CopyOnWriteArrayList<List<Float>>()
    val languages = CopyOnWriteArrayList<String>()
    @Volatile var isLoaded = false
    /** The words of each try with their times. Without it, [answer] fills all of the sound. */
    var words: (() -> List<Word>)? = null
    /** The seconds of speech in a piece of sound. */
    var speech: (List<Float>) -> Float = { 0f }
    override fun load(folder: File) {
        loadError?.let { throw it }
        isLoaded = true
    }
    override fun language(sound: FloatArray) = language
    override fun speech(sound: FloatArray) = (speech(sound.toList()) * Laptop.SAMPLE_RATE).toInt()
    override fun words(language: String, sound: Sequence<FloatArray>): List<Word> {
        check(isLoaded)
        languages += language
        gate?.await()
        heard += sound.toList().flatMap { it.toList() }
        words?.let { return it() }
        val end = heard.last().size / Laptop.SAMPLE_RATE.toFloat()
        return answer().split(' ').filter { it.isNotBlank() }.map { Word(it, 0f, end) }
    }
    override fun free() { isLoaded = false }
}

/** Each row of the fallback order, for the Only Whispers keyboard and for Maranza. */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [36], instrumentedPackages = ["com.raythurnvoid.onlywhispers"],
    shadows = [TestKey::class, TestRecorder::class, TestCertificates::class])
class FallbackTest(entry: String) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun entries() = listOf(arrayOf("keyboard"), arrayOf("Maranza"))
    }
    private val isKeyboard = entry == "keyboard"
    private val app = RuntimeEnvironment.getApplication()
    private val clock = shadowOf(Looper.getMainLooper())
    private val engine = TestEngine()
    private val texts = mutableListOf<String>()
    private val problems = mutableListOf<String>()
    private val listens = mutableListOf<String>()
    private val studio = PairedLaptop("Studio", EndpointTicket.fromAddr(
        EndpointAddr(SecretKey.generate().public(), null, listOf("192.0.2.5:42158"))).toString())
    /** What the computer got, and if the user cancelled when its connection closed. */
    private val sent = CopyOnWriteArrayList<ByteArray>()
    private val discards = mutableListOf<Boolean>()
    private lateinit var computer: suspend (start: suspend (PairedLaptop) -> ReceiveChannel<ByteArray>) -> String?

    private val keyboard by lazy { Robolectric.buildService(DictationKeyboard::class.java).create().get() }
    private val view by lazy { keyboard.onCreateInputView() }
    private val service by lazy { Robolectric.buildService(VoiceService::class.java).create().get() }
    private val voice by lazy { IVoiceInput.Stub.asInterface(service.onBind(Intent())) }
    private var pipe = PipedOutputStream()

    @Before fun open() {
        PhoneSpeech.open(app)
        PhoneSpeech.engine = engine
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.READY)
        TestRecorder.starts = 0
        val connect: suspend (Context, Pairing, List<PairedLaptop>, () -> Boolean,
            suspend (PairedLaptop) -> ReceiveChannel<ByteArray>) -> String? = { _, _, _, cancelled, start ->
            try {
                computer(start)
            } finally {
                discards += cancelled()
            }
        }
        ReflectionHelpers.setField(if (isKeyboard) keyboard else service, "connect", connect)
        if (isKeyboard) return
        val openPipe: () -> Pair<InputStream, ParcelFileDescriptor> = {
            pipe = PipedOutputStream()
            PipedInputStream(pipe, 100_000) to ParcelFileDescriptor.createPipe()[1]
        }
        ReflectionHelpers.setField(service, "openPipe", openPipe)
        val name = "com.raythurnvoid.maranzatype.offline"
        ShadowBinder.setCallingUid(12_345)
        shadowOf(app.packageManager).setPackagesForUid(12_345, name)
        TestCertificates.signed = name to "3f573c4d4916acf265008b59e9c4b1c071fe56867959305b22c4593695115ee2"
    }

    @After fun close() {
        engine.gate?.countDown()
        PhoneSpeech.phoneOnly = false
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.NONE)
        if (isKeyboard) keyboard.onDestroy() else service.onDestroy()
        clock.idle()
        VoiceService.hasJustSearched() // not for the next test
    }

    private fun noPhoneModel() { PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.NONE) }

    /** The microphone key. */
    private fun start() {
        if (!isKeyboard) {
            voice.start(object : IVoiceInputCallback.Stub() {
                override fun onListen(sound: ParcelFileDescriptor, computer: String) { listens += computer }
                override fun onText(text: String) { texts += text }
                override fun onNoComputer() { problems += "No computer" }
                override fun onProblem(message: String, canSayAgain: Boolean) {
                    assertTrue(canSayAgain)
                    problems += message.substringBefore("\n").removeSuffix(".")
                }
            })
            return clock.idle()
        }
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val field = EditorInfo().apply { packageName = "notes"; fieldId = 1; inputType = InputType.TYPE_CLASS_TEXT }
        val connection = object : BaseInputConnection(view, true) {
            override fun commitText(text: CharSequence, position: Int) = texts.add(text.toString())
        }
        ReflectionHelpers.setField(keyboard, "mInputEditorInfo", field)
        ReflectionHelpers.setField(keyboard, "mDecorViewVisible", true)
        ReflectionHelpers.setField(keyboard, "mStartedInputConnection", connection)
        ReflectionHelpers.setField(keyboard, "leaving", false)
        ReflectionHelpers.setField(keyboard, "shown", 0L)
        keyboard.onStartInput(field, false)
        keyboard.onStartInputView(field, false)
        clock.idle()
    }

    private val status get() = view.findViewById<TextView>(R.id.status).text.toString()
    private fun isListening() = if (isKeyboard) status == "Listening" else listens.isNotEmpty()
    /** The name that the user sees while speaking. */
    private fun place() = if (isKeyboard) view.findViewById<TextView>(R.id.computer).text.toString() else listens.last()
    private fun recordings() = if (isKeyboard) TestRecorder.starts else listens.size
    private fun problem(): String? {
        if (isKeyboard && view.findViewById<TextView>(R.id.sign).isShownHere()) return status
        return problems.lastOrNull()
    }
    private fun android.view.View.isShownHere() = visibility == android.view.View.VISIBLE

    private fun part(value: Int) = ByteArray(3_200) { if (it % 2 == 1) value.toByte() else 0 }
    /** What the engine hears of [part]. */
    private fun heard(vararg values: Int) = values.flatMap { value -> List(1_600) { value / 128f } }

    private fun say(vararg values: Int) {
        for (value in values) if (isKeyboard) TestRecorder.last.hear(part(value)) else pipe.apply { write(part(value)); flush() }
        clock.idle()
    }
    private fun stop() {
        if (isKeyboard) view.findViewById<TextView>(R.id.stop).performClick() else pipe.close()
        clock.idle()
    }
    private fun cancel() {
        if (isKeyboard) view.findViewById<TextView>(R.id.cancel).performClick() else voice.cancel()
        clock.idle()
    }

    /** The pipe and the engine have their own threads. */
    private fun waitFor(what: String, done: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000
        while (!done() && System.nanoTime() < until) {
            clock.idleFor(Duration.ofMillis(5))
            Thread.sleep(5)
        }
        assertTrue("$what. texts $texts, problem ${problem()}", done())
    }
    private fun settle() = repeat(20) { clock.idle(); Thread.sleep(5) }
    /** A late text needs time on both clocks. */
    private fun aSecondLater() {
        settle()
        clock.idleFor(Duration.ofSeconds(1))
        settle()
    }

    /** Sends the sound on and fails or answers after [parts] parts. */
    private fun connected(parts: Int = Int.MAX_VALUE, end: suspend () -> String?) {
        computer = { start ->
            val sound = start(studio)
            var left = parts
            while (left-- > 0) sent += sound.receiveCatching().also { it.exceptionOrNull()?.let { error -> throw error } }.getOrNull() ?: break
            end()
        }
    }

    private fun phoneWrites(vararg values: Int) {
        waitFor("the phone writes the text") { texts.isNotEmpty() }
        settle()
        assertEquals("exactly one text", listOf("From the phone"), texts)
        assertEquals("the phone hears all sound in order", listOf(heard(*values)), engine.heard.toList())
        assertEquals("one recording", 1, recordings())
        assertTrue(problems.isEmpty())
    }

    @Test fun phoneOnlySkipsAnOnlineComputer() {
        PhoneSpeech.phoneOnly = true
        connected { "From the computer" }
        start()
        waitFor("listening") { isListening() }
        assertEquals("selected method", "This phone", place())
        say(1, 2)
        stop()
        phoneWrites(1, 2)
        assertTrue("no computer call", discards.isEmpty())
        PhoneSpeech.phoneOnly = false
        texts.clear()
        listens.clear()
        start()
        waitFor("automatic uses the computer") { isListening() }
        assertTrue(place().contains("Studio"))
        say(3)
        stop()
        waitFor("computer result") { texts.isNotEmpty() }
        assertEquals(listOf("From the computer"), texts)
    }

    @Test fun missingSelectedModelNeverRequestsSoundOrGoogle() {
        PhoneSpeech.phoneOnly = true
        noPhoneModel()
        connected { "From the computer" }
        start()
        assertTrue("no computer call", discards.isEmpty())
        assertEquals(0, recordings())
        assertTrue(PhoneSpeech.phoneOnly)
        if (isKeyboard) assertTrue(status.contains("Phone model unavailable"))
        else {
            assertEquals("one terminal answer", listOf(""), texts)
            assertTrue("no Google fallback", problems.isEmpty())
            assertFalse(VoiceService.hasJustSearched())
        }
    }

    @Test fun aBrokenPipeBeforeListeningDoesNotStartGoogle() {
        if (isKeyboard) return
        PhoneSpeech.phoneOnly = true
        val fail: () -> Pair<InputStream, ParcelFileDescriptor> = { throw IOException() }
        ReflectionHelpers.setField(service, "openPipe", fail)
        start()
        assertEquals(0, recordings())
        assertEquals(listOf(""), texts)
        assertTrue(problems.isEmpty())
    }

    @Test fun localCancelNeverDeliversAText() {
        PhoneSpeech.phoneOnly = true
        connected { "From the computer" }
        start()
        say(1)
        cancel()
        if (!isKeyboard) pipe.close()
        settle()
        assertTrue(texts.isEmpty() && problems.isEmpty() && discards.isEmpty())
    }

    // Row 1

    @Test fun noComputerRecordsForThePhone() {
        computer = { null }
        start()
        waitFor("listening") { isListening() }
        assertEquals("This phone", place())
        say(1, 2)
        stop()
        phoneWrites(1, 2)
    }

    @Test fun aComputerThatRefusesBeforeTheTakeLeavesItToThePhone() {
        computer = { throw LaptopException("busy") }
        start()
        waitFor("listening") { isListening() }
        assertEquals("This phone", place())
        say(1)
        stop()
        phoneWrites(1)
    }

    @Test fun aSearchWithoutEndGivesWayToThePhone() {
        computer = { awaitCancellation() }
        start()
        clock.idleFor(Duration.ofMillis(4_900))
        assertEquals("the computer has its time", 0, recordings())
        clock.idleFor(Duration.ofMillis(200))
        waitFor("listening") { isListening() }
        say(1)
        stop()
        phoneWrites(1)
    }

    @Test fun aComputerJustBeforeTheLimitKeepsTheTake() {
        connected { "From the computer" }
        val answers = computer
        computer = { start -> delay(4_900); answers(start) }
        start()
        clock.idleFor(Duration.ofMillis(4_900))
        waitFor("listening") { isListening() }
        say(1)
        clock.idleFor(Duration.ofSeconds(1))
        say(2)
        stop()
        waitFor("a text") { texts.isNotEmpty() }
        aSecondLater()
        assertEquals("the limit ends with the recording", listOf("From the computer"), texts)
        assertEquals(1, recordings())
        assertEquals("all sound", listOf(part(1), part(2)).flatMap { it.toList() }, sent.flatMap { it.toList() })
    }

    @Test fun aComputerJustAfterTheLimitGetsNothing() {
        connected { "From the computer" }
        val answers = computer
        computer = { start -> delay(5_100); answers(start) }
        start()
        clock.idleFor(Duration.ofMillis(5_000))
        waitFor("listening") { isListening() }
        say(1)
        clock.idleFor(Duration.ofSeconds(1))
        assertEquals("no second microphone", 1, recordings())
        say(2)
        stop()
        phoneWrites(1, 2)
        assertTrue("no sound for the late computer", sent.isEmpty())
    }

    @Test fun withoutThePhoneModelTheSearchGoesOn() {
        noPhoneModel()
        connected { "From the computer" }
        val answers = computer
        computer = { start -> delay(8_000); answers(start) }
        start()
        clock.idleFor(Duration.ofMillis(8_000))
        waitFor("listening") { isListening() }
        say(1)
        stop()
        waitFor("a text") { texts.isNotEmpty() }
        assertEquals(listOf("From the computer"), texts)
    }

    @Test fun withoutThePhoneModelNothingIsRecordedHere() {
        noPhoneModel()
        computer = { null }
        start()
        assertEquals(if (isKeyboard) "Google speech unavailable" else "No computer", problem())
        assertEquals(0, recordings())
    }

    @Test fun aBusyComputerWithoutThePhoneModel() {
        noPhoneModel()
        computer = { throw LaptopException("busy") }
        start()
        assertEquals("only this keyboard has Google", if (isKeyboard) "Google speech unavailable" else "The computer is busy", problem())
        assertEquals(0, recordings())
    }

    // Row 2

    @Test fun aLostConnectionKeepsTheWholeTake() {
        connected(parts = 3) { throw LostSoundException() }
        start()
        say(1, 2, 3)
        waitFor("the connection is lost") { discards.isNotEmpty() }
        assertTrue("the user can speak on", isListening())
        assertEquals("nothing changes on the screen", if (isKeyboard) "Using Studio" else "Studio", place())
        assertNull(problem())
        say(4, 5)
        stop()
        phoneWrites(1, 2, 3, 4, 5)
        assertEquals("the user did not cancel", listOf(false), discards)
    }

    @Test fun aLostConnectionWithoutThePhoneModel() {
        noPhoneModel()
        connected(parts = 1) { throw LostSoundException() }
        start()
        say(1)
        waitFor("a message") { problem() != null }
        assertEquals("Connection lost", problem())
        assertTrue(texts.isEmpty())
    }

    @Test fun removingTheModelWaitsForTheTake() {
        ReflectionHelpers.setField(PhoneSpeech, "folder", null)
        PhoneSpeech.open(app)
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.READY)
        val model = File(app.noBackupFilesDir, "speech").apply { mkdirs() }
        engine.answer = { if (model.exists()) "From the phone" else throw IOException() }
        connected { throw LostSoundException() }
        start()
        say(1)
        PhoneSpeech.remove()
        settle()
        say(2)
        stop()
        phoneWrites(1, 2)
        waitFor("then the model is gone") { !model.exists() }
    }

    // Row 3

    @Test fun anErrorAfterStopLeavesItToThePhone() {
        connected { throw LaptopException("failed") }
        start()
        say(1, 2)
        stop()
        phoneWrites(1, 2)
    }

    // Row 4

    @Test fun aSlowComputerLosesAfterItsLimit() {
        connected { awaitCancellation() }
        start()
        // Ten seconds of sound give the computer one second more.
        val take = IntArray(100) { it }
        say(*take)
        waitFor("the computer has the sound") { sent.sumOf { it.size } == take.size * 3_200 }
        stop()
        settle()
        clock.idleFor(Duration.ofMillis(10_500))
        settle()
        assertTrue("it still has time", texts.isEmpty() && engine.heard.isEmpty())
        clock.idleFor(Duration.ofMillis(600))
        phoneWrites(*take)
        assertEquals("the computer keeps its text", listOf(false), discards)
    }

    @Test fun aSlowComputerWithoutThePhoneModelKeepsItsTime() {
        noPhoneModel()
        connected {
            kotlinx.coroutines.delay(60_000)
            "From the computer"
        }
        start()
        say(1)
        stop()
        waitFor("the computer has the sound") { sent.size == 1 }
        settle()
        clock.idleFor(Duration.ofMillis(60_100))
        assertEquals(listOf("From the computer"), texts)
    }

    // Row 5

    private fun silence() {
        assertEquals("silence is after onListen", 1, recordings())
        waitFor("silence ends the take") {
            problem() != null || texts.isNotEmpty() || isKeyboard && ReflectionHelpers.getField<Boolean>(keyboard, "leaving")
        }
        assertNull("no Retry for silence", problem())
        assertEquals("only Maranza gets an empty callback", if (isKeyboard) emptyList() else listOf(""), texts)
    }

    @Test fun noWordsFromTheComputerIsAnAnswer() {
        connected { throw LaptopException("no_speech") }
        start()
        say(1)
        stop()
        silence()
        assertTrue(engine.heard.isEmpty())
    }

    // Row 6

    @Test fun theSoundBeforeAMicrophoneErrorIsUsed() {
        connected { "From the computer" }
        start()
        say(1, 2)
        if (isKeyboard) {
            TestRecorder.last.fail()
            return phoneWrites(1, 2)
        }
        // Maranza closes its pipe as it does for Stop.
        stop()
        waitFor("a text") { texts.isNotEmpty() }
        assertEquals(listOf("From the computer"), texts)
    }

    @Test fun noSoundAtAll() {
        computer = { null }
        start()
        waitFor("listening") { isListening() }
        if (isKeyboard) TestRecorder.last.fail() else stop()
        if (isKeyboard) {
            waitFor("a message") { problem() != null }
            assertEquals("The microphone did not work", problem())
        } else silence()
        assertEquals("never a second microphone", 1, recordings())
        assertTrue(engine.heard.isEmpty())
    }

    // Row 7

    @Test fun whenBothFailTheUserSpeaksAgain() {
        engine.answer = { throw IOException() }
        connected { throw LostSoundException() }
        start()
        say(1)
        stop()
        waitFor("a message") { problem() != null }
        assertEquals("Connection lost", problem())
        settle()
        assertTrue(texts.isEmpty())
        assertEquals("never a second microphone", 1, recordings())
    }

    @Test fun anEmptyPhoneResultDoesNotHideALostConnection() {
        engine.answer = { "" }
        connected { throw LostSoundException() }
        start()
        say(1)
        stop()
        waitFor("the result") { problem() != null || texts.isNotEmpty() }
        assertEquals("Connection lost", problem())
        assertTrue(texts.isEmpty())
    }

    @Test fun aBrokenSelectedModelIsNotReady() {
        PhoneSpeech.phoneOnly = true
        engine.loadError = IOException()
        connected { "From the computer" }
        start()
        waitFor("listening") { isListening() }
        say(1)
        stop()
        waitFor("a message") { problem() != null }
        assertEquals("This did not work", problem())
        assertEquals("offer the download again", PhoneSpeech.Step.NONE, PhoneSpeech.state.value.step)
    }

    // Row 8

    @Test fun noWordsAfterAllTries() {
        engine.answer = { "" }
        computer = { null }
        start()
        waitFor("listening") { isListening() }
        say(1)
        stop()
        silence()
        assertEquals("half a second of silence before the second try, louder in the third",
            listOf(heard(1), List(8_000) { 0f } + heard(1), List(1_600) { 0.2f }), engine.heard.toList())
    }

    @Test fun aQuietVoiceIsWrittenWhenItIsLouder() {
        engine.answer = { if (engine.heard.size < 3) "".also { engine.language = "pt" } else "From quiet sound" }
        computer = { null }
        start()
        waitFor("listening") { isListening() }
        // The voice is in one part of five. A short knock is louder.
        say(1, 1, 1, 1, 1, 1, 1, 10, 10, 100)
        stop()
        waitFor("the text of the louder sound") { texts.isNotEmpty() }
        assertEquals(listOf("From quiet sound"), texts)
        assertEquals("the voice is louder", 0.2f, engine.heard[2][7 * 1_600], 0.001f)
        assertEquals("the knock is not too loud", 1f, engine.heard[2].last(), 0f)
        assertEquals("the language comes from the louder sound", listOf("en", "en", "pt"), engine.languages.toList())
    }

    @Test fun louderSoundIsTriedInBothLanguages() {
        engine.answer = { if (engine.heard.size < 4) "".also { engine.language = "pt" } else "In the first language" }
        computer = { null }
        start()
        waitFor("listening") { isListening() }
        say(1)
        stop()
        waitFor("a text") { texts.isNotEmpty() || problem() != null }
        assertEquals("also the first language", listOf("In the first language"), texts)
        assertEquals("no other language", listOf("en", "en", "pt", "en"), engine.languages.toList())
    }

    @Test fun aLoudVoiceIsNotMadeQuieter() {
        engine.answer = { "" }
        computer = { null }
        start()
        waitFor("listening") { isListening() }
        say(100)
        stop()
        silence()
        assertEquals("the same sound again", heard(100), engine.heard[2])
    }

    // Android ends the app during a take

    private val state = app.getSharedPreferences("keyboard", Context.MODE_PRIVATE)

    /** Android ends the app now and opens the keyboard again. */
    private fun messageAfterTheEnd(): String {
        val again = Robolectric.buildService(DictationKeyboard::class.java).create().get()
        val view = again.onCreateInputView()
        again.onStartInputView(EditorInfo().apply { packageName = "notes" }, false)
        val button = view.findViewById<TextView>(R.id.stop)
        assertTrue("the user can speak again", button.isShownHere() && button.text == "Say it again")
        assertFalse("not for the next time", state.contains("computer"))
        return view.findViewById<TextView>(R.id.status).text.toString().also { again.onDestroy() }
    }

    @Test fun afterTheEndTheUserLooksOnTheComputerThatHadTheTake() {
        if (!isKeyboard) return
        connected { "From the computer" }
        start()
        say(1)
        assertEquals("Check Studio for your text", messageAfterTheEnd())
    }

    @Test fun afterTheEndNothingPointsToAComputerWhenThePhoneHadTheTake() {
        if (!isKeyboard) return
        computer = { null }
        start()
        waitFor("listening") { isListening() }
        say(1)
        assertEquals("The keyboard stopped", messageAfterTheEnd())
    }

    @Test fun afterTheEndNothingPointsToAComputerThatLostTheTakeToThePhone() {
        if (!isKeyboard) return
        connected(parts = 1) { throw LostSoundException() }
        start()
        say(1)
        waitFor("the connection is lost") { discards.isNotEmpty() }
        settle()
        assertTrue("the user still speaks", isListening())
        assertEquals("the phone took over", "The keyboard stopped", messageAfterTheEnd())
    }

    @Test fun aTextThatWaitsForAFieldIsStillOnTheComputer() {
        if (!isKeyboard) return
        connected { "From the computer" }
        start()
        say(1)
        ReflectionHelpers.setField(keyboard, "mStartedInputConnection", null)
        stop()
        waitFor("the text waits") { status == "Tap the field to add your text" }
        assertEquals("Check Studio for your text", messageAfterTheEnd())
    }

    @Test fun nothingIsLeftAfterTheTake() {
        connected { "From the computer" }
        start()
        say(1)
        assertEquals("only this keyboard saves the name", isKeyboard, state.contains("computer"))
        stop()
        waitFor("a text") { texts.isNotEmpty() }
        settle()
        assertFalse("after a text", state.contains("computer"))
    }

    @Test fun nothingIsLeftAfterCancel() {
        connected { "From the computer" }
        start()
        say(1)
        cancel()
        assertFalse(state.contains("computer"))
    }

    @Test fun nothingIsLeftAfterAnError() {
        noPhoneModel()
        connected(parts = 1) { throw LostSoundException() }
        start()
        say(1)
        waitFor("a message") { problem() != null }
        assertFalse(state.contains("computer"))
    }

    // Row 9

    @Test fun cancelWhileSearchingRecordsNothing() {
        computer = { awaitCancellation() }
        start()
        cancel()
        aSecondLater()
        assertEquals("no recording after Cancel", 0, recordings())
        assertTrue(texts.isEmpty() && problems.isEmpty() && engine.heard.isEmpty())
    }

    @Test fun cancelWhileSpeakingGivesNoText() {
        connected { "From the computer" }
        start()
        say(1)
        cancel()
        aSecondLater()
        assertEquals("the computer deletes its text", listOf(true), discards)
        assertTrue(texts.isEmpty() && problems.isEmpty() && engine.heard.isEmpty())
    }

    @Test fun cancelWhileThePhoneWritesAMissingSentenceGivesNoText() {
        val gate = CountDownLatch(1)
        engine.speech = { 2f }
        engine.words = { engine.gate = gate; listOf(Word("One", 0f, 1f)) }
        computer = { null }
        start()
        waitFor("listening") { isListening() }
        say(*IntArray(40) { 1 })
        stop()
        waitFor("the phone writes the missing part") { engine.languages.size == 2 }
        cancel()
        gate.countDown()
        aSecondLater()
        assertTrue("no late text", texts.isEmpty() && problems.isEmpty())
        assertEquals("the second try stops", 1, engine.heard.size)
    }

    @Test fun cancelWhileThePhoneWritesGivesNoText() {
        val gate = CountDownLatch(1)
        engine.gate = gate
        computer = { null }
        start()
        waitFor("listening") { isListening() }
        say(1)
        stop()
        waitFor("the phone writes") { engine.languages.isNotEmpty() }
        cancel()
        gate.countDown()
        aSecondLater()
        assertTrue("no late text", texts.isEmpty() && problems.isEmpty())

        // The next take hears only its own sound.
        engine.gate = null
        engine.heard.clear()
        listens.clear()
        TestRecorder.starts = 0
        start()
        waitFor("listening again") { isListening() }
        say(7)
        stop()
        phoneWrites(7)
    }
}
