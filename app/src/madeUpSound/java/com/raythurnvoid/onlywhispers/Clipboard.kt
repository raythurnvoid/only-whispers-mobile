package com.raythurnvoid.onlywhispers

import android.content.Context

internal var checkIsolatedCopy: ((String) -> Unit)? = null

// The isolated app checks each Copy in memory. It never writes the phone clipboard.
internal fun Context.writeClip(value: String): CopyResult = prepareClip(value) { clip, id ->
    val valid = clip.getItemAt(0).text == value && clip.description.extras?.getString(COPY_ID) == id &&
        clip.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true
    if (valid) checkIsolatedCopy?.invoke(value)
    valid
}
