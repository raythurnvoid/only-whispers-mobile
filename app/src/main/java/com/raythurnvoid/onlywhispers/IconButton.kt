package com.raythurnvoid.onlywhispers

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.widget.Button

/** A wide button with its icon next to the text. Android puts the icon at the edge. */
class IconButton(context: Context, attributes: AttributeSet) : Button(context, attributes) {
    override fun onDraw(canvas: Canvas) {
        val text = (0 until layout.lineCount).maxOf { layout.getLineWidth(it) }
        canvas.translate((width - compoundPaddingLeft - compoundPaddingRight - text) / 2, 0f)
        super.onDraw(canvas)
    }
}
