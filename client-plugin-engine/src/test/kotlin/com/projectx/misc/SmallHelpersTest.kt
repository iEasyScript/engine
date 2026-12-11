package com.projectx.misc

import com.projectx.BuildInfo
import com.projectx.diag.CrashForensics
import com.projectx.game.LocalTile
import com.projectx.game.chat.MessageType
import com.projectx.game.inTargetRange
import com.projectx.game.labelled
import com.projectx.game.localizeAgainst
import com.projectx.game.spotAnimName
import com.projectx.game.tileFromScene
import com.projectx.game.tileInSquareOf
import com.projectx.game.scene.CachedSceneObject
import world.gregs.voidps.map.ObjectShape
import world.gregs.voidps.type.Tile
import java.lang.foreign.MemorySegment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SmallHelpersTest {
    @Test
    fun `the build version names the engine file and its build time, read once`() {
        assertTrue(Regex("""^.+@\d{4}-\d{2}-\d{2}T.+Z$""").matches(BuildInfo.VERSION), BuildInfo.VERSION)
        assertSame(BuildInfo.VERSION, BuildInfo.VERSION)
    }

    @Test
    fun `crash breadcrumbs are a silent no-op without the bootstrap`() {
        CrashForensics.trace("test")
        CrashForensics.trace("test", 0x1234L)
    }

    @Test
    fun `a spot anim borrows the name of the seq it plays`() {
        val seqs = mapOf(7 to "human_cast")
        assertEquals("human_cast", spotAnimName(1, { 7 }, seqs::get))
        assertNull(spotAnimName(1, { -1 }, seqs::get))
        assertNull(spotAnimName(1, { null }, seqs::get))
        assertEquals("human_cast (1)", labelled(1, spotAnimName(1, { 7 }, seqs::get)))
        assertEquals("99", labelled(99, null))
    }

    @Test
    fun `message types cover every id once and look up by id`() {
        assertEquals(123, MessageType.entries.size)
        assertEquals(MessageType.entries.size, MessageType.entries.map { it.id }.toSet().size)
        for (id in (0..121) + 137) {
            val type = MessageType.forId(id)
            assertEquals(id, type?.id)
            assertSame(type, MessageType.Companion.forId(id))
        }
        assertEquals(MessageType.PUBLIC_CHAT, MessageType.forId(MessageType.PUBLIC_CHAT.id))
        for (id in listOf(122, -1, 138)) assertNull(MessageType.forId(id))
    }

    @Test
    fun `local tiles resolve inside the anchor's map square`() {
        assertEquals(Tile(3229, 3232, 0), tileInSquareOf(Tile(3205, 3210, 0), 29, 32, 0))
        assertEquals(Tile(3136, 3200, 2), tileInSquareOf(Tile(3199, 3263, 0), 0, 0, 2))
    }

    @Test
    fun `scene-local tiles round-trip against the instance base`() {
        val base = Tile(1792, 640, 0)
        val tile = tileFromScene(base, 40, 17, 1)
        assertEquals(Tile(1832, 657, 1), tile)
        assertEquals(LocalTile(40, 17), tile.localizeAgainst(base))
    }

    @Test
    fun `tile targeting reaches 20 tiles on the same plane only`() {
        val player = Tile(3200, 3200, 0)
        assertTrue(inTargetRange(player, Tile(3220, 3180, 0)))
        assertFalse(inTargetRange(player, Tile(3221, 3200, 0)))
        assertFalse(inTargetRange(player, Tile(3201, 3200, 1)))
    }

    @Test
    fun `a cached scene object is always present and has no graph node`() {
        val obj = CachedSceneObject(MemorySegment.NULL, -1, -1, Tile(3200, 3200, 0), ObjectShape.WALL_STRAIGHT, 0)
        assertTrue(obj.exists)
        assertNull(obj.graphNode)
        assertEquals(Tile(3200, 3200, 0), obj.tile)
    }
}
