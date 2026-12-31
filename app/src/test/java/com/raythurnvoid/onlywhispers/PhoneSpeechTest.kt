package com.raythurnvoid.onlywhispers

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.net.SocketException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PhoneSpeechTest {
    private val app = RuntimeEnvironment.getApplication()
    private val folder = File(app.noBackupFilesDir, "speech")
    private val engine = TestEngine()
    private val source = PhoneSpeech.source
    private val files = PhoneSpeech.files
    private val content = files.mapIndexed { i, file -> file.name to Random(i).nextBytes(200_000) }.toMap()
    private val zipped = content.mapValues { (_, bytes) ->
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()
    }

    // A small file server. It can stop early, know no ranges or send wrong bytes.
    private val server = ServerSocket(0)
    private val ranges = CopyOnWriteArrayList<String>()
    @Volatile private var stopAfter = Int.MAX_VALUE
    @Volatile private var knowsRanges = true
    @Volatile private var isWrong = false
    @Volatile private var gate: CountDownLatch? = null

    private fun serve() {
        while (true) {
            val socket = try { server.accept() } catch (_: SocketException) { return }
            socket.use {
                val lines = generateSequence(it.getInputStream().bufferedReader()::readLine).takeWhile(String::isNotEmpty).toList()
                val file = zipped.getValue(lines[0].substringAfter("/").substringBefore(".gz "))
                val range = lines.find { line -> line.startsWith("Range: ") }?.substringAfter(": ").orEmpty()
                ranges += range
                val from = if (knowsRanges && range.isNotEmpty()) range.substringAfter("=").substringBefore("-").toInt() else 0
                val body = file.copyOfRange(from, file.size)
                if (isWrong) body[body.size - 1]++
                val out = it.getOutputStream()
                val answer = if (from > 0) "206 Partial\r\nContent-Range: bytes $from-${file.size - 1}/${file.size}" else "200 OK"
                out.write("HTTP/1.1 $answer\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(body, 0, minOf(stopAfter, body.size))
                out.flush()
                gate?.await()
            }
        }
    }

    @Before fun open() {
        thread { serve() }
        PhoneSpeech.engine = engine
        PhoneSpeech.source = "http://127.0.0.1:${server.localPort}/"
        PhoneSpeech.files = files.map {
            val bytes = zipped.getValue(it.name)
            PhoneSpeech.ModelFile(it.name, bytes.size.toLong(), 200_000,
                MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { b -> "%02x".format(b) })
        }
        restart()
    }

    @After fun close() {
        gate?.countDown()
        engine.gate?.countDown()
        PhoneSpeech.remove()
        waitFor(PhoneSpeech.Step.NONE) { !folder.exists() }
        PhoneSpeech.source = source
        PhoneSpeech.files = files
        server.close()
    }

    /** Android ended the app and the user opens it again. */
    private fun restart() {
        ReflectionHelpers.setField(PhoneSpeech, "folder", null)
        PhoneSpeech.open(app)
    }

    private fun waitFor(step: PhoneSpeech.Step, done: () -> Boolean = { true }) {
        val until = System.nanoTime() + 10_000_000_000
        while ((PhoneSpeech.state.value.step != step || !done()) && System.nanoTime() < until) Thread.sleep(5)
        assertEquals(step, PhoneSpeech.state.value.step)
        assertTrue(done())
    }

    private fun assertInstalled() {
        assertEquals(content.keys, folder.list()!!.toSet())
        for ((name, bytes) in content) assertArrayEquals(name, bytes, File(folder, name).readBytes())
    }

    @Test fun downloadsAndStaysReady() {
        assertEquals(PhoneSpeech.Step.NONE, PhoneSpeech.state.value.step)
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.READY)
        assertInstalled()
        assertEquals("one run to warm up and three to measure", 4, engine.heard.size)
        assertEquals("the sentence of 5 seconds", 5.06f, engine.heard[0].size / 16_000f, 0.01f)
        assertFalse("the memory is free again", engine.isLoaded)
        restart()
        assertTrue("ready after opening the app again", PhoneSpeech.isReady)
        File(folder, PhoneSpeech.VOICE).delete()
        restart()
        assertFalse("a missing file is not ready", PhoneSpeech.isReady)
    }

    @Test fun goesOnAfterAStop() {
        stopAfter = 150_000
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.STOPPED)
        assertEquals(150_000L, File(folder, "${PhoneSpeech.SPEECH}.gz.part").length())
        restart()
        assertEquals("the page still offers to go on", PhoneSpeech.Step.STOPPED, PhoneSpeech.state.value.step)
        stopAfter = Int.MAX_VALUE
        ranges.clear()
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.READY)
        assertEquals("only the rest", listOf("bytes=150000-", "", ""), ranges.toList())
        assertInstalled()
    }

    @Test fun startsAgainWhenTheServerKnowsNoRanges() {
        stopAfter = 150_000
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.STOPPED)
        stopAfter = Int.MAX_VALUE
        knowsRanges = false
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.READY)
        assertInstalled()
    }

    @Test fun neverUsesAWrongFile() {
        isWrong = true
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.STOPPED)
        assertEquals("nothing of it stays", 0, folder.list()!!.size)
        assertTrue(engine.heard.isEmpty())
        isWrong = false
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.READY)
    }

    @Test fun deletesHalfFilesBeforeItChecksTheSpace() {
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.READY)
        val half = listOf("${PhoneSpeech.SPEECH}.gz.part", "${PhoneSpeech.LANGUAGE}.new").map { File(folder, it) }
        half.forEach { it.writeText("half") }
        File(folder, PhoneSpeech.LANGUAGE).delete()
        restart()
        stopAfter = 100
        gate = CountDownLatch(1)
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.DOWNLOADING) { PhoneSpeech.state.value.percent > 0 }
        assertTrue("no half file is left", half.none { it.exists() })
        gate!!.countDown()
        waitFor(PhoneSpeech.Step.STOPPED)
        stopAfter = Int.MAX_VALUE
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.READY)
        assertInstalled()
    }

    @Test fun theModelStaysUntilTheTakeEnds() {
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.READY)
        assertTrue(PhoneSpeech.hold())
        PhoneSpeech.remove()
        engine.loadError = IOException()
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.TESTING)
        Thread.sleep(200)
        assertInstalled()
        PhoneSpeech.release()
        waitFor(PhoneSpeech.Step.STOPPED)
        assertFalse(folder.exists())
    }

    @Test fun removeGoesOnAfterTheAppEnds() {
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.READY)
        PhoneSpeech.hold()
        PhoneSpeech.remove()
        assertInstalled()
        restart()
        assertEquals(PhoneSpeech.Step.NONE, PhoneSpeech.state.value.step)
        assertFalse("nothing stays on the phone", folder.exists())
        PhoneSpeech.release()
    }

    @Test fun removeWinsOverADownload() {
        stopAfter = 150_000
        gate = CountDownLatch(1)
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.DOWNLOADING) { PhoneSpeech.state.value.percent > 0 }
        PhoneSpeech.remove()
        assertEquals(PhoneSpeech.Step.NONE, PhoneSpeech.state.value.step)
        gate!!.countDown()
        waitFor(PhoneSpeech.Step.NONE) { !folder.exists() }
    }

    @Test fun removeWinsOverTheSpeedTest() {
        val test = CountDownLatch(1)
        engine.gate = test
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.TESTING) { engine.languages.isNotEmpty() }
        PhoneSpeech.remove()
        test.countDown()
        waitFor(PhoneSpeech.Step.NONE) { !folder.exists() }
        assertFalse(engine.isLoaded)
        restart()
        assertEquals("a late result is not saved", PhoneSpeech.Step.NONE, PhoneSpeech.state.value.step)
    }

    @Test fun aSlowPhoneKeepsNoFiles() {
        engine.answer = { Thread.sleep(1_010); "Slow" }
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.TOO_SLOW)
        assertFalse(folder.exists())
        restart()
        assertEquals(PhoneSpeech.Step.TOO_SLOW, PhoneSpeech.state.value.step)
    }

    @Test fun aModelThatDoesNotLoadIsNotCalledSlow() {
        engine.loadError = IOException()
        PhoneSpeech.download(app)
        waitFor(PhoneSpeech.Step.STOPPED)
        assertFalse("the next try gets new files", folder.exists())
    }

    @Test fun choosesTheLanguageForEachTake() = runBlocking {
        val locale = Locale.getDefault()
        try {
            PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.READY)
            fun take() = TakeSound().apply { add(ByteArray(3_200)) }
            engine.language = "it"
            PhoneSpeech.text(take())
            assertEquals("a sure guess needs one try", listOf("it"), engine.languages.toList())
            engine.language = null
            Locale.setDefault(Locale.forLanguageTag("pt-BR"))
            PhoneSpeech.text(take())
            assertEquals("the same number of words: the language of the phone", listOf("pt", "en", "it", "pt"), engine.languages.drop(1))
            Locale.setDefault(Locale.GERMANY)
            PhoneSpeech.text(take())
            assertEquals("en", engine.languages.last())
        } finally {
            Locale.setDefault(locale)
        }
    }

    @Test fun anUnsureGuessTakesTheLanguageWithTheMostWords() = runBlocking {
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.READY)
        engine.language = null
        engine.answer = { mapOf("en" to "Averylongsingleword", "it" to "Tre parole qui", "pt" to "")[engine.languages.last()]!! }
        // 40 seconds. A pipe can give smaller parts than 100 ms.
        val take = TakeSound().apply { repeat(800) { add(ByteArray(1_600)) } }
        assertEquals("Tre parole qui", PhoneSpeech.text(take))
        assertEquals(listOf("en", "it", "pt", "it"), engine.languages.toList())
        assertEquals("only the start is written in all languages", listOf(30, 30, 30, 40), engine.heard.map { it.size / 16_000 })
    }

    /** Each second of sound has its own value. The engine finds [first] in all of it, and then [again] in the missing part. */
    private fun write(seconds: Int, first: List<Word>, vararg again: List<Word>): String {
        PhoneSpeech.state.value = PhoneSpeech.State(PhoneSpeech.Step.READY)
        engine.words = { if (engine.heard.size == 1) first else again.getOrElse(engine.heard.size - 2) { emptyList() } }
        val take = TakeSound()
        for (second in 0 until seconds) repeat(10) { take.add(ByteArray(3_200) { if (it % 2 == 1) (second + 1).toByte() else 0 }) }
        return runBlocking { PhoneSpeech.text(take) }
    }
    /** The seconds that the engine heard in try [number]. */
    private fun secondsOf(number: Int) = engine.heard[number].map { (it * 128).toInt() - 1 }.distinct()
    private val sentence = listOf(Word("A", 0f, 1f), Word("sentence.", 1f, 2f))

    @Test fun aMissingSentenceInTheMiddleIsWrittenAgain() {
        engine.speech = { 2f }
        assertEquals("One A sentence. Two", write(10, listOf(Word("One", 0f, 3f), Word("Two", 7f, 10f)), sentence))
        assertEquals("only the missing part", (3..6).toList(), secondsOf(1))
        assertEquals("the same language", listOf("en", "en"), engine.languages.toList())
    }

    @Test fun aMissingSentenceAtTheEndIsWrittenAgain() {
        engine.speech = { 2f }
        assertEquals("One A sentence.", write(10, listOf(Word("One", 0f, 6f)), sentence))
        assertEquals((6..9).toList(), secondsOf(1))
    }

    @Test fun aMissingSentenceAtTheStartIsWrittenAgain() {
        engine.speech = { 2f }
        assertEquals("A sentence. One", write(10, listOf(Word("One", 4f, 10f)), sentence))
        assertEquals((0..3).toList(), secondsOf(1))
    }

    @Test fun aTakeWithoutAGapIsWrittenOnce() {
        engine.speech = { fail("no gap to look at"); 0f }
        assertEquals("One Two", write(10, listOf(Word("One", 1f, 4f), Word("Two", 5f, 9f))))
        assertEquals(1, engine.heard.size)
    }

    @Test fun aLongSilenceIsNotWritten() {
        val pieces = mutableListOf<Int>()
        engine.speech = { pieces += it.size / Laptop.SAMPLE_RATE; 0.4f }
        assertEquals("One Two", write(80, listOf(Word("One", 0f, 3f), Word("Two", 78f, 80f))))
        assertEquals("small pieces", listOf(30, 30, 15), pieces)
        assertEquals("too little speech to write it", 1, engine.heard.size)
    }

    @Test fun aMissingSentenceGetsThreeTries() {
        engine.speech = { 2f }
        assertEquals("One A sentence.", write(10, listOf(Word("One", 0f, 6f)), emptyList(), emptyList(), sentence))
        assertEquals("after half a second of silence", listOf(-1) + (6..9), secondsOf(2))
        assertEquals("louder", 0.2f, engine.heard[3].last(), 0.001f)
    }

    @Test fun oneNewWordDoesNotChangeTheText() {
        engine.speech = { 2f }
        assertEquals("One Two", write(10, listOf(Word("One", 0f, 3f), Word("Two", 7f, 10f)), listOf(Word("Deus", 0f, 1f))))
        assertEquals("no other try", 2, engine.heard.size)
    }

    @Test fun aSampleSplitByThePipeIsWhole() {
        val sound = ByteArray(1_000) { (it * 7).toByte() }
        val whole = TakeSound().apply { add(sound) }
        val split = TakeSound().apply {
            add(sound.copyOfRange(0, 333))
            add(sound.copyOfRange(333, 334))
            add(sound.copyOfRange(334, 1_000))
        }
        assertEquals(whole.samples().flatMap { it.toList() }.toList(), split.samples().flatMap { it.toList() }.toList())
    }
}
