package com.raythurnvoid.onlywhispers

import android.content.ClipData
import android.content.Context
import android.os.Parcel
import android.os.PersistableBundle
import android.os.TransactionTooLargeException
import java.util.UUID

internal enum class CopyResult { Copied, TooLong, Failed }

// Binder has a shared 1 MiB buffer. Even smaller transactions can be refused.
private const val BINDER_BYTES = 1024 * 1024
internal const val MAX_CLIP_UNITS = BINDER_BYTES / 2
internal const val COPY_ID = "com.raythurnvoid.onlywhispers.copy"

internal fun copyText(
    text: CharSequence,
    start: Int = 0,
    end: Int = text.length,
    write: (String) -> CopyResult,
): CopyResult {
    if (start !in 0..text.length || end !in 0..text.length || start == end) return CopyResult.Failed
    // A String in a Parcel needs two bytes per UTF-16 unit, plus the clip itself.
    if (kotlin.math.abs(end - start) >= MAX_CLIP_UNITS) return CopyResult.TooLong
    return try {
        write(text.substring(minOf(start, end), maxOf(start, end)))
    } catch (error: Exception) {
        if (generateSequence<Throwable>(error) { it.cause }.any { it is TransactionTooLargeException }) {
            CopyResult.TooLong
        } else CopyResult.Failed
    }
}

internal fun Context.prepareClip(value: String, send: (ClipData, String) -> Boolean): CopyResult {
    val id = UUID.randomUUID().toString()
    val clip = ClipData.newPlainText(getString(R.string.transcript), value)
    clip.description.extras = PersistableBundle().apply {
        putBoolean("android.content.extra.IS_SENSITIVE", true)
        putString(COPY_ID, id)
    }
    val parcel = Parcel.obtain()
    try {
        clip.writeToParcel(parcel, 0)
        if (parcel.dataSize() >= BINDER_BYTES) return CopyResult.TooLong
    } finally {
        parcel.recycle()
    }
    return if (send(clip, id)) CopyResult.Copied else CopyResult.Failed
}
