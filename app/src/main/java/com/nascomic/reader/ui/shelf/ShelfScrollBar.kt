package com.nascomic.reader.ui.shelf

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.nascomic.reader.R

/**
 * 书架右侧那条可拖动的滚动条。
 *
 * 书多的时候只靠甩动翻不到想要的那一段，这里按「已滚 / 可滚」画一个滑块，
 * 按住上下拖就能按比例定位。轨道只在列表真能滚动时出现，书少时整条不占视线。
 *
 */
class ShelfScrollBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : View(context, attrs, defStyle) {

    /** 拖到某个比例（0 顶部 … 1 底部），由外面换算成滚动距离 */
    var onFraction: ((Float) -> Unit)? = null
    var onDragStarted: (() -> Unit)? = null
    var onDragEnded: (() -> Unit)? = null

    private var fraction = 0f
    private var scrollable = false
    private var thumbHeight = 0f
    private var thumbTop = 0f
    private var dragging = false
    private var grabOffset = 0f

    /** 轨道两端各留一点，滑块顶部/底部不会顶到屏幕边 */
    private val inset = dp(4).toFloat()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.shelf_scroll_track)
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.shelf_scroll_thumb)
    }
    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.brand_accent)
    }

    fun sync(position: Float, visibleFraction: Float) {
        val available = height - inset * 2
        if (available <= 1f) {
            hide()
            return
        }
        // 拖动期间固定滑块几何，避免列表回调改变手指下的位置。
        if (!dragging) {
            fraction = position.coerceIn(0f, 1f)
            val maxThumb = available - minOf(dp(8).toFloat(), available / 2f)
            val minThumb = minOf(dp(MIN_THUMB_DP).toFloat(), maxThumb)
            thumbHeight = (available * visibleFraction).coerceIn(minThumb, maxThumb)
            thumbTop = inset + (available - thumbHeight) * fraction
        }
        scrollable = true
        visibility = VISIBLE
        invalidate()
    }

    fun hide() {
        if (!scrollable) return
        scrollable = false
        endDrag()
        visibility = INVISIBLE
    }

    private fun endDrag() {
        if (!dragging) return
        dragging = false
        isPressed = false
        parent?.requestDisallowInterceptTouchEvent(false)
        onDragEnded?.invoke()
    }

    override fun onDraw(canvas: Canvas) {
        if (!scrollable || thumbHeight <= 0f) return
        val cx = width / 2f
        val trackWidth = dp(TRACK_DP).toFloat()
        val thumbWidth = dp(if (dragging) THUMB_ACTIVE_DP else THUMB_DP).toFloat()
        val r = thumbWidth / 2f

        canvas.drawRoundRect(
            cx - trackWidth / 2f, inset,
            cx + trackWidth / 2f, height - inset,
            trackWidth / 2f, trackWidth / 2f, trackPaint,
        )
        canvas.drawRoundRect(
            cx - thumbWidth / 2f, thumbTop,
            cx + thumbWidth / 2f, thumbTop + thumbHeight,
            r, r, if (dragging) activePaint else thumbPaint,
        )
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!scrollable) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = true
                isPressed = true
                parent?.requestDisallowInterceptTouchEvent(true)
                onDragStarted?.invoke()
                val onThumb = event.y >= thumbTop && event.y <= thumbTop + thumbHeight
                grabOffset = if (onThumb) event.y - thumbTop else thumbHeight / 2f
                if (!onThumb) pick(event.y)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                pick(event.y)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (event.actionMasked == MotionEvent.ACTION_UP) pick(event.y)
                endDrag()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 保持抓住滑块的位置；点轨道时抓住滑块中心。 */
    private fun pick(y: Float) {
        val available = height - inset * 2 - thumbHeight
        if (available <= 0f) return
        val target = ((y - inset - grabOffset) / available).coerceIn(0f, 1f)
        if (target == fraction) return
        fraction = target
        thumbTop = inset + available * fraction
        onFraction?.invoke(fraction)
        invalidate()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val TRACK_DP = 3
        const val THUMB_DP = 4
        const val THUMB_ACTIVE_DP = 6
        const val MIN_THUMB_DP = 40
    }
}
