package com.projectx.pathfinder

import world.gregs.voidps.collision.CollisionFlag
import world.gregs.voidps.collision.CollisionStrategies
import world.gregs.voidps.collision.CollisionStrategy

/** The game's one-step rule for a square mover, read from a zone-indexed flag store such as [WorldCollision.allFlags]. */
class StepValidator(private val flags: Array<IntArray?>) {

    fun canTravel(
        level: Int,
        x: Int,
        y: Int,
        offsetX: Int,
        offsetY: Int,
        size: Int = 1,
        extraFlag: Int,
        collision: CollisionStrategy = CollisionStrategies.NORMAL,
    ): Boolean {
        val horizontal = Edge.horizontal(offsetX)
        val vertical = Edge.vertical(offsetY)
        return when {
            horizontal != null && vertical != null ->
                if (size == 1) stepDiagonally(level, x, y, offsetX, offsetY, horizontal, vertical, extraFlag, collision)
                else crossCorner(level, x, y, offsetX, offsetY, size, horizontal, vertical, extraFlag, collision)
            horizontal != null && offsetY == 0 -> crossColumn(level, columnBeyond(x, offsetX, size), y, size, horizontal, extraFlag, collision)
            vertical != null && offsetX == 0 -> crossRow(level, x, rowBeyond(y, offsetY, size), size, vertical, extraFlag, collision)
            else -> throw IllegalStateException("Invalid step offset ($offsetX, $offsetY)")
        }
    }

    private fun crossColumn(level: Int, column: Int, y: Int, size: Int, edge: Edge, extraFlag: Int, collision: CollisionStrategy): Boolean {
        if (size == 1) return open(level, column, y, edge.single, extraFlag, collision)
        return open(level, column, y, edge.lowEnd, extraFlag, collision) &&
            open(level, column, y + size - 1, edge.highEnd, extraFlag, collision) &&
            columnOpen(level, column, y + 1, size - 2, edge.interior, extraFlag, collision)
    }

    private fun crossRow(level: Int, x: Int, row: Int, size: Int, edge: Edge, extraFlag: Int, collision: CollisionStrategy): Boolean {
        if (size == 1) return open(level, x, row, edge.single, extraFlag, collision)
        return open(level, x, row, edge.lowEnd, extraFlag, collision) &&
            open(level, x + size - 1, row, edge.highEnd, extraFlag, collision) &&
            rowOpen(level, x + 1, row, size - 2, edge.interior, extraFlag, collision)
    }

    private fun stepDiagonally(
        level: Int, x: Int, y: Int, dx: Int, dy: Int, horizontal: Edge, vertical: Edge, extraFlag: Int, collision: CollisionStrategy,
    ): Boolean =
        open(level, x + dx, y + dy, cornerMask(dx, vertical), extraFlag, collision) &&
            open(level, x + dx, y, horizontal.single, extraFlag, collision) &&
            open(level, x, y + dy, vertical.single, extraFlag, collision)

    private fun crossCorner(
        level: Int, x: Int, y: Int, dx: Int, dy: Int, size: Int, horizontal: Edge, vertical: Edge, extraFlag: Int, collision: CollisionStrategy,
    ): Boolean {
        val column = columnBeyond(x, dx, size)
        val row = rowBeyond(y, dy, size)
        return open(level, column, row, cornerMask(dx, vertical), extraFlag, collision) &&
            columnOpen(level, column, if (dy < 0) y else y + 1, size - 1, horizontal.interior, extraFlag, collision) &&
            rowOpen(level, if (dx < 0) x else x + 1, row, size - 1, vertical.interior, extraFlag, collision)
    }

    private fun cornerMask(dx: Int, vertical: Edge): Int = if (dx < 0) vertical.lowEnd else vertical.highEnd

    private fun columnBeyond(x: Int, dx: Int, size: Int): Int = if (dx < 0) x - 1 else x + size

    private fun rowBeyond(y: Int, dy: Int, size: Int): Int = if (dy < 0) y - 1 else y + size

    private fun columnOpen(level: Int, column: Int, fromY: Int, count: Int, mask: Int, extraFlag: Int, collision: CollisionStrategy): Boolean {
        for (i in 0 until count) if (!open(level, column, fromY + i, mask, extraFlag, collision)) return false
        return true
    }

    private fun rowOpen(level: Int, fromX: Int, row: Int, count: Int, mask: Int, extraFlag: Int, collision: CollisionStrategy): Boolean {
        for (i in 0 until count) if (!open(level, fromX + i, row, mask, extraFlag, collision)) return false
        return true
    }

    private fun open(level: Int, x: Int, y: Int, mask: Int, extraFlag: Int, collision: CollisionStrategy): Boolean =
        collision.canMove(tileFlags(x, y, level), mask or extraFlag)

    private fun tileFlags(x: Int, y: Int, level: Int): Int {
        val zone = flags[getZoneIndex(x, y, level)] ?: return UNLOADED
        return zone[getIndexInZone(x, y)]
    }

    /**
     * The masks for stepping across one side of the mover: [single] for a size-1 mover, otherwise [lowEnd] and
     * [highEnd] for the two end tiles of the line beyond that side (south or west end first) and [interior] for the rest.
     */
    private enum class Edge(val single: Int, val lowEnd: Int, val highEnd: Int, val interior: Int) {
        WEST(CollisionFlag.BLOCK_WEST, CollisionFlag.BLOCK_SOUTH_WEST, CollisionFlag.BLOCK_NORTH_WEST, CollisionFlag.BLOCK_NORTH_AND_SOUTH_EAST),
        EAST(CollisionFlag.BLOCK_EAST, CollisionFlag.BLOCK_SOUTH_EAST, CollisionFlag.BLOCK_NORTH_EAST, CollisionFlag.BLOCK_NORTH_AND_SOUTH_WEST),
        SOUTH(CollisionFlag.BLOCK_SOUTH, CollisionFlag.BLOCK_SOUTH_WEST, CollisionFlag.BLOCK_SOUTH_EAST, CollisionFlag.BLOCK_NORTH_EAST_AND_WEST),
        NORTH(CollisionFlag.BLOCK_NORTH, CollisionFlag.BLOCK_NORTH_WEST, CollisionFlag.BLOCK_NORTH_EAST, CollisionFlag.BLOCK_SOUTH_EAST_AND_WEST);

        companion object {
            fun horizontal(dx: Int): Edge? = when (dx) {
                -1 -> WEST
                1 -> EAST
                else -> null
            }

            fun vertical(dy: Int): Edge? = when (dy) {
                -1 -> SOUTH
                1 -> NORTH
                else -> null
            }
        }
    }

    private companion object {
        const val UNLOADED = -1
    }
}
