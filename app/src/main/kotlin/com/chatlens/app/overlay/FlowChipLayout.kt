package com.chatlens.app.overlay

import android.content.Context
import android.view.ViewGroup
import kotlin.math.max

/**
 * Lightweight auto-wrapping horizontal flow container for overlay chips so all options
 * stay visible on one screen without awkward nested horizontal scrollbars.
 */
internal class FlowChipLayout(
    context: Context,
    private val horizontalSpacingPx: Int,
    private val verticalSpacingPx: Int,
) : ViewGroup(context) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val maxContentWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        }

        val childWidthSpec = if (widthMode == MeasureSpec.UNSPECIFIED) {
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        } else {
            MeasureSpec.makeMeasureSpec(maxContentWidth, MeasureSpec.AT_MOST)
        }
        val childHeightSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        var lineWidth = 0
        var lineHeight = 0
        var maxLineWidth = 0
        var totalHeight = paddingTop + paddingBottom
        var hasItem = false

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            child.measure(childWidthSpec, childHeightSpec)
            val cw = child.measuredWidth
            val ch = child.measuredHeight

            val neededWidth = if (lineWidth == 0) cw else lineWidth + horizontalSpacingPx + cw
            if (lineWidth > 0 && neededWidth > maxContentWidth) {
                maxLineWidth = max(maxLineWidth, lineWidth)
                totalHeight += lineHeight + verticalSpacingPx
                lineWidth = cw
                lineHeight = ch
            } else {
                lineWidth = neededWidth
                lineHeight = max(lineHeight, ch)
            }
            hasItem = true
        }

        if (hasItem) {
            maxLineWidth = max(maxLineWidth, lineWidth)
            totalHeight += lineHeight
        }

        val desiredWidth = maxLineWidth + paddingLeft + paddingRight
        val finalWidth = when (widthMode) {
            MeasureSpec.EXACTLY -> widthSize
            MeasureSpec.AT_MOST -> desiredWidth.coerceAtMost(widthSize)
            else -> desiredWidth
        }
        val finalHeight = resolveSize(totalHeight, heightMeasureSpec)
        setMeasuredDimension(finalWidth, finalHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxRight = (r - l - paddingRight).coerceAtLeast(paddingLeft)
        var x = paddingLeft
        var y = paddingTop
        var lineHeight = 0

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val cw = child.measuredWidth
            val ch = child.measuredHeight

            if (x > paddingLeft && x + cw > maxRight) {
                x = paddingLeft
                y += lineHeight + verticalSpacingPx
                lineHeight = 0
            }
            child.layout(x, y, x + cw, y + ch)
            x += cw + horizontalSpacingPx
            lineHeight = max(lineHeight, ch)
        }
    }
}
