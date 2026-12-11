package com.projectx.ui.highlight

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PulseTest {
    private fun alphaOf(color: Int) = color ushr 24

    @Test
    fun `keeps the colour channels and replaces the alpha`() {
        val out = pulseAlpha(0x7F123456, nowMs = 0)
        assertEquals(0x123456, out and 0x00FFFFFF)
    }

    @Test
    fun `sweeps from its minimum to its maximum over one period`() {
        val samples = (0 until 900 step 15).map { alphaOf(pulseAlpha(0xFFFFFF, periodMs = 900, minAlpha = 40, maxAlpha = 200, nowMs = it.toLong())) }
        assertTrue(samples.all { it in 40..200 })
        assertTrue(samples.min() <= 42)
        assertTrue(samples.max() >= 198)
    }

    @Test
    fun `repeats every period`() {
        assertEquals(pulseAlpha(0xFF0000, nowMs = 123), pulseAlpha(0xFF0000, nowMs = 123 + 900))
    }
}
