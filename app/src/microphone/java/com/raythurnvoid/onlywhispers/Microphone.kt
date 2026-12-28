package com.raythurnvoid.onlywhispers

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

/** The microphone of the phone. The test build with a made-up sound has its own file for this class. */
internal class Microphone : AutoCloseable {
    @SuppressLint("MissingPermission")
    private val record = AudioRecord.Builder()
        .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(Laptop.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build(),
        )
        .setBufferSizeInBytes(32_000)
        .build()

    fun start() = record.startRecording()

    fun read(part: ByteArray): Int = record.read(part, 0, part.size)

    override fun close() = record.release()

    companion object {
        const val real = true
        fun isAllowed(context: Context) =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
}
