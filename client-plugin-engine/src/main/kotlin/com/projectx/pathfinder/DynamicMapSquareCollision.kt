package com.projectx.pathfinder

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.nxt.OWorld
import com.projectx.game.nxt.entity.location.SceneObject
import com.projectx.pathfinder.RebuildRegionMap.Source
import com.projectx.pathfinder.RebuildRegionMap.Void
import com.projectx.pathfinder.RebuildRegionMap.ZoneEntry
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.cache.type.data.LocType
import world.gregs.voidps.cache.type.data.MapSquareObject
import world.gregs.voidps.cache.type.data.MapSquareType
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.map.RenderFlag
import world.gregs.voidps.type.Tile
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * Instance collision: every zone of the build area rebuilt from its source-cache template (floor and locs, turned as
 * [RebuildRegionMap] says), with the live scene's locs on top for doors and debris.
 */
object DynamicMapSquareCollision {
    private val instance = InstanceCollision(ZoneTemplates(GameCacheTemplates), RebuildRegionMap::entryOf)

    fun markDirty() {
        synchronized(instance) { instance.markDirty() }
    }

    fun markZoneDirty(tileX: Int, tileY: Int, plane: Int) {
        synchronized(instance) { instance.markZoneDirty(tileX, tileY, plane) }
    }

    fun loadInstanceCollision() {
        synchronized(instance) { instance.load(LiveInstanceScene::current) }
    }

    fun clear() {
        synchronized(instance) {
            instance.clear()
            RebuildRegionMap.clear()
        }
    }
}

/** The build area's map squares, as the live world reports them. */
internal data class SquareExtent(val minX: Int, val minY: Int, val maxX: Int, val maxY: Int) {
    fun containsSquare(squareX: Int, squareY: Int): Boolean = squareX in minX..maxX && squareY in minY..maxY

    fun containsZone(key: Int): Boolean = containsSquare(zoneXOf(key) shr 3, zoneYOf(key) shr 3)

    fun zoneKeys(): IntArray {
        val keys = IntArray((maxX - minX + 1) * (maxY - minY + 1) * ZONES_PER_SQUARE * PLANES)
        var next = 0
        for (squareX in minX..maxX) for (squareY in minY..maxY) {
            for (localX in 0 until ZONES_PER_AXIS) for (localY in 0 until ZONES_PER_AXIS) for (plane in 0 until PLANES) {
                keys[next++] = zoneKey(squareX * ZONES_PER_AXIS + localX, squareY * ZONES_PER_AXIS + localY, plane)
            }
        }
        return keys
    }

    companion object {
        private const val MAX_SPAN = 40
        private const val ZONES_PER_AXIS = 8
        private const val ZONES_PER_SQUARE = ZONES_PER_AXIS * ZONES_PER_AXIS
        private const val PLANES = 4

        /** Null for an extent no real region has, which means the bounds were misread. */
        fun of(minX: Int, minY: Int, maxX: Int, maxY: Int): SquareExtent? {
            if (maxX < minX || maxY < minY) return null
            if (maxX - minX > MAX_SPAN || maxY - minY > MAX_SPAN) return null
            return SquareExtent(minX, minY, maxX, maxY)
        }
    }
}

internal interface InstanceScene {
    val extent: SquareExtent

    /** The live locs of a square; null when the live world has not got that square. */
    fun locs(squareX: Int, squareY: Int): List<PlacedLoc>?
}

