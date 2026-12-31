package com.raythurnvoid.onlywhispers

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.FloatByReference
import org.json.JSONArray
import java.io.File
import java.io.IOException

/** [start] and [end] are seconds in the sound. A joined word has no space in front. */
internal class Word(val text: String, val start: Float, val end: Float, val isJoined: Boolean = false)

/** Writes text on the phone. Only one thread may use it. */
internal interface SpeechEngine {
    /** Does nothing when the model is loaded already. */
    fun load(folder: File)
    /** One of "en", "it" and "pt", or null when it is not sure. */
    fun language(sound: FloatArray): String?
    fun words(language: String, sound: Sequence<FloatArray>): List<Word>
    /** The number of samples with speech. */
    fun speech(sound: FloatArray): Int
    fun free()
}

/** TinyASR, through its C functions. See THIRD_PARTY.md and scripts/build-tinyasr.sh. */
internal object TinyAsr : SpeechEngine {
    @Suppress("FunctionName")
    internal interface Functions : Library {
        fun tinyasr_load_file(speech: String, voice: String, error: ByteArray, size: Long): Pointer?
        fun tinyasr_set_threads(models: Pointer, threads: Int)
        fun tinyasr_free(models: Pointer)
        fun tinyasr_file_new(models: Pointer, language: String, beam: Int, error: ByteArray, size: Long): Pointer?
        fun tinyasr_file_push(file: Pointer, sound: FloatArray, size: Long)
        fun tinyasr_file_finish(file: Pointer)
        fun tinyasr_file_next(file: Pointer): Pointer?
        fun tinyasr_file_free(file: Pointer)
        fun tinylid_load(model: ByteArray, size: Long): Pointer?
        fun tinylid_set_vad(model: Pointer, voice: ByteArray, size: Long): Int
        fun tinylid_detect(model: Pointer, sound: FloatArray, size: Long, languages: String, language: ByteArray,
            languageSize: Long, probability: FloatByReference): Int
        fun tinylid_speech(model: Pointer, sound: FloatArray, size: Long, speech: FloatArray): Long
        fun tinylid_free(model: Pointer)
    }

    @Suppress("FunctionName")
    internal interface LibC : Library {
        fun sched_setaffinity(thread: Int, size: Long, cores: ByteArray): Int
    }

    private val functions by lazy { Native.load("tinyasr", Functions::class.java) }
    private var models: Pointer? = null
    private var languages: Pointer? = null

    override fun load(folder: File) {
        if (models != null) return
        val cores = useLargeCores()
        val error = ByteArray(ERROR_BYTES)
        val voice = File(folder, PhoneSpeech.VOICE)
        models = functions.tinyasr_load_file(File(folder, PhoneSpeech.SPEECH).path, voice.path, error, error.size.toLong())
            ?: throw IOException(Native.toString(error))
        functions.tinyasr_set_threads(models!!, cores)
        val bytes = File(folder, PhoneSpeech.LANGUAGE).readBytes()
        languages = functions.tinylid_load(bytes, bytes.size.toLong())
        val voiceBytes = voice.readBytes()
        if (languages == null || functions.tinylid_set_vad(languages!!, voiceBytes, voiceBytes.size.toLong()) != 0) {
            free()
            throw IOException("The language model does not load.")
        }
    }

    /** The small cores of a phone are many times slower. Returns the number of threads for the engine. */
    private fun useLargeCores(): Int = try {
        val speeds = generateSequence(0) { it + 1 }.map { File("/sys/devices/system/cpu/cpu$it/cpu_capacity") }
            .takeWhile { it.exists() }.map { it.readText().trim().toInt() }.toList()
        val large = speeds.indices.filter { speeds[it] >= speeds.max() * 0.9 }
        val cores = ByteArray(128)
        for (core in large) cores[core / 8] = (cores[core / 8].toInt() or (1 shl core % 8)).toByte()
        val isSet = large.isNotEmpty() &&
            Native.load("c", LibC::class.java).sched_setaffinity(0, cores.size.toLong(), cores) == 0
        if (isSet) large.size else 1
    } catch (_: IOException) {
        1
    }

    override fun language(sound: FloatArray): String? {
        val code = ByteArray(32)
        val probability = FloatByReference()
        val found = functions.tinylid_detect(languages!!, sound, sound.size.toLong(), PhoneSpeech.LANGUAGES.joinToString(","),
            code, code.size.toLong(), probability)
        return if (found == 1 && probability.value >= SURE) Native.toString(code) else null
    }

    override fun words(language: String, sound: Sequence<FloatArray>): List<Word> {
        val error = ByteArray(ERROR_BYTES)
        // One guess at a time (beam 1). More guesses returned no text for some long sentences.
        val file = functions.tinyasr_file_new(models!!, language, 1, error, error.size.toLong())
            ?: throw IOException(Native.toString(error))
        val result = mutableListOf<Word>()
        fun read() {
            while (true) {
                val words = JSONArray(functions.tinyasr_file_next(file)?.getString(0, "UTF-8") ?: return)
                for (i in 0 until words.length()) {
                    val word = words.getJSONObject(i)
                    result += Word(word.getString("text"), word.getDouble("start").toFloat(), word.getDouble("end").toFloat(),
                        word.optBoolean("join"))
                }
            }
        }
        try {
            for (part in sound) {
                functions.tinyasr_file_push(file, part, part.size.toLong())
                read()
            }
            functions.tinyasr_file_finish(file)
            read()
        } finally {
            functions.tinyasr_file_free(file)
        }
        return result
    }

    override fun speech(sound: FloatArray) =
        functions.tinylid_speech(languages!!, sound, sound.size.toLong(), FloatArray(sound.size)).toInt()

    override fun free() {
        models?.let(functions::tinyasr_free)
        models = null
        languages?.let(functions::tinylid_free)
        languages = null
    }

    private const val ERROR_BYTES = 512
    /** Below this, the guess was often wrong for quiet sound. */
    private const val SURE = 0.1f
}
