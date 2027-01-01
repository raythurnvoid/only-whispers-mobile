package com.raythurnvoid.onlywhispers

import android.content.Context
import android.util.AttributeSet
import androidx.core.widget.NestedScrollView

/** Leave room below the list for the phone model. */
class ComputerList(context: Context, attrs: AttributeSet) : NestedScrollView(context, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limit = (resources.configuration.screenHeightDp * resources.displayMetrics.density * 0.36f).toInt()
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
    }
}
