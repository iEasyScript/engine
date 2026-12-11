package com.projectx.ui.highlight

import kotlin.math.PI
import kotlin.math.sin

private const val RGB_BITS = 0x00FFFFFF

/** [baseColor] with its alpha swapped for one that breathes between [minAlpha] and [maxAlpha] every [periodMs]. */
fun pulseAlpha(
    baseColor: Int,
    periodMs: Long = 900L,
    minAlpha: Int = 96,
    maxAlpha: Int = 255,
    nowMs: Long = System.currentTimeMillis(),
): Int {
    val cycle = (nowMs % periodMs).toDouble() / periodMs
    val swing = 0.5 + 0.5 * sin(cycle * 2.0 * PI)
    val alpha = (minAlpha + (maxAlpha - minAlpha) * swing).toInt().coerceIn(0, 255)
    return (baseColor and RGB_BITS) or (alpha shl 24)
}
