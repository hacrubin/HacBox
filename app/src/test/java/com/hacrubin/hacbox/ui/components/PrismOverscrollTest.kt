package com.hacrubin.hacbox.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PrismOverscrollTest {

    @Test
    fun calcRealOverScrollDist_matchesRubberBandFormula() {
        val viewport = 2000f
        // At zero offset, damping factor is exactly 0.4 (2 / 5)
        assertEquals(40f, PrismOverscrollPhysics.calcRealOverScrollDist(100f, 0f, viewport), 0.001f)
        assertEquals(-40f, PrismOverscrollPhysics.calcRealOverScrollDist(-100f, 0f, viewport), 0.001f)

        // At 50% viewport offset, resistance doubles (factor = 0.2)
        assertEquals(20f, PrismOverscrollPhysics.calcRealOverScrollDist(100f, 1000f, viewport), 0.001f)

        // At full viewport offset, incremental pull saturates cleanly at 0
        assertEquals(0f, PrismOverscrollPhysics.calcRealOverScrollDist(100f, 2000f, viewport), 0.001f)
    }

    @Test
    fun applyDragDelta_retractsOneToOneAndHandsOffExcessAtZero() {
        val viewport = 2000f

        // Pulling further positive while positive applies damping and consumes full delta
        val (furtherOffset, furtherConsumed) = PrismOverscrollPhysics.applyDragDelta(100f, 50f, viewport)
        assertTrue(furtherOffset > 100f && furtherOffset < 120f)
        assertEquals(50f, furtherConsumed, 0.001f)

        // Pulling back partially tracks 1:1
        val (retractOffset, retractConsumed) = PrismOverscrollPhysics.applyDragDelta(100f, -40f, viewport)
        assertEquals(60f, retractOffset, 0.001f)
        assertEquals(-40f, retractConsumed, 0.001f)

        // Pulling back past zero clamps to 0 and only consumes the exact amount needed
        val (zeroOffset, zeroConsumed) = PrismOverscrollPhysics.applyDragDelta(100f, -160f, viewport)
        assertEquals(0f, zeroOffset, 0.001f)
        assertEquals(-100f, zeroConsumed, 0.001f)
    }

    @Test
    fun calcOverFlingBounceVelocity_isBoundedAndPreservesDirection() {
        val viewport = 2400f

        // Below threshold returns zero
        assertEquals(0f, PrismOverscrollPhysics.calcOverFlingBounceVelocity(120f, viewport), 0.001f)

        val moderate = PrismOverscrollPhysics.calcOverFlingBounceVelocity(3500f, viewport)
        val extreme = PrismOverscrollPhysics.calcOverFlingBounceVelocity(50000f, viewport)
        val negative = PrismOverscrollPhysics.calcOverFlingBounceVelocity(-3500f, viewport)

        assertTrue(moderate > 0f)
        assertTrue(extreme > moderate)
        assertEquals(-moderate, negative, 0.001f)
        // Peak displacement is bounded <= viewport * MaxOverFlingPeakRatio
        val maxVel = viewport * PrismOverscrollPhysics.MaxOverFlingPeakRatio *
            kotlin.math.E.toFloat() * kotlin.math.sqrt(PrismOverscrollPhysics.SpringBackStiffness.toDouble()).toFloat()
        assertTrue(abs(extreme) <= maxVel + 1f)
    }
}
