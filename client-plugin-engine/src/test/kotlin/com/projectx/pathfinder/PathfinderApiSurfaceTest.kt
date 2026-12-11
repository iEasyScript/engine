package com.projectx.pathfinder

import com.projectx.game.nxt.entity.location.SceneObject
import com.projectx.game.nxt.entity.npc.NPC
import com.projectx.script.api.TileArea
import world.gregs.voidps.collision.ClipFlag
import world.gregs.voidps.collision.CollisionStrategy
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.path.Route
import world.gregs.voidps.type.Tile
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** The JVM names and descriptors compiled scripts and Java callers link against. */
class PathfinderApiSurfaceTest {
    private val int = Int::class.javaPrimitiveType!!
    private val boolean = Boolean::class.javaPrimitiveType!!
    private val void = Void.TYPE
    private val routeFinder = Class.forName("com.projectx.pathfinder.RouteFinderKt")
    private val world = WorldCollision::class.java

    private fun method(owner: Class<*>, name: String, returns: Class<*>, vararg parameters: Class<*>, static: Boolean = true): Method {
        val found = owner.declaredMethods.firstOrNull { it.name == name && it.parameterTypes.contentEquals(parameters) }
            ?: fail("${owner.simpleName}.$name(${parameters.joinToString { it.simpleName }}) is missing")
        assertEquals(returns, found.returnType, "${owner.simpleName}.$name returns")
        assertTrue(Modifier.isPublic(found.modifiers), "${owner.simpleName}.$name is public")
        assertEquals(static, Modifier.isStatic(found.modifiers), "${owner.simpleName}.$name static")
        return found
    }

    private fun withDefaults(vararg parameters: Class<*>) = arrayOf(*parameters, int, Any::class.java)

    @Test
    fun `route finder keeps its tile and coordinate forms`() {
        val objectArgs = arrayOf(int, SceneObject::class.java, int, CollisionStrategy::class.java)
        method(routeFinder, "routeToObject-S-Rt4Qc", Route::class.java, *objectArgs)
        method(routeFinder, "routeToObject-S-Rt4Qc\$default", Route::class.java, *withDefaults(*objectArgs))
        method(routeFinder, "routedDestination-S-Rt4Qc", Tile::class.java, *objectArgs)
        method(routeFinder, "routedDestination-S-Rt4Qc\$default", Tile::class.java, *withDefaults(*objectArgs))
        method(routeFinder, "routeToTile-mnukLDk", Route::class.java, int, int, int, int, boolean)
        method(routeFinder, "routeToTile-mnukLDk\$default", Route::class.java, *withDefaults(int, int, int, int, boolean))
        method(routeFinder, "routeToNPC-lfTDFK8", Route::class.java, int, NPC::class.java, int)
        method(routeFinder, "routeToNPC-lfTDFK8\$default", Route::class.java, *withDefaults(int, NPC::class.java, int))
        method(routeFinder, "hasLineOfSight-ZPjBVO8", boolean, int, int, int, int)

        val at = arrayOf(int, int, int, SceneObject::class.java)
        for (extra in listOf(emptyArray(), arrayOf(int), arrayOf(int, CollisionStrategy::class.java))) {
            method(routeFinder, "routeToObject", Route::class.java, *at, *extra)
            method(routeFinder, "routedDestination", Tile::class.java, *at, *extra)
        }
        val fromTo = arrayOf(int, int, int, int, int)
        for (extra in listOf(emptyArray(), arrayOf(int), arrayOf(int, int), arrayOf(int, int, boolean))) {
            method(routeFinder, "routeToTile", Route::class.java, *fromTo, *extra)
        }
        method(routeFinder, "routeToNPC", Route::class.java, int, int, int, NPC::class.java)
        method(routeFinder, "routeToNPC", Route::class.java, int, int, int, NPC::class.java, int)
        method(routeFinder, "hasLineOfSight", boolean, int, int, int, int, int, int, int)

        val safe = arrayOf(int, int, int, List::class.java, TileArea::class.java, int, int, CollisionStrategy::class.java)
        method(routeFinder, "findClosestSafeTile", Tile::class.java, *safe)
        method(routeFinder, "findClosestSafeTile\$default", Tile::class.java, *withDefaults(*safe))
        method(routeFinder, "getZoneIndex", int, int, int, int)
        SafeTileSearch::class.java.getConstructor(Array<IntArray>::class.java)
        method(SafeTileSearch::class.java, "find-xAt9PkA", Tile::class.java, *safe, static = false)
        method(routeFinder, "getIndexInZone", int, int, int)
    }

    @Test
    fun `world collision keeps its object members`() {
        method(world, "getAllFlags", Array<IntArray>::class.java, static = false)
        method(world, "getInDynamic", boolean, static = false)
        method(world, "setInDynamic", void, boolean, static = false)
        method(world, "getSceneBase-wTzCZ5c", Tile::class.java, static = false)
        method(world, "setSceneBase-B48M-w4", void, Tile::class.java, static = false)
        method(world, "getSceneBase", Tile::class.java, static = false)
        method(world, "loadMapSquareOnce", boolean, int, Function0::class.java, static = false)
        method(world, "checkLoad", void)
        method(world, "checkLoadMapSquare", void, int)
        method(world, "clearZone", void, int)
        for (name in listOf("removeFlag", "addFlag", "setFlags")) {
            method(world, "$name-gz8q2IU", void, int, Array<ClipFlag>::class.java)
            method(world, "$name-gz8q2IU", void, int, int)
        }
        for (name in listOf(
            "addBlockedTile", "removeBlockedTile", "addBlockWalkAndProj", "removeBlockWalkAndProj",
            "addClipNPC", "removeClipNPC", "addClipPlayer", "removeClipPlayer", "unclip",
        )) method(world, "$name-GIHPd1g", void, int)
        for (name in listOf("addObject", "removeObject")) method(world, "$name-ya2vCmE", void, int, int, int, boolean, boolean)
        for (name in listOf("addWall", "removeWall")) method(world, "$name-ya2vCmE", void, int, ObjectShape::class.java, int, boolean, boolean)
        method(world, "getFlags-GIHPd1g", int, int)
        method(world, "getFlags", int, int, int, int)
        method(world, "clip", void, SceneObject::class.java)
        method(world, "unclip", void, SceneObject::class.java)
    }

    @Test
    fun `step validator and region entries keep their shapes`() {
        StepValidator::class.java.getConstructor(Array<IntArray>::class.java)
        method(StepValidator::class.java, "canTravel", boolean, int, int, int, int, int, int, int, CollisionStrategy::class.java, static = false)
        method(
            StepValidator::class.java, "canTravel\$default", boolean,
            StepValidator::class.java, int, int, int, int, int, int, int, CollisionStrategy::class.java, int, Any::class.java,
        )
        RebuildRegionMap.Source::class.java.getConstructor(int, int, int, int, int, int)
        RebuildRegionMap.BitReader::class.java.getConstructor(ByteArray::class.java, int)
        method(RebuildRegionMap.BitReader::class.java, "readBit", int, static = false)
        method(RebuildRegionMap.BitReader::class.java, "readBits", int, int, static = false)
        val dynamic = DynamicMapSquareCollision::class.java
        method(dynamic, "markDirty", void, static = false)
        method(dynamic, "markZoneDirty", void, int, int, int, static = false)
        method(dynamic, "loadInstanceCollision", void, static = false)
        method(dynamic, "clear", void, static = false)
        @Suppress("DEPRECATION")
        assertEquals(5, RebuildRegionMap.REBUILD_REGION_OPCODE)
    }
}
