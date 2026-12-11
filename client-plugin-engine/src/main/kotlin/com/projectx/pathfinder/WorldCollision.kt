package com.projectx.pathfinder

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.map.MapSquare
import com.projectx.game.nxt.entity.location.SceneObject
import com.projectx.script.api.inInstancedArea
import com.projectx.traversal.local.LiveMapHooks
import world.gregs.voidps.cache.type.data.LocType
import world.gregs.voidps.collision.ClipFlag
import world.gregs.voidps.collision.CollisionMap
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.type.Tile

/** The engine's walk-collision grid: built from the game cache and the live scene, since the client keeps none. */
object WorldCollision {
    private val map = CollisionMap()
    private val loadedSquares = HashSet<Int>()

    val allFlags: Array<IntArray?> = map.allFlags

    @Volatile
    var inDynamic: Boolean = false

    @Volatile
    var sceneBase: Tile? = null

    @JvmName("getSceneBase")
    fun getSceneBase(): Tile? = sceneBase

    /** Periodic upkeep from the game thread: follows the player in and out of instances and keeps nearby squares loaded. */
    @JvmStatic
    fun checkLoad() {
        try {
            followLocalPlayer()
        } catch (_: Throwable) {
        }
    }

    @JvmStatic
    fun checkLoadMapSquare(mapSquareId: Int) {
        synchronized(loadedSquares) {
            MapSquare.get(mapSquareId, load = true)
            loadedSquares += mapSquareId
        }
    }

    /** Runs [clip] for a square not loaded before; a loaded square may carry live changes a re-clip would undo. */
    fun loadMapSquareOnce(mapSquareId: Int, clip: () -> Unit): Boolean {
        synchronized(loadedSquares) {
            if (mapSquareId in loadedSquares) return false
            clip()
            loadedSquares += mapSquareId
            return true
        }
    }

    @JvmStatic
    fun clearZone(zoneCollisionHash: Int) {
        map.clearZone(zoneCollisionHash)
    }

    @JvmStatic
    fun removeFlag(tile: Tile, vararg flags: ClipFlag) {
        map.removeFlag(tile, *flags)
    }

    @JvmStatic
    fun addFlag(tile: Tile, vararg flags: ClipFlag) {
        map.addFlag(tile, *flags)
    }

    @JvmStatic
    fun setFlags(tile: Tile, vararg flags: ClipFlag) {
        map.setFlags(tile, *flags)
    }

    @JvmStatic
    fun addBlockedTile(tile: Tile) {
        map.addBlockedTile(tile)
    }

    @JvmStatic
    fun removeBlockedTile(tile: Tile) {
        map.removeBlockedTile(tile)
    }

    @JvmStatic
    fun addBlockWalkAndProj(tile: Tile) {
        map.addBlockWalkAndProj(tile)
    }

    @JvmStatic
    fun removeBlockWalkAndProj(tile: Tile) {
        map.removeBlockWalkAndProj(tile)
    }

    @JvmStatic
    fun addClipNPC(tile: Tile) {
        map.addClipNPC(tile)
    }

    @JvmStatic
    fun removeClipNPC(tile: Tile) {
        map.removeClipNPC(tile)
    }

    @JvmStatic
    fun addClipPlayer(tile: Tile) {
        map.addClipPlayer(tile)
    }

    @JvmStatic
    fun removeClipPlayer(tile: Tile) {
        map.removeClipPlayer(tile)
    }

    @JvmStatic
    fun addObject(tile: Tile, sizeX: Int, sizeY: Int, blocksProjectiles: Boolean, pathfinder: Boolean) {
        map.addObject(tile, sizeX, sizeY, blocksProjectiles, pathfinder)
    }

    @JvmStatic
    fun removeObject(tile: Tile, sizeX: Int, sizeY: Int, blocksProjectiles: Boolean, pathfinder: Boolean) {
        map.removeObject(tile, sizeX, sizeY, blocksProjectiles, pathfinder)
    }

    @JvmStatic
    fun addWall(tile: Tile, type: ObjectShape?, rotation: Int, blocksProjectiles: Boolean, pathfinder: Boolean) {
        map.addWall(tile, type, rotation, blocksProjectiles, pathfinder)
    }

    @JvmStatic
    fun removeWall(tile: Tile, type: ObjectShape?, rotation: Int, blocksProjectiles: Boolean, pathfinder: Boolean) {
        map.removeWall(tile, type, rotation, blocksProjectiles, pathfinder)
    }

    @JvmStatic
    fun getFlags(tile: Tile): Int = map.getFlags(tile)