private class LiveInstanceScene(
    override val extent: SquareExtent,
    private val sceneObjects: (Int, Int) -> List<SceneObject>?,
) : InstanceScene {
    override fun locs(squareX: Int, squareY: Int): List<PlacedLoc>? =
        sceneObjects(squareX, squareY)?.mapNotNull { obj ->
            if (obj.id == -1) null else PlacedLoc(obj.tile, obj.shape, obj.rotation.toInt(), obj.defs)
        }

    companion object {
        fun current(): InstanceScene? {
            val world = Bootstrap.client.sceneManager.currentWorld ?: return null
            val extent = SquareExtent.of(
                minX = world.mapsquareXOffset,
                minY = world.mapsquareYOffset,
                maxX = world.ptr.get(JAVA_INT, OWorld.MAPSQUARE_X_MAX),
                maxY = world.ptr.get(JAVA_INT, OWorld.MAPSQUARE_Y_MAX),
            ) ?: return null
            return LiveInstanceScene(extent) { squareX, squareY -> world.getMapSquare(squareX, squareY)?.allSceneObjects }
        }
    }
}

/**
 * The rebuild state machine. A scene rebuild streams its locs in over several frames, so a full rebuild repeats for
 * [SETTLE_CALLS] productive calls after each [markDirty]; a changed loc commits a frame or two after its event, so a
 * dirty zone is re-clipped on [RECLIP_PASSES] consecutive calls.
 */
internal class InstanceCollision(
    private val templates: ZoneTemplates,
    private val entries: (zoneX: Int, zoneY: Int, plane: Int) -> ZoneEntry?,
) {
    private var rebuildPending = true
    private var settleCalls = 0
    private val written = HashSet<Int>()
    private val dirty = HashMap<Int, Int>()
    private val templatesReaching = HashMap<Int, MutableSet<Int>>()

    fun markDirty() {
        rebuildPending = true
        settleCalls = 0
    }

    fun markZoneDirty(tileX: Int, tileY: Int, plane: Int) {
        if (plane in 0..3) dirty[zoneKey(tileX shr 3, tileY shr 3, plane)] = RECLIP_PASSES
    }

    fun load(openScene: () -> InstanceScene?) {
        if (!rebuildPending && dirty.isEmpty()) return
        val scene = openScene() ?: return
        if (rebuildPending) {
            rebuild(scene)
            dirty.clear()
            if (++settleCalls >= SETTLE_CALLS) rebuildPending = false
        } else {
            drainDirty(scene)
        }
    }

    fun clear() {
        forgetWritten()
        templates.clear()
        dirty.clear()
        rebuildPending = true
        settleCalls = 0
    }

    private fun forgetWritten() {
        written.forEach(WorldCollision::clearZone)
        written.clear()
        templatesReaching.clear()
    }

    private fun rebuild(scene: InstanceScene) {
        forgetWritten()
        val zones = scene.extent.zoneKeys()
        for (zone in zones) {
            WorldCollision.clearZone(zone)
            written += zone
        }
        zones.forEach(::applyTemplate)
        val extent = scene.extent
        for (squareX in extent.minX..extent.maxX) for (squareY in extent.minY..extent.maxY) {
            scene.locs(squareX, squareY)?.forEach(::placeLive)
        }
    }

    private fun drainDirty(scene: InstanceScene) {
        val liveLocs = HashMap<Int, List<PlacedLoc>?>()
        fun locsOf(squareX: Int, squareY: Int) = liveLocs.getOrPut((squareX shl 8) or squareY) { scene.locs(squareX, squareY) }

        val reclip = dirty.keys.filterTo(HashSet()) { zone ->
            scene.extent.containsZone(zone) && locsOf(zoneXOf(zone) shr 3, zoneYOf(zone) shr 3) != null
        }
        if (reclip.isNotEmpty()) reclip(reclip, scene.extent, ::locsOf)
        ageDirtyZones()
    }

    /** Clears [zones] and puts back everything that writes into them, wherever it is anchored. */
    private fun reclip(zones: Set<Int>, extent: SquareExtent, locsOf: (Int, Int) -> List<PlacedLoc>?) {
        zones.forEach(WorldCollision::clearZone)
        zones.flatMapTo(HashSet()) { templatesReaching[it].orEmpty() }.forEach(::applyTemplate)
        for (square in squaresAround(zones, extent)) {
            locsOf(square shr 8, square and 0xFF)?.forEach { if (it.touchesAny(zones)) placeLive(it) }
        }
    }

    private fun squaresAround(zones: Set<Int>, extent: SquareExtent): Set<Int> {
        val squares = HashSet<Int>()
        for (zone in zones) {
            val squareX = zoneXOf(zone) shr 3
            val squareY = zoneYOf(zone) shr 3
            for (x in squareX - 1..squareX + 1) for (y in squareY - 1..squareY + 1) {
                if (extent.containsSquare(x, y)) squares += (x shl 8) or y
            }
        }
        return squares
    }

    private fun ageDirtyZones() {
        val iterator = dirty.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value <= 1) iterator.remove() else entry.setValue(entry.value - 1)
        }
    }

    private fun applyTemplate(instanceZone: Int) {
        val zoneX = zoneXOf(instanceZone)
        val zoneY = zoneYOf(instanceZone)
        val plane = planeOf(instanceZone)
        templates.apply(entries(zoneX, zoneY, plane), zoneX, zoneY, plane) { touched ->
            written += touched
            templatesReaching.getOrPut(touched) { HashSet() } += instanceZone
        }
    }

    private fun placeLive(loc: PlacedLoc) {
        WorldCollision.place(loc)
        loc.forEachTouchedZone { written += it }
    }

    private companion object {
        const val SETTLE_CALLS = 6
        const val RECLIP_PASSES = 4
    }
}

