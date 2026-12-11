package com.projectx.game.map

import com.projectx.pathfinder.RebuildRegionMap
import com.projectx.pathfinder.WorldCollision
import world.gregs.voidps.cache.Cache
import java.util.concurrent.ConcurrentHashMap

/** A tile's cache render-flag byte (decode with `RenderFlag`), read the same way in the overworld and in instances. */
object SceneRenderFlags {
    private const val ZONE_MASK = 7
    private const val SQUARE_MASK = 63
    private const val ZONE_SIZE = 8
    private val MISSING: Array<Array<IntArray>> = emptyArray()

    private val surfaceFlags = ConcurrentHashMap<Int, Array<Array<IntArray>>>()

    fun renderFlags(x: Int, y: Int, plane: Int): Int =
        if (WorldCollision.inDynamic) instanceFlags(x, y, plane, RebuildRegionMap::entryOf, ::flagsOf) else overworldFlags(x, y, plane, ::flagsOf)

    internal fun overworldFlags(x: Int, y: Int, plane: Int, squareFlags: (Int) -> Array<Array<IntArray>>?): Int =
        flagAt(squareFlags((x shr 6 shl 8) or (y shr 6)), plane, x and SQUARE_MASK, y and SQUARE_MASK)

    /** An instance zone is a copy of a source zone, possibly rotated; undo the rotation to find the source tile. */
    internal fun instanceFlags(
        x: Int,
        y: Int,
        plane: Int,
        entryOf: (Int, Int, Int) -> RebuildRegionMap.ZoneEntry?,
        squareFlags: (Int) -> Array<Array<IntArray>>?,
    ): Int {
        val source = entryOf(x shr 3, y shr 3, plane) as? RebuildRegionMap.Source ?: return 0
        val (sx, sy) = sourceOffset(source.rotation, x and ZONE_MASK, y and ZONE_MASK)
        val squareId = (source.sourceMapSquareX shl 8) or source.sourceMapSquareY
        return flagAt(squareFlags(squareId), source.level, source.sourceLocalZoneX * ZONE_SIZE + sx, source.sourceLocalZoneY * ZONE_SIZE + sy)
    }

    internal fun sourceOffset(rotation: Int, vx: Int, vy: Int): Pair<Int, Int> = when (rotation and 3) {
        1 -> ZONE_MASK - vy to vx
        2 -> ZONE_MASK - vx to ZONE_MASK - vy
        3 -> vy to ZONE_MASK - vx
        else -> vx to vy
    }

    private fun flagAt(flags: Array<Array<IntArray>>?, plane: Int, localX: Int, localY: Int): Int =
        flags?.getOrNull(plane)?.getOrNull(localX)?.getOrNull(localY) ?: 0

    private fun flagsOf(squareId: Int): Array<Array<IntArray>>? =
        surfaceFlags.computeIfAbsent(squareId) { Cache.mapSquare(it)?.surface?.flags ?: MISSING }.takeIf { it !== MISSING }
}
