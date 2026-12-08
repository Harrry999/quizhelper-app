package com.quizhelper.app

import android.content.Context
import android.util.AttributeSet
import android.widget.ScrollView

/**
 * ScrollView có chiều cao tối đa, dùng cho khung hiển thị đáp án dài.
 */
class MaxHeightScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ScrollView(context, attrs) {

    private val maxHeightPixels: Int = (260f * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limitedHeightSpec = MeasureSpec.makeMeasureSpec(maxHeightPixels, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, limitedHeightSpec)
    }
}
