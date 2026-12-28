package com.raythurnvoid.onlywhispers

import android.app.Activity
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale

internal class PhoneRecording(
    private val activity: Activity,
    private val pairing: Pairing,
    private val chosen: PairedLaptop,
    private val view: View,
) {
    val id = operationId()
    var stopped = false
        private set
    private var closing = false
    private var cancelled = false
    private lateinit var sending: Deferred<JSONObject>

    fun discard() {
        if (closing) return
        cancelled = true
        sending.cancel()
    }

    suspend fun run(): JSONObject? = coroutineScope {
        val status = view.findViewById<TextView>(R.id.take_status)
        val time = view.findViewById<TextView>(R.id.elapsed)
        val wave = view.findViewById<Wave>(R.id.take_wave)
        val stop = view.findViewById<View>(R.id.finish_take)
        val cancel = view.findViewById<View>(R.id.cancel_take)
        val recorder = Recorder { first, second -> launch { wave.add(first, second) } }
        stop.setOnClickListener {
            stopped = true
            stop.isEnabled = false
            recorder.stop()
        }
        sending = async {
            val laptop = Laptop.connect(activity, pairing.phoneKey(), listOf(chosen.current(pairing.laptops())))
            try {
                status.setText(R.string.recording)
                stop.isEnabled = true
                val start = SystemClock.elapsedRealtime()
                val timer = launch {
                    while (isActive && !stopped && !recorder.isStopped) {
                        val seconds = (SystemClock.elapsedRealtime() - start) / 1000
                        time.text = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
                        delay(250)
                    }
                }
                val sound = recorder.start(this)
                val result = laptop.sendSound({ sound }, take = id) {
                    stopped = true
                    timer.cancel()
                    wave.isWriting = true
                    status.setText(R.string.writing_transcript)
                    stop.show(false)
                }
                result
            } finally {
                closing = true
                cancel.isEnabled = false
                stop.isEnabled = false
                recorder.stop()
                laptop.close(cancelled = cancelled || !stopped)
            }
        }
        try {
            sending.await()
        } catch (error: CancellationException) {
            if (!isActive) throw error
            if (stopped) Toast.makeText(activity, if (cancelled) R.string.cancel_sent else R.string.uncertain, Toast.LENGTH_LONG).show()
            null
        }
    }
}
