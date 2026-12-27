package com.raythurnvoid.onlywhispers

import android.content.Context
import android.content.res.Configuration

// Our keyboard is as high as the normal keyboard of the user, so nothing jumps when they change.

private fun Context.heights() = getSharedPreferences("height", Context.MODE_PRIVATE)

private fun Context.orientation() = resources.configuration.orientation

/** [height] is the real one of the normal keyboard, with Android's bar under it. */
fun Context.saveKeyboardHeight(height: Int) = heights().edit().putInt("${orientation()}", height).apply()

/** With Android's [bar] under it. Nothing is saved: then it is the height of HeliBoard with its normal settings. */
fun Context.keyboardHeight(bar: Int): Int {
    val saved = heights().getInt("${orientation()}", 0)
    if (saved > 0) return saved
    val screen = resources.displayMetrics
    // The keys and the strip over them.
    val height = if (orientation() == Configuration.ORIENTATION_LANDSCAPE) screen.heightPixels * 0.45f + 36 * screen.density
    else screen.widthPixels * 0.618f + 40 * screen.density
    return height.toInt() + bar
}
