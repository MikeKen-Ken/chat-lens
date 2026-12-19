package com.chatlens.core.overlay

enum class BubbleEdge {
    LEFT,
    RIGHT,
    ;

    val isRight: Boolean
        get() = this == RIGHT

    companion object {
        fun fromSnapRight(snapRight: Boolean): BubbleEdge = if (snapRight) RIGHT else LEFT
    }
}

enum class BubbleDockMode {
    EXPANDED,
    DOCKED,
}

enum class BubbleTapOutcome {
    EXPAND,
    TRIGGER_ACTION,
}

data class BubbleDockMetrics(
    val screenWidth: Int,
    val screenHeight: Int,
    val safeTop: Int,
    val safeBottom: Int,
    val expandedWidth: Int,
    val expandedHeight: Int,
    val dockedWidth: Int,
    val dockedHeight: Int,
    val expandedEdgeMargin: Int,
    val verticalMargin: Int,
)

data class BubblePosition(
    val x: Int,
    val y: Int,
)

data class BubbleSnapResult(
    val edge: BubbleEdge,
    val position: BubblePosition,
    val yFraction: Float,
)

object FloatingBubbleDockModel {
    const val DEFAULT_IDLE_DOCK_DELAY_MS: Long = 2_500L
    const val MIN_Y_FRACTION: Float = 0.05f
    const val MAX_Y_FRACTION: Float = 0.85f
    private const val FALLBACK_Y_FRACTION: Float = 0.28f

    fun minY(metrics: BubbleDockMetrics): Int = metrics.safeTop + metrics.verticalMargin

    fun maxY(viewHeight: Int, metrics: BubbleDockMetrics): Int =
        (metrics.screenHeight - metrics.safeBottom - viewHeight - metrics.verticalMargin)
            .coerceAtLeast(minY(metrics))

    fun clampY(rawY: Int, viewHeight: Int, metrics: BubbleDockMetrics): Int {
        val lower = minY(metrics)
        val upper = maxY(viewHeight, metrics)
        return rawY.coerceIn(lower, upper)
    }

    fun xFor(edge: BubbleEdge, mode: BubbleDockMode, metrics: BubbleDockMetrics): Int =
        when (mode) {
            BubbleDockMode.EXPANDED -> if (edge.isRight) {
                (metrics.screenWidth - metrics.expandedWidth - metrics.expandedEdgeMargin)
                    .coerceAtLeast(metrics.expandedEdgeMargin)
            } else {
                metrics.expandedEdgeMargin
            }

            BubbleDockMode.DOCKED -> if (edge.isRight) {
                (metrics.screenWidth - metrics.dockedWidth).coerceAtLeast(0)
            } else {
                0
            }
        }

    fun positionForFraction(
        edge: BubbleEdge,
        mode: BubbleDockMode,
        yFraction: Float,
        metrics: BubbleDockMetrics,
    ): BubblePosition {
        val targetHeight = heightFor(mode, metrics)
        val lower = minY(metrics)
        val upper = maxY(targetHeight, metrics)
        val clampedFraction = yFraction.coerceIn(MIN_Y_FRACTION, MAX_Y_FRACTION)
        val y = (lower + (upper - lower) * clampedFraction).toInt().coerceIn(lower, upper)
        return BubblePosition(
            x = xFor(edge, mode, metrics),
            y = y,
        )
    }

    fun transitionPosition(
        currentY: Int,
        fromHeight: Int,
        targetEdge: BubbleEdge,
        targetMode: BubbleDockMode,
        metrics: BubbleDockMetrics,
    ): BubblePosition {
        val targetHeight = heightFor(targetMode, metrics)
        val centerY = currentY + fromHeight / 2
        val targetRawY = centerY - targetHeight / 2
        return BubblePosition(
            x = xFor(targetEdge, targetMode, metrics),
            y = clampY(targetRawY, targetHeight, metrics),
        )
    }

    fun resolveDragStartFromDocked(
        fingerRawX: Float,
        fingerRawY: Float,
        metrics: BubbleDockMetrics,
    ): BubblePosition {
        val maxX = (metrics.screenWidth - metrics.expandedWidth).coerceAtLeast(0)
        val x = (fingerRawX - metrics.expandedWidth / 2f).toInt().coerceIn(0, maxX)
        val y = clampY(
            rawY = (fingerRawY - metrics.expandedHeight / 2f).toInt(),
            viewHeight = metrics.expandedHeight,
            metrics = metrics,
        )
        return BubblePosition(x = x, y = y)
    }

    fun resolveSnapAfterDrag(
        currentX: Int,
        currentY: Int,
        viewWidth: Int,
        viewHeight: Int,
        metrics: BubbleDockMetrics,
    ): BubbleSnapResult {
        val centerX = currentX + viewWidth / 2
        val edge = if (centerX >= metrics.screenWidth / 2) BubbleEdge.RIGHT else BubbleEdge.LEFT
        val position = transitionPosition(
            currentY = currentY,
            fromHeight = viewHeight,
            targetEdge = edge,
            targetMode = BubbleDockMode.EXPANDED,
            metrics = metrics,
        )
        val lower = minY(metrics)
        val upper = maxY(metrics.expandedHeight, metrics)
        val yFraction = if (upper > lower) {
            ((position.y - lower).toFloat() / (upper - lower).toFloat())
                .coerceIn(MIN_Y_FRACTION, MAX_Y_FRACTION)
        } else {
            FALLBACK_Y_FRACTION
        }
        return BubbleSnapResult(
            edge = edge,
            position = position,
            yFraction = yFraction,
        )
    }

    fun onTap(currentMode: BubbleDockMode): BubbleTapOutcome =
        when (currentMode) {
            BubbleDockMode.DOCKED -> BubbleTapOutcome.EXPAND
            BubbleDockMode.EXPANDED -> BubbleTapOutcome.TRIGGER_ACTION
        }

    private fun heightFor(mode: BubbleDockMode, metrics: BubbleDockMetrics): Int =
        when (mode) {
            BubbleDockMode.EXPANDED -> metrics.expandedHeight
            BubbleDockMode.DOCKED -> metrics.dockedHeight
        }
}
