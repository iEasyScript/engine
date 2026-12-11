package com.projectx.game.map

import com.projectx.game.scene.CachedSceneObject
import com.projectx.pathfinder.WorldCollision
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.cache.type.data.MapSquareNpcSpawn
import world.gregs.voidps.cache.type.data.MapSquareType
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.map.RenderFlag
import world.gregs.voidps.type.Tile
import java.lang.foreign.MemorySegment

/** One overworld map square loaded from the cache into the pathfinder's collision: blocked floor and locs. */
class MapSquare(val mapSquareId: Int, load: Boolean = true) {
    var objects: Array<Array<Array<Array<CachedSceneObject?>>>>? = null
    var objectList: MutableList<CachedSceneObject>? = null
    var npcSpawns: List<MapSquareNpcSpawn>? = null

    private var loadResult: Boolean? = null

    private val baseX get() = (mapSquareId shr 8) * SIZE
    private val baseY get() = (mapSquareId and 0xFF) * SIZE

    init {
        if (load) load()
    }

    /** Loads once; later calls return the first result rather than clipping the square a second time. */
    fun load(): Boolean = loadResult ?: loadFrom(Cache.mapSquare(mapSquareId))

    fun spawnObject(obj: CachedSceneObject, plane: Int, localX: Int, localY: Int) {
        place(obj, plane, localX, localY)
        WorldCollision.clip(obj)
    }

    internal fun loadFrom(
        square: MapSquareType?,
        blockFloor: (Tile) -> Unit = WorldCollision::addBlockedTile,
        clip: (CachedSceneObject) -> Unit = WorldCollision::clip,
    ): Boolean {
        val result = square != null && try {
            blockClippedFloor(square, blockFloor)
            spawnLocs(square, clip)
            npcSpawns = square.npcSpawns
            true
        } catch (e: Exception) {
            println("[MapSquare] $mapSquareId failed to load: $e")
            false
        }
        loadResult = result
        return result
    }

    private fun blockClippedFloor(square: MapSquareType, blockFloor: (Tile) -> Unit) {
        val flags = square.surface.flags
        for (plane in 0 until PLANES) for (x in 0 until SIZE) for (y in 0 until SIZE) {
            if (!RenderFlag.flagged(flags[plane][x][y], RenderFlag.CLIPPED)) continue
            val target = collisionPlane(square, plane, x, y)
            if (target >= 0) blockFloor(Tile(baseX + x, baseY + y, target))
        }
    }

    private fun spawnLocs(square: MapSquareType, clip: (CachedSceneObject) -> Unit) {
        for (loc in square.objects) {
            val plane = collisionPlane(square, loc.plane, loc.localX, loc.localY)
            if (plane < 0) continue
            val tile = Tile(baseX + loc.localX, baseY + loc.localY, plane)
            val obj = CachedSceneObject(MemorySegment.NULL, loc.id, loc.id, tile, ObjectShape.forId(loc.shape), loc.rotation.toByte())
            place(obj, plane, loc.localX, loc.localY)
            clip(obj)
        }
    }

    /** Under a bridge the level-1 tile lowers what stands on it to the level below. */
    private fun collisionPlane(square: MapSquareType, plane: Int, x: Int, y: Int): Int {
        val bridge = RenderFlag.flagged(square.surface.flags[BRIDGE_LEVEL][x][y], RenderFlag.LOWER_OBJECTS_TO_OVERRIDE_CLIPPING)
        return if (bridge) plane - 1 else plane
    }

    private fun place(obj: CachedSceneObject, plane: Int, localX: Int, localY: Int) {
        val grid = objects ?: Array(PLANES) { Array(SIZE) { Array(SIZE) { arrayOfNulls<CachedSceneObject>(SLOTS) } } }.also { objects = it }
        val list = objectList ?: mutableListOf<CachedSceneObject>().also { objectList = it }
        list += obj
        grid[plane][localX][localY][obj.shape.slot] = obj
    }

    companion object {
        private const val SIZE = 64
        private const val PLANES = 4
        private const val SLOTS = 4
        private const val BRIDGE_LEVEL = 1

        private val squares = HashMap<Int, MapSquare>()

        /** Not thread-safe: its one caller, the collision loader, holds a lock. */
        fun get(mapSquareId: Int, load: Boolean = true): MapSquare {
            val square = squares.getOrPut(mapSquareId) { MapSquare(mapSquareId, load) }
            if (load) square.load()
            return square
        }
    }
}