    @JvmStatic
    fun getFlags(x: Int, y: Int, plane: Int): Int = map.getFlags(x, y, plane)

    @JvmStatic
    fun addFlag(tile: Tile, flag: Int) {
        map.addFlag(tile, flag)
    }

    @JvmStatic
    fun removeFlag(tile: Tile, flag: Int) {
        map.removeFlag(tile, flag)
    }

    @JvmStatic
    fun setFlags(tile: Tile, flag: Int) {
        map.setFlags(tile, flag)
    }

    @JvmStatic
    fun unclip(tile: Tile) {
        map.unclip(tile)
    }

    @JvmStatic
    fun clip(obj: SceneObject) {
        if (obj.id == -1) return
        place(PlacedLoc(obj.tile, obj.shape, obj.rotation.toInt(), obj.defs))
    }

    @JvmStatic
    fun unclip(obj: SceneObject) {
        if (obj.id == -1) return
        unplace(PlacedLoc(obj.tile, obj.shape, obj.rotation.toInt(), obj.defs))
    }

    internal fun place(loc: PlacedLoc) {
        map.applyObject(loc.tile, loc.shape, loc.rotation, loc.type)
    }

    internal fun unplace(loc: PlacedLoc) {
        map.removeObjectClip(loc.tile, loc.shape, loc.rotation, loc.type)
    }

    private fun followLocalPlayer() {
        val client = Bootstrap.client
        val self = client.loggedInPlayer.self
        LiveMapHooks.feed(client.ptr.address(), self.ptr.address())
        val tile = self.tile
        val inInstance = inInstancedArea
        if (inInstance && !inDynamic) enterInstance(tile)
        if (!inInstance && inDynamic) leaveInstance()
        when {
            inInstance -> DynamicMapSquareCollision.loadInstanceCollision()
            tile.x > 0 -> loadSquaresAround(tile)
        }
    }

    private fun enterInstance(tile: Tile) {
        sceneBase = Tile(tile.mapSquareX * MAP_SQUARE_TILES, tile.mapSquareY * MAP_SQUARE_TILES, 0)
        inDynamic = true
    }

    private fun leaveInstance() {
        sceneBase = null
        inDynamic = false
        DynamicMapSquareCollision.clear()
    }

    private fun loadSquaresAround(tile: Tile) {
        for (squareX in tile.mapSquareX - LOAD_RADIUS..tile.mapSquareX + LOAD_RADIUS) {
            for (squareY in tile.mapSquareY - LOAD_RADIUS..tile.mapSquareY + LOAD_RADIUS) {
                checkLoadMapSquare((squareX shl 8) + squareY)
            }
        }
    }

    private const val MAP_SQUARE_TILES = 64
    private const val LOAD_RADIUS = 4
}

/** A loc as collision sees it: its south-west tile, shape, rotation and type. */
internal class PlacedLoc(val tile: Tile, val shape: ObjectShape, val rotation: Int, val type: LocType) {
    private val width: Int get() = if (rotation and 1 == 0) type.sizeX else type.sizeY
    private val height: Int get() = if (rotation and 1 == 0) type.sizeY else type.sizeX

    /** Whether any tile this loc can write to, walls' far sides included, lies in one of [zones]. */
    fun touchesAny(zones: Set<Int>): Boolean {
        for (zoneX in firstZoneX()..lastZoneX()) {
            for (zoneY in firstZoneY()..lastZoneY()) {
                if (zoneKey(zoneX, zoneY, tile.plane) in zones) return true
            }
        }
        return false
    }

    fun forEachTouchedZone(action: (Int) -> Unit) {
        for (zoneX in firstZoneX()..lastZoneX()) {
            for (zoneY in firstZoneY()..lastZoneY()) action(zoneKey(zoneX, zoneY, tile.plane))
        }
    }

    private fun firstZoneX(): Int = (tile.x - 1) shr 3
    private fun lastZoneX(): Int = (tile.x + width) shr 3
    private fun firstZoneY(): Int = (tile.y - 1) shr 3
    private fun lastZoneY(): Int = (tile.y + height) shr 3
}

internal fun zoneKey(zoneX: Int, zoneY: Int, plane: Int): Int = (zoneX shl 11) or zoneY or (plane shl 22)

internal fun zoneXOf(key: Int): Int = (key ushr 11) and 0x7FF

internal fun zoneYOf(key: Int): Int = key and 0x7FF

internal fun planeOf(key: Int): Int = (key ushr 22) and 3
