package com.raythurnvoid.onlywhispers

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.math.sqrt

/** The speech model on the phone did not work. */
class PhoneSpeechException(cause: Throwable) : Exception(cause)

/** The speech model on this phone: an optional download for local dictation. */
internal object PhoneSpeech {
    enum class Step { NONE, DOWNLOADING, TESTING, READY, TOO_SLOW, STOPPED, FULL }
    data class State(val step: Step, val percent: Int = 0)

    /** [zipped] and [size] are bytes. [hash] is the SHA-256 of the zipped file. */
    class ModelFile(val name: String, val zipped: Long, val size: Long, val hash: String)

    const val SPEECH = "en-es-it-pt.tzf"
    const val VOICE = "silero_vad.onnx"
    const val LANGUAGE = "tinylid.bin"
    val LANGUAGES = listOf("en", "it", "pt")

    val state = MutableStateFlow(State(Step.NONE))
    val isReady get() = state.value.step == Step.READY

    // Tests replace these.
    var engine: SpeechEngine = TinyAsr
    var source = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239/models/"
    var files = listOf(
        ModelFile(SPEECH, 32_201_841, 36_923_569, "7f2dcfcf16abd076769291aff538afa48ae08697c1ec69b90c7b9896f28b2e20"),
        ModelFile(VOICE, 1_936_861, 2_204_103, "4f4fd094f7d05a852d037c5c190c91fd2c0b87047f4f788da63ad7322e7fbc13"),
        ModelFile(LANGUAGE, 3_877_996, 4_443_098, "40237963d6012b31ac8a62a3efe887f0a1a1a07ed6dd99bf0b3e48b739029876"),
    )

