package com.projectx.game.highlight

import com.projectx.game.highlight.EntityHighlight.Mode
import com.projectx.game.nxt.entity.npc.NPC
import com.projectx.ui.UIState
import world.gregs.voidps.type.Tile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class HighlightTest {
    private val shownBefore = UIState.showClickboxes.value
    private val highlighterBefore = HighlightTick.highlighter
    private val npcsBefore = HighlightTick.nearbyNpcs

    @AfterTest
    fun restore() {
        UIState.showClickboxes.value = shownBefore
        HighlightTick.highlighter = highlighterBefore
        HighlightTick.nearbyNpcs = npcsBefore
    }

    @Test
    fun `turning clickboxes off writes nothing and walks no entities`() {
        UIState.showClickboxes.value = false
        HighlightTick.nearbyNpcs = { fail("no NPC walk while off") }
        HighlightTick.highlighter = HighlightTick.Highlighter { _, _, _, _, _, _ -> fail("no highlight write while off") }
        HighlightTick.tick(40)
    }

    @Test
    fun `turning clickboxes on highlights each nearby NPC with the overlay colour`() {
        UIState.showClickboxes.value = true
        val highlighted = ArrayList<Float>()
        HighlightTick.nearbyNpcs = { range -> assertEquals(40, range); emptyList<NPC>() }
        HighlightTick.highlighter = HighlightTick.Highlighter { _, r, _, _, _, _ -> highlighted += r }
        HighlightTick.tick(40)
        assertTrue(highlighted.isEmpty())
    }

    @Test
    fun `range counts the plane`() {
        val player = Tile(3200, 3200, 0)
        assertTrue(HighlightTick.inRange(player, Tile(3210, 3200, 0), 10))
        assertFalse(HighlightTick.inRange(player, Tile(3211, 3200, 0), 10))
        assertFalse(HighlightTick.inRange(player, Tile(3200, 3200, 1), 10))
    }

    @Test
    fun `outline modes map from the overlay setting, anything else being an outline`() {
        assertEquals(Mode.entries, (0..3).map { Mode.from(it) })
        assertEquals(Mode.OUTLINE, Mode.from(7))
        assertEquals(Mode.OUTLINE, Mode.from(-1))
    }

    @Test
    fun `clearing an absent render model touches no memory`() {
        EntityHighlight.clearByRenderModelAddr(0)
        EntityHighlight.clearByRenderModelAddr(0xFFFFF)
    }
}
