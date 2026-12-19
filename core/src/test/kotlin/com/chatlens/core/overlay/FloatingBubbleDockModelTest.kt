package com.chatlens.core.overlay

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FloatingBubbleDockModelTest {

    private val metrics = BubbleDockMetrics(
        screenWidth = 1080,
        screenHeight = 2400,
        safeTop = 90,
        safeBottom = 60,
        expandedWidth = 180,
        expandedHeight = 120,
        dockedWidth = 66,
        dockedHeight = 150,
        expandedEdgeMargin = 30,
        verticalMargin = 20,
    )

    @Test
    fun `edge conversion matches snapRight flag`() {
        assertEquals(BubbleEdge.RIGHT, BubbleEdge.fromSnapRight(true))
        assertEquals(BubbleEdge.LEFT, BubbleEdge.fromSnapRight(false))
        assertTrue(BubbleEdge.RIGHT.isRight)
        assertFalse(BubbleEdge.LEFT.isRight)
    }

    @Test
    fun `xFor computes expanded margin and flush docked coordinates`() {
        assertEquals(30, FloatingBubbleDockModel.xFor(BubbleEdge.LEFT, BubbleDockMode.EXPANDED, metrics))
        assertEquals(870, FloatingBubbleDockModel.xFor(BubbleEdge.RIGHT, BubbleDockMode.EXPANDED, metrics))
        assertEquals(0, FloatingBubbleDockModel.xFor(BubbleEdge.LEFT, BubbleDockMode.DOCKED, metrics))
        assertEquals(1014, FloatingBubbleDockModel.xFor(BubbleEdge.RIGHT, BubbleDockMode.DOCKED, metrics))
    }

    @Test
    fun `transitionPosition preserves vertical center and clamps to safe area`() {
        val dockedPos = FloatingBubbleDockModel.transitionPosition(
            currentY = 1000,
            fromHeight = metrics.expandedHeight,
            targetEdge = BubbleEdge.RIGHT,
            targetMode = BubbleDockMode.DOCKED,
            metrics = metrics,
        )
        assertEquals(1014, dockedPos.x)
        // centerY = 1000 + 60 = 1060 -> docked y = 1060 - 75 = 985
        assertEquals(985, dockedPos.y)

        val expandedBack = FloatingBubbleDockModel.transitionPosition(
            currentY = dockedPos.y,
            fromHeight = metrics.dockedHeight,
            targetEdge = BubbleEdge.RIGHT,
            targetMode = BubbleDockMode.EXPANDED,
            metrics = metrics,
        )
        assertEquals(870, expandedBack.x)
        assertEquals(1000, expandedBack.y)

        // Near top safe area clamps to minY = 90 + 20 = 110.
        val clampedTop = FloatingBubbleDockModel.transitionPosition(
            currentY = 80,
            fromHeight = metrics.expandedHeight,
            targetEdge = BubbleEdge.LEFT,
            targetMode = BubbleDockMode.DOCKED,
            metrics = metrics,
        )
        assertEquals(0, clampedTop.x)
        assertEquals(110, clampedTop.y)

        // Near bottom safe area clamps to maxY = 2400 - 60 - 150 - 20 = 2170.
        val clampedBottom = FloatingBubbleDockModel.transitionPosition(
            currentY = 2350,
            fromHeight = metrics.expandedHeight,
            targetEdge = BubbleEdge.LEFT,
            targetMode = BubbleDockMode.DOCKED,
            metrics = metrics,
        )
        assertEquals(0, clampedBottom.x)
        assertEquals(2170, clampedBottom.y)
    }

    @Test
    fun `resolveSnapAfterDrag picks nearest edge and computes clamped yFraction`() {
        val leftSnap = FloatingBubbleDockModel.resolveSnapAfterDrag(
            currentX = 200,
            currentY = 500,
            viewWidth = metrics.expandedWidth,
            viewHeight = metrics.expandedHeight,
            metrics = metrics,
        )
        assertEquals(BubbleEdge.LEFT, leftSnap.edge)
        assertEquals(30, leftSnap.position.x)
        assertEquals(500, leftSnap.position.y)
        val expectedLeftFraction = (500 - 110).toFloat() / (2200 - 110).toFloat()
        assertEquals(expectedLeftFraction, leftSnap.yFraction, 0.0001f)

        val rightSnap = FloatingBubbleDockModel.resolveSnapAfterDrag(
            currentX = 500, // centerX = 590 >= 540
            currentY = 3000,
            viewWidth = metrics.expandedWidth,
            viewHeight = metrics.expandedHeight,
            metrics = metrics,
        )
        assertEquals(BubbleEdge.RIGHT, rightSnap.edge)
        assertEquals(870, rightSnap.position.x)
        assertEquals(2200, rightSnap.position.y)
        assertEquals(FloatingBubbleDockModel.MAX_Y_FRACTION, rightSnap.yFraction, 0.0001f)
    }

    @Test
    fun `resolveSnapAfterDrag handles degenerate screen height without divide by zero`() {
        val tinyMetrics = metrics.copy(screenHeight = 200, safeTop = 100, safeBottom = 100)
        val snap = FloatingBubbleDockModel.resolveSnapAfterDrag(
            currentX = 10,
            currentY = 50,
            viewWidth = tinyMetrics.expandedWidth,
            viewHeight = tinyMetrics.expandedHeight,
            metrics = tinyMetrics,
        )
        assertEquals(BubbleEdge.LEFT, snap.edge)
        assertEquals(120, snap.position.y)
        assertEquals(0.28f, snap.yFraction, 0.0001f)
    }

    @Test
    fun `resolveDragStartFromDocked centers expanded bubble on finger within bounds`() {
        val leftDrag = FloatingBubbleDockModel.resolveDragStartFromDocked(
            fingerRawX = 10f,
            fingerRawY = 1200f,
            metrics = metrics,
        )
        assertEquals(0, leftDrag.x)
        assertEquals(1140, leftDrag.y)

        val rightDrag = FloatingBubbleDockModel.resolveDragStartFromDocked(
            fingerRawX = 1075f,
            fingerRawY = 50f,
            metrics = metrics,
        )
        assertEquals(900, rightDrag.x)
        assertEquals(110, rightDrag.y)

        val midDrag = FloatingBubbleDockModel.resolveDragStartFromDocked(
            fingerRawX = 500f,
            fingerRawY = 1000f,
            metrics = metrics,
        )
        assertEquals(410, midDrag.x)
        assertEquals(940, midDrag.y)
    }

    @Test
    fun `onTap expands when docked and triggers action when expanded`() {
        assertEquals(BubbleTapOutcome.EXPAND, FloatingBubbleDockModel.onTap(BubbleDockMode.DOCKED))
        assertEquals(BubbleTapOutcome.TRIGGER_ACTION, FloatingBubbleDockModel.onTap(BubbleDockMode.EXPANDED))
    }

    @Test
    fun `positionForFraction clamps input fraction to safe bounds`() {
        val topPos = FloatingBubbleDockModel.positionForFraction(
            edge = BubbleEdge.LEFT,
            mode = BubbleDockMode.EXPANDED,
            yFraction = -1f,
            metrics = metrics,
        )
        val expectedTopY = (110 + (2200 - 110) * FloatingBubbleDockModel.MIN_Y_FRACTION).toInt()
        assertEquals(30, topPos.x)
        assertEquals(expectedTopY, topPos.y)

        val bottomPos = FloatingBubbleDockModel.positionForFraction(
            edge = BubbleEdge.RIGHT,
            mode = BubbleDockMode.DOCKED,
            yFraction = 2f,
            metrics = metrics,
        )
        val expectedBottomY = (110 + (2170 - 110) * FloatingBubbleDockModel.MAX_Y_FRACTION).toInt()
        assertEquals(1014, bottomPos.x)
        assertEquals(expectedBottomY, bottomPos.y)
    }
}
