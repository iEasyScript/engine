package com.projectx.game.math

import com.projectx.game.nxt.entity.Entity

data class Clickbox(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
    val width: Float get() = x2 - x1
    val height: Float get() = y2 - y1
}

/** The tight screen rectangle around the projected corners of the entity's world bounds. */
val Entity.clickbox: Clickbox?
    get() {
        val node = graphNode ?: return null
        if (!node.hasBounds) return null
        return boundingClickbox(node.boundsMin, node.boundsMax, WorldToScreen::worldToScreen)
    }

internal fun boundingClickbox(min: Vector3f, max: Vector3f, project: (Vector3f) -> Vector2f?): Clickbox? {
    val corners = listOf(min.x, max.x).flatMap { x ->
        listOf(min.y, max.y).flatMap { y -> listOf(min.z, max.z).map { z -> Vector3f(x, y, z) } }
    }
    val points = corners.mapNotNull(project)
    if (points.isEmpty()) return null
    val box = Clickbox(points.minOf { it.x }, points.minOf { it.y }, points.maxOf { it.x }, points.maxOf { it.y })
    return box.takeIf { it.width >= 1f && it.height >= 1f }
}
