package com.projectx.game.collision

import com.projectx.game.collision.CollisionGrid.Companion.SQ
import world.gregs.voidps.cache.Cache

/**
 * The placed locs with an option besides Examine inside a box, from the game cache: the candidates for the
 * obstacles an added navpath area needs, since a way in or out is always something to click.
 */
internal object NavpathLocs {
    /**
     * `minX minY maxX maxY [locId]`: one line per placed loc with options, `id x y plane shape rotation sizeX sizeY name
     * [ops]`; with [locId], every placement of that loc instead, including a shell that transforms into it.
     */
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size in 4..5) { "usage: minX minY maxX maxY [locId]" }
        val (minX, minY, maxX, maxY) = args.take(4).map(String::toInt)
        val wanted = args.getOrNull(4)?.toInt()
        NavpathTiles.openClientCache()
        for (sx in (minX shr 6)..(maxX shr 6)) for (sy in (minY shr 6)..(maxY shr 6)) {
            val square = CacheStaticWorld.square(sx, sy) ?: continue
            for ((i, loc) in square.locs.withIndex()) {
                if (loc.x !in minX..maxX || loc.y !in minY..maxY) continue
                val type = Cache.loc(square.ids[i]) ?: continue
                val ops = type.options?.filterNotNull()?.filter { it.isNotBlank() && it != "Examine" }.orEmpty()
                if (wanted != null) {
                    if (square.ids[i] != wanted && type.transforms?.contains(wanted) != true) continue
                } else if (ops.isEmpty()) continue
                println("${square.ids[i]} ${loc.x} ${loc.y} ${loc.plane} ${loc.shape} ${loc.rotation} ${loc.sizeX} ${loc.sizeY} ${type.name} $ops")
            }
        }
        check(SQ == 64)
    }
}