    /** It lives as long as the app, so leaving the page does not stop a download. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** The engine takes one job at a time. So two takes never mix, and a model in use is never freed. */
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "phone speech") }.asCoroutineDispatcher()
    private var folder: File? = null
    private lateinit var saved: SharedPreferences
    var phoneOnly: Boolean
        get() = saved.getBoolean("phoneOnly", false)
        set(value) { saved.edit().putBoolean("phoneOnly", value).apply() }

    private var install: Job? = null
    private val installing = Mutex()
    private var freeing: Job? = null
    /** The running takes of both keyboards. They can still need the model. */
    val takes = MutableStateFlow(0)

    /** Reads what the last run of the app left. Each part of the app calls it when it opens. */
    fun open(context: Context) {
        if (folder != null) return
        val folder = File(context.noBackupFilesDir, "speech").also { folder = it }
        saved = context.getSharedPreferences("keyboard", Context.MODE_PRIVATE)
        val result = saved.getString(SAVED, null)
        state.value = State(when {
            result == Step.READY.name && files.all { File(folder, it.name).exists() } -> Step.READY
            result == Step.TOO_SLOW.name -> Step.TOO_SLOW
            // Android can end the app before the files are gone.
            result == Step.NONE.name -> Step.NONE.also { folder.deleteRecursively() }
            // Android ended the app during a download or the speed test. "Try again" goes on from there.
            folder.list()?.isNotEmpty() == true -> Step.STOPPED
            else -> Step.NONE
        })
    }

    /** A new job stops the old one and waits for its end. Only the newest job may change [state]. */
    @Synchronized private fun change(step: Step, action: suspend CoroutineScope.() -> Unit) {
        install?.cancel()
        saved.edit().putString(SAVED, step.name).apply()
        state.value = State(step)
        install = scope.launch { installing.withLock { action() } }
    }

    @Synchronized private fun show(job: Job, next: State) {
        if (job !== install || !job.isActive) return
        if (next.step == Step.READY || next.step == Step.TOO_SLOW) saved.edit().putString(SAVED, next.step.name).apply()
        state.value = next
    }

    fun download(context: Context) {
        if (state.value.step == Step.DOWNLOADING || state.value.step == Step.TESTING) return
        val resources = context.applicationContext.resources
        change(Step.DOWNLOADING) {
            val job = coroutineContext.job
            val folder = folder!!.apply { mkdirs() }
            try {
                // Android can end the app in the middle of a file.
                for (file in files) {
                    File(folder, file.name + ".new").delete()
                    if (File(folder, file.name).exists()) part(folder, file).delete()
                }
                if (needsSpace(folder)) return@change show(job, State(Step.FULL))
                for (file in files) fetch(folder, file) { show(job, State(Step.DOWNLOADING, percent(folder))) }
                show(job, State(Step.TESTING))
                // A failed test deletes the files, and a take can still need them.
                takes.first { it == 0 }
                val sentence = resources.openRawResource(R.raw.speed_test).use { it.readBytes() }
                val isFast = withContext(worker) { isFast(folder, sentence) }
                ensureActive()
                if (!isFast) folder.deleteRecursively()
                show(job, State(if (isFast) Step.READY else Step.TOO_SLOW))
            } catch (_: IOException) {
                show(job, State(if (needsSpace(folder)) Step.FULL else Step.STOPPED))
            } catch (_: PhoneSpeechException) {
                folder.deleteRecursively()
                show(job, State(Step.STOPPED))
            }
        }
    }

    /** Keeps the files until [release]. True when the model is ready. */
    fun hold(): Boolean {
        takes.update { it + 1 }
        return isReady
    }

    fun release() {
        takes.update { it - 1 }
        freeLater()
    }

    fun remove() = change(Step.NONE) {
        takes.first { it == 0 }
        withContext(worker) { engine.free() }
        folder!!.deleteRecursively()
    }

    private fun needsSpace(folder: File): Boolean {
        val missing = files.filterNot { File(folder, it.name).exists() }
        return folder.usableSpace < missing.sumOf { it.zipped - part(folder, it).length() + it.size }
    }

    private fun percent(folder: File): Int {
        val done = files.sumOf { if (File(folder, it.name).exists()) it.zipped else part(folder, it).length() }
        return (done * 100 / files.sumOf { it.zipped }).toInt()
    }

    private fun part(folder: File, file: ModelFile) = File(folder, file.name + ".gz.part")

    private suspend fun fetch(folder: File, file: ModelFile, onPart: () -> Unit) {
        val ready = File(folder, file.name)
        if (ready.exists()) return
        val part = part(folder, file)
        if (part.length() < file.zipped) receive(file, part, onPart)
        if (part.length() < file.zipped) throw IOException("The connection ended early.")
        if (part.length() != file.zipped || hash(part) != file.hash) {
            part.delete()
            throw IOException("This is not the file of the model.")
        }
        val new = File(folder, file.name + ".new")
        GZIPInputStream(part.inputStream().buffered()).use { input -> new.outputStream().use { input.copyTo(it) } }
        currentCoroutineContext().ensureActive()
        if (!new.renameTo(ready)) throw IOException("The phone could not save the model.")
        part.delete()
    }

    private suspend fun receive(file: ModelFile, part: File, onPart: () -> Unit) {
        val start = part.length()
        val connection = URL("$source${file.name}.gz").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = NETWORK_MS
            connection.readTimeout = NETWORK_MS
            // Without this, Android can unpack the file on the way.
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (start > 0) connection.setRequestProperty("Range", "bytes=$start-")
            val isRest = when (connection.responseCode) {
                HttpURLConnection.HTTP_OK -> false
                HttpURLConnection.HTTP_PARTIAL -> connection.getHeaderField("Content-Range")?.startsWith("bytes $start-") == true ||
                    throw IOException("The server sent another part.")
                else -> throw IOException("The server answered ${connection.responseCode}.")
            }
            connection.inputStream.use { input ->
                FileOutputStream(part, isRest).use { output ->
                    val bytes = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = input.read(bytes)
                        if (size < 0) break
                        output.write(bytes, 0, size)
                        if (part.length() > file.zipped) break
                        onPart()
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun hash(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val size = input.read(bytes)
                if (size < 0) break
                hash.update(bytes, 0, size)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    /** The first run is only to warm up. */
    private fun isFast(folder: File, sentence: ByteArray): Boolean = try {
        engine.load(folder)
        val take = TakeSound().apply { add(sentence) }
        val times = List(4) {
            val start = System.nanoTime()
            write(take.samples())
            System.nanoTime() - start
        }
        times.drop(1).min() < FAST_NS
    } catch (error: Exception) {
        throw PhoneSpeechException(error)
    } catch (error: LinkageError) {
        throw PhoneSpeechException(error)
    } finally {
        engine.free()
    }

    /** Silence in front and louder sound help only when the engine finds no words at all. */
    private fun write(sound: Sequence<FloatArray>): String {
        val language = language(sound)
        val words = engine.words(language, sound)
        return text(withMissing(words, language, sound)).ifBlank {
            text(engine.words(language, silence() + sound))
        }.ifBlank {
            val louder = louder(sound)
            // The engine can hear another language in the louder sound, and either one can be right.
            setOf(language(louder), language).firstNotNullOfOrNull { text(engine.words(it, louder)).ifBlank { null } }.orEmpty()
        }.trim()
    }

    private fun silence() = sequenceOf(FloatArray(Laptop.SAMPLE_RATE / 2))

    private fun text(words: List<Word>) = buildString {
        for (word in words) {
            if (isNotEmpty() && !word.isJoined) append(' ')
            append(word.text)
        }
    }

    /** Sometimes the engine leaves out a sentence next to a pause and does not say so. Write speech without words again, alone. */
    private fun withMissing(words: List<Word>, language: String, sound: Sequence<FloatArray>): List<Word> {
        if (words.isEmpty()) return words
        val end = sound.sumOf { it.size } / Laptop.SAMPLE_RATE.toFloat()
        val result = mutableListOf<Word>()
        for (word in words + Word("", end, end)) {
            val from = result.lastOrNull()?.end ?: 0f
            if (word.start - from >= MISSING_S) {
                // Pieces of 30 seconds, so a long silence does not need much memory.
                val speech = generateSequence(from) { it + 30 }.takeWhile { it < word.start }
                    .sumOf { engine.speech(start(part(sound, it, word.start))) }
                if (speech >= MISSING_S * Laptop.SAMPLE_RATE) result += missing(language, part(sound, from, word.start))
            }
            result += word
        }
        return result.dropLast(1)
    }

    /** One word alone is often wrong. */
    private fun missing(language: String, sound: Sequence<FloatArray>): List<Word> =
        sequenceOf(sound, silence() + sound, louder(sound)).map { engine.words(language, it) }
            .firstOrNull { it.isNotEmpty() }?.takeIf { it.size > 1 }.orEmpty()

    /** [from] and [to] are seconds. */
    private fun part(sound: Sequence<FloatArray>, from: Float, to: Float) = sequence {
        val first = (from * Laptop.SAMPLE_RATE).toInt()
        val last = (to * Laptop.SAMPLE_RATE).toInt()
        var at = 0
        for (part in sound) {
            if (at >= last) break
            if (at + part.size > first) yield(part.copyOfRange(maxOf(first - at, 0), minOf(last - at, part.size)))
            at += part.size
        }
    }

    /** Each take can have another language. When the engine is not sure, the language with the most words wins. */
    private fun language(sound: Sequence<FloatArray>) = engine.language(start(sound))
        ?: LANGUAGES.sortedByDescending { it == Locale.getDefault().language }.maxBy { language ->
            engine.words(language, startParts(sound)).count { !it.isJoined }
        }

    /** The first 30 seconds are enough to choose, so a long take is not slow. */
    private fun startParts(sound: Sequence<FloatArray>) = sequence {
        var size = 0
        for (part in sound) {
            if (size >= 30 * Laptop.SAMPLE_RATE) break
            yield(part)
            size += part.size
        }
    }

    /** Android records speech quietly, and the engine can miss all of it. The loudest fifth of the parts shows how loud the voice is. */
    private fun louder(sound: Sequence<FloatArray>): Sequence<FloatArray> {
        val levels = sound.map { part -> sqrt(part.sumOf { it.toDouble() * it } / part.size.coerceAtLeast(1)) }.sortedDescending().toList()
        val times = (VOICE_LEVEL / levels[levels.size / 5]).coerceIn(1.0, 100.0).toFloat()
        return sound.map { part -> FloatArray(part.size) { (part[it] * times).coerceIn(-1f, 1f) } }
    }

    /** The engine reads the language from the first 30 seconds. */
    private fun start(sound: Sequence<FloatArray>): FloatArray {
        val start = FloatArray(30 * Laptop.SAMPLE_RATE)
        var size = 0
        for (part in sound) {
            val length = minOf(part.size, start.size - size)
            part.copyInto(start, size, 0, length)
            size += length
            if (size == start.size) break
        }
        return start.copyOf(size)
    }

    /** Loads the model while the user speaks. Nothing waits for it. */
    fun load() {
        freeing?.cancel()
        scope.launch(worker) {
            try {
                if (isReady) engine.load(folder!!)
            } catch (_: Exception) {
                // The same error comes again in text().
            } catch (_: LinkageError) {
            }
        }
    }

    suspend fun text(take: TakeSound): String = withContext(worker) {
        try {
            engine.load(folder!!)
        } catch (error: Exception) {
            broken()
            throw PhoneSpeechException(error)
        } catch (error: LinkageError) {
            broken()
            throw PhoneSpeechException(error)
        }
        try {
            // Checks at each part if the user cancelled.
            write(take.samples().onEach { ensureActive() })
        } catch (error: Exception) {
            ensureActive()
            throw PhoneSpeechException(error)
        }
    }

    /** The files are damaged: offer the download again. */
    private fun broken() {
        if (isReady) remove()
    }

    /** The next take often comes soon, so keep the model for a minute. */
    private fun freeLater() {
        if (!isReady) return
        freeing?.cancel()
        freeing = scope.launch {
            delay(FREE_MS)
            withContext(worker) { engine.free() }
        }
    }

    private const val SAVED = "phone_speech"
    private const val NETWORK_MS = 15_000
    private const val FAST_NS = 1_000_000_000L
    private const val FREE_MS = 60_000L
    /** -14 dB. Quieter gave no text for some recordings of a Pixel 6 Pro. */
    private const val VOICE_LEVEL = 0.2
    /** With 1 second, some test takes got a wrong word. */
    private const val MISSING_S = 1.5f
}
