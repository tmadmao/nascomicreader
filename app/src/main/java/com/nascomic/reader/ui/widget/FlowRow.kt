package com.nascomic.reader.ui.widget

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import kotlin.math.max

/**
 * 一行排不下就折到下一行。
 *
 * 书架入口的胶囊按内容宽度排；屏幕窄、系统字号调大时排不开，宁可折行也不裁字。
 * 只做这一件事：不支持权重与基线对齐，间距固定取 6dp。
 */
class FlowRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    private val gap = (6 * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val limit = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        var lineWidth = 0
        var lineHeight = 0
        var total = 0
        var widest = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            measureChild(child, widthMeasureSpec, heightMeasureSpec)
            val w = child.measuredWidth
            val h = child.measuredHeight
            if (lineWidth > 0 && lineWidth + gap + w > limit) {
                widest = max(widest, lineWidth)
                total += lineHeight + gap
                lineWidth = 0
                lineHeight = 0
            }
            lineWidth += (if (lineWidth > 0) gap else 0) + w
            lineHeight = max(lineHeight, h)
        }
        widest = max(widest, lineWidth)
        total += lineHeight
        setMeasuredDimension(
            resolveSize(widest + paddingLeft + paddingRight, widthMeasureSpec),
            resolveSize(total + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val limit = width - paddingLeft - paddingRight
        var x = 0
        var y = paddingTop
        var lineHeight = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val w = child.measuredWidth
            val h = child.measuredHeight
            if (x > 0 && x + gap + w > limit) {
                x = 0
                y += lineHeight + gap
                lineHeight = 0
            }
            if (x > 0) x += gap
            child.layout(paddingLeft + x, y, paddingLeft + x + w, y + h)
            x += w
            lineHeight = max(lineHeight, h)
        }
    }
}