internal interface TemplateCache {
    fun mapSquare(id: Int): MapSquareType?
    fun loc(id: Int): LocType?
}

private object GameCacheTemplates : TemplateCache {
    override fun mapSquare(id: Int): MapSquareType? = Cache.mapSquare(id)
    override fun loc(id: Int): LocType? = Cache.loc(id)
}

/**
 * Copies a source-cache zone into an instance zone the way the server does: turned clockwise by the entry's rotation,
 * with whatever the source square's level-1 bridge flag lowers landing one plane down.
 */
internal class ZoneTemplates(private val cache: TemplateCache) {
    private val squares = HashMap<Int, MapSquareType?>()
    private val locsBySquare = HashMap<Int, Map<Int, List<MapSquareObject>>>()

    fun clear() {
        squares.clear()
        locsBySquare.clear()
    }

    /** Writes the template of instance zone ([zoneX], [zoneY], [plane]) into [WorldCollision], reporting each zone written. */
    fun apply(entry: ZoneEntry?, zoneX: Int, zoneY: Int, plane: Int, touched: (Int) -> Unit) {
        when (entry) {
            null -> Unit
            Void -> blockWholeZone(zoneX, zoneY, plane, touched)
            is Source -> copy(entry, zoneX, zoneY, plane, touched)
        }
    }

    private fun blockWholeZone(zoneX: Int, zoneY: Int, plane: Int, touched: (Int) -> Unit) {
        for (x in 0 until ZONE_SIZE) for (y in 0 until ZONE_SIZE) {
            WorldCollision.addBlockedTile(Tile((zoneX shl 3) + x, (zoneY shl 3) + y, plane))
        }
        touched(zoneKey(zoneX, zoneY, plane))
    }

    private fun copy(source: Source, zoneX: Int, zoneY: Int, plane: Int, touched: (Int) -> Unit) {
        val squareId = (source.sourceMapSquareX shl 8) or source.sourceMapSquareY
        val square = squareOf(squareId) ?: return
        copyFloor(square, source, zoneX, zoneY, plane, touched)
        for (obj in locsOf(squareId, square, source)) copyLoc(square, obj, source, zoneX, zoneY, plane, touched)
    }

