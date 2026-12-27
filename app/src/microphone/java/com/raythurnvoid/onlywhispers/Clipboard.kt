package com.raythurnvoid.onlywhispers

import android.content.ClipboardManager
import android.content.Context

internal fun Context.writeClip(value: String): CopyResult = prepareClip(value) { clip, id ->
    val clipboard = getSystemService(ClipboardManager::class.java)
    clipboard.setPrimaryClip(clip)
    // Check our marker without reading any clipboard text.
    clipboard.primaryClipDescription?.extras?.getString(COPY_ID) == id
}
