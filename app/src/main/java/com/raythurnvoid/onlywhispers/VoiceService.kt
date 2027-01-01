package com.raythurnvoid.onlywhispers

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.text.InputType
import android.widget.Toast
import com.raythurnvoid.onlywhispers.voice.IVoiceInput
import com.raythurnvoid.onlywhispers.voice.IVoiceInputCallback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.InputStream

/**
 * Only for the maranza-type keyboard. It stays open and records, and this service gets the text from the computer or
 * from the speech model on this phone.
 * Every other keyboard uses [DictationKeyboard].
 */
class VoiceService : Service() {
    private val scope = MainScope()
    private val connect: suspend (Context, Pairing, List<PairedLaptop>, () -> Boolean,
        suspend (PairedLaptop) -> ReceiveChannel<ByteArray>) -> String? = { context, pairing, laptops, cancelled, start ->
            Laptop.keyboard(context, pairing, laptops, cancelled, start = start, useVoiceOrder = true)
        }
    private val openPipe: () -> Pair<InputStream, ParcelFileDescriptor> = {
        val (read, write) = ParcelFileDescriptor.createPipe()
        ParcelFileDescriptor.AutoCloseInputStream(read) to write
    }

    private class Take(val callback: IVoiceInputCallback, val phoneOnly: Boolean) {
        var asked = false
        var cancelled = false
    }
    private var take: Take? = null
    private var work: Job? = null

    private val binder = object : IVoiceInput.Stub() {
        private var menu = emptyList<PairedLaptop>()
        private var revision: String? = null

        @Synchronized override fun computers(): Bundle {
            checkCaller()
            menu = Pairing(this@VoiceService).laptops().voiceOrder()
            revision = java.util.UUID.randomUUID().toString()
            return Bundle().apply {
                putString("revision", revision)
                putStringArray("names", menu.map { it.label }.toTypedArray())
            }
        }

        @Synchronized override fun setComputerOrder(revision: String, order: IntArray): Boolean {
            checkCaller()
            if (revision != this.revision) return false
            return Pairing(this@VoiceService).setVoiceOrder(menu, order)
        }

        override fun prepare() {
            checkCaller()
            scope.launch { ReadyService.prepare(this@VoiceService) }
        }

        override fun start(callback: IVoiceInputCallback) {
            checkCaller()
            val next = Take(callback, PhoneSpeech.phoneOnly)
            scope.launch { begin(next) }
        }

        override fun cancel() {
            checkCaller()
            scope.launch {
                searchedAt = null
                take?.cancelled = true
                work?.cancel()
            }
        }

        /** The word is saved before this returns. The keyboard can disconnect at once. */
        override fun addWord(word: String): Boolean {
            checkCaller()
            if (!Pairing(this@VoiceService).addWord(word)) return false
            scope.launch { ReadyService.sendWords(this@VoiceService) }
            return true
        }
    }

    override fun onCreate() {
        super.onCreate()
        PhoneSpeech.open(this)
    }

    override fun onBind(intent: Intent?) = binder

    /** Without an earlier cancel, the computer keeps the text. */
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** Any app can bind this service, so each call checks who it is. */
    private fun checkCaller() {
        val packages = packageManager.getPackagesForUid(Binder.getCallingUid()).orEmpty()
        if (KEYBOARD !in packages ||
            !packageManager.hasSigningCertificate(KEYBOARD, KEYBOARD_CERTIFICATE, PackageManager.CERT_INPUT_SHA256)
        ) throw SecurityException("Only for maranza-type")
    }

    private fun begin(next: Take) {
        val previous = work
        previous?.cancel()
        take = next
        work = scope.launch {
            previous?.join()
            try {
                val answer = try {
                    dictate(next)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: RemoteException) {
                    throw error
                } catch (error: Exception) {
                    if (!isActive || take !== next) return@launch
                    if (next.phoneOnly && !next.asked) {
                        // An early onProblem would start Google. Requires a keyboard that ignores blank text.
                        Toast.makeText(this@VoiceService, R.string.model_unavailable, Toast.LENGTH_LONG).show()
                        return@launch next.callback.onText("")
                    }
                    return@launch next.callback.onProblem(problemText(error), canSayAgain(error))
                }
                if (answer == null) next.callback.onNoComputer()
                else next.callback.onText(fieldText(answer, InputType.TYPE_CLASS_TEXT))
            } catch (_: RemoteException) {
                // The keyboard ended. The computer keeps the text.
            }
        }
    }

    private suspend fun dictate(take: Take): String? {
        val pairing = Pairing(this)
        val sound = TakeSound()
        fun listen(name: String): ReceiveChannel<ByteArray> {
            val (read, write) = openPipe()
            val parts = receive(read, sound)
            // Android sends a copy. The pipe ends only when no open copy is left.
            write.use { take.callback.onListen(it, name) }
            take.asked = true
            return parts
        }
        return try {
            textFor(sound, take.phoneOnly,
                computer = { connect(this, pairing, pairing.laptops(), { take.cancelled }) { listen(it.label) } },
                recordHere = { listen(getString(R.string.this_phone)) })
        } finally {
            // Not after Cancel.
            if (!take.phoneOnly && !sound.started && currentCoroutineContext().isActive) searchedAt = SystemClock.elapsedRealtime()
        }
    }

    /** Not a child of the take: a read ends only when the keyboard closes the pipe. [take] keeps the sound too. */
    private fun receive(pipe: InputStream, take: TakeSound): ReceiveChannel<ByteArray> {
        take.started = true
        val sound = Channel<ByteArray>(Channel.UNLIMITED)
        scope.launch(Dispatchers.IO) {
            try {
                pipe.use { input ->
                    val part = ByteArray(PART_BYTES)
                    var left = MAX_BYTES
                    while (left > 0) {
                        val size = input.read(part, 0, minOf(part.size, left))
                        if (size < 0) break
                        val bytes = part.copyOf(size)
                        take.add(bytes)
                        sound.trySend(bytes)
                        left -= size
                    }
                }
                take.end()
                sound.close()
            } catch (error: IOException) {
                val problem = MicrophoneException(error)
                take.end(problem)
                sound.close(problem)
            }
        }
        return sound
    }

    internal companion object {
        private const val KEYBOARD = "com.raythurnvoid.maranzatype.offline"
        /** SHA-256 of the certificate that signs maranza-type. */
        private val KEYBOARD_CERTIFICATE = "3f573c4d4916acf265008b59e9c4b1c071fe56867959305b22c4593695115ee2"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        /** 100 ms of 16 kHz, 16-bit, mono sound. */
        private const val PART_BYTES = 3_200
        /** Ten minutes, the same limit as in [Recorder]. */
        private const val MAX_BYTES = 19_200_000
        private const val SEARCHED_MS = 3_000L
        private var searchedAt: Long? = null

        /**
         * True once, right after maranza-type found no computer and no speech model on this phone. It then opens
         * [DictationKeyboard] for Google speech, and a second search would only make the user wait again.
         */
        fun hasJustSearched(): Boolean {
            val time = searchedAt
            searchedAt = null
            return time != null && SystemClock.elapsedRealtime() - time < SEARCHED_MS
        }
    }
}