    private fun copyFloor(square: MapSquareType, source: Source, zoneX: Int, zoneY: Int, plane: Int, touched: (Int) -> Unit) {
        val levelFlags = square.surface.flags[source.level]
        for (x in 0 until ZONE_SIZE) for (y in 0 until ZONE_SIZE) {
            val squareX = (source.sourceLocalZoneX shl 3) + x
            val squareY = (source.sourceLocalZoneY shl 3) + y
            if (levelFlags[squareX][squareY] and RenderFlag.CLIPPED.flag == 0) continue
            val targetPlane = landingPlane(square, squareX, squareY, plane)
            if (targetPlane < 0) continue
            val targetX = (zoneX shl 3) + turnedX(x, y, source.rotation)
            val targetY = (zoneY shl 3) + turnedY(x, y, source.rotation)
            WorldCollision.addBlockedTile(Tile(targetX, targetY, targetPlane))
            touched(zoneKey(zoneX, zoneY, targetPlane))
        }
    }

    private fun copyLoc(square: MapSquareType, obj: MapSquareObject, source: Source, zoneX: Int, zoneY: Int, plane: Int, touched: (Int) -> Unit) {
        val type = cache.loc(obj.id) ?: return
        val targetPlane = landingPlane(square, obj.localX, obj.localY, plane)
        if (targetPlane < 0) return
        val loc = PlacedLoc(
            tile = turnedFootprintCorner(obj, type, source.rotation, zoneX, zoneY, targetPlane),
            shape = ObjectShape.forId(obj.shape),
            rotation = (obj.rotation + source.rotation) and 3,
            type = type,
        )
        WorldCollision.place(loc)
        loc.forEachTouchedZone(touched)
    }

    private fun turnedFootprintCorner(obj: MapSquareObject, type: LocType, rotation: Int, zoneX: Int, zoneY: Int, plane: Int): Tile {
        val turned = obj.rotation and 1 == 1
        val width = if (turned) type.sizeY else type.sizeX
        val height = if (turned) type.sizeX else type.sizeY
        val westX = obj.localX and 7
        val southY = obj.localY and 7
        val eastX = westX + width - 1
        val northY = southY + height - 1
        val cornerX = minOf(turnedX(westX, southY, rotation), turnedX(eastX, northY, rotation))
        val cornerY = minOf(turnedY(westX, southY, rotation), turnedY(eastX, northY, rotation))
        return Tile((zoneX shl 3) + cornerX, (zoneY shl 3) + cornerY, plane)
    }

    private fun landingPlane(square: MapSquareType, squareX: Int, squareY: Int, plane: Int): Int {
        val bridged = square.surface.flags[BRIDGE_LEVEL][squareX][squareY] and RenderFlag.LOWER_OBJECTS_TO_OVERRIDE_CLIPPING.flag != 0
        return if (bridged) plane - 1 else plane
    }

    private fun squareOf(id: Int): MapSquareType? {
        if (id in squares) return squares[id]
        return cache.mapSquare(id).also { squares[id] = it }
    }

    private fun locsOf(squareId: Int, square: MapSquareType, source: Source): List<MapSquareObject> {
        val byZone = locsBySquare.getOrPut(squareId) { square.objects.groupBy { zoneOfLoc(it.plane, it.localX shr 3, it.localY shr 3) } }
        return byZone[zoneOfLoc(source.level, source.sourceLocalZoneX, source.sourceLocalZoneY)].orEmpty()
    }

    private fun zoneOfLoc(level: Int, localZoneX: Int, localZoneY: Int): Int = (level shl 6) or (localZoneX shl 3) or localZoneY

    private companion object {
        const val ZONE_SIZE = 8
        const val BRIDGE_LEVEL = 1
    }
}

/** Where local ([x], [y]) of an 8x8 zone lands when the zone is turned clockwise [rotation] quarter turns. */
internal fun turnedX(x: Int, y: Int, rotation: Int): Int = when (rotation and 3) {
    0 -> x
    1 -> y
    2 -> 7 - x
    else -> 7 - y
}

internal fun turnedY(x: Int, y: Int, rotation: Int): Int = when (rotation and 3) {
    0 -> y
    1 -> 7 - x
    2 -> 7 - y
    else -> x
}
