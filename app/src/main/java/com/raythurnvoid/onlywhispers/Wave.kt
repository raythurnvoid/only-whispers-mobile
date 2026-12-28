package com.raythurnvoid.onlywhispers

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.max

/** The picture of the voice: one bar for each 50 ms, the newest one at the right. For another picture only this class changes. */
class Wave(context: Context, attributes: AttributeSet) : View(context, attributes) {
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accent = context.getColor(R.color.tab_ink)
    private val rest = context.getColor(R.color.ornament)
    private val mix = ArgbEvaluator()
    /** The newest one is first. Enough for a turned phone. */
    private val levels = FloatArray(300)

    /** While the laptop writes, the bars stay and a light goes over them. */
    var isWriting = false
        set(value) {
            field = value
            invalidate()
        }

    /** Two levels from 0 to 1. They come together, but the picture moves every 50 ms. */
    fun add(first: Float, second: Float) {
        add(first)
        postDelayed({ if (!isWriting) add(second) }, 50)
    }

    private fun add(level: Float) {
        levels.copyInto(levels, 1, 0, levels.size - 1)
        levels[0] = level
        invalidate()
    }

    fun clear() {
        levels.fill(0f)
        isWriting = false
    }

    /** The keyboard gives it the free space. Without this it would take the whole screen. */
    override fun onMeasure(width: Int, height: Int) =
        setMeasuredDimension(getDefaultSize(0, width), resolveSize(suggestedMinimumHeight, height))

    override fun onDraw(canvas: Canvas) {
        val bar = 4 * dp
        val count = ((width + 3 * dp) / (7 * dp)).toInt()
        val light = SystemClock.uptimeMillis() % LIGHT_MS / LIGHT_MS.toFloat() * (count + 20) - 10
        for (i in 0 until count) {
            val right = width - i * 7 * dp
            val half = max(bar, levels[i] * height * 0.9f) / 2
            paint.color = when {
                isWriting -> mix.evaluate(max(0f, 1 - abs(count - i - light) / 9), rest, accent) as Int
                levels[i] == 0f -> rest
                else -> accent
            }
            // The older, the paler.
            if (!isWriting) paint.alpha = (255 * max(0.25f, 1 - i / 60f)).toInt()
            canvas.drawRoundRect(right - bar, height / 2f - half, right, height / 2f + half, bar / 2, bar / 2, paint)
        }
        if (isWriting && ValueAnimator.areAnimatorsEnabled()) postInvalidateOnAnimation()
    }

    private companion object {
        const val LIGHT_MS = 1_300L
    }
}
