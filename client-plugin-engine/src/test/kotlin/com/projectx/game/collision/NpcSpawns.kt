package com.projectx.game.collision

import world.gregs.voidps.cache.Cache

/** Where the game cache's map squares spawn npcs, for placing an npc a script walks to without guessing its tile. */
internal object NpcSpawns {
    private const val SQUARES_X = 100
    private const val SQUARES_Y = 200

    /** `npcId...`: one line per spawn of each id, `id name x y plane`. */
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isNotEmpty()) { "usage: npcId..." }
        val wanted = args.map(String::toInt).toSet()
        NavpathTiles.openClientCache()
        for (sx in 0 until SQUARES_X) for (sy in 0 until SQUARES_Y) {
            val square = runCatching { Cache.mapSquare((sx shl 8) + sy) }.getOrNull() ?: continue
            for (spawn in square.npcSpawns) {
                if (spawn.id !in wanted) continue
                println("${spawn.id} ${Cache.npc(spawn.id)?.name} ${sx * 64 + spawn.localX} ${sy * 64 + spawn.localY} ${spawn.level}")
            }
        }
    }
}
