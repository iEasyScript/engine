package com.projectx.game.highlight

import com.projectx.game.highlight.EntityHighlight.Mode
import com.projectx.game.nxt.entity.npc.NPC
import com.projectx.script.api.localPlayer
import com.projectx.script.api.npcs
import com.projectx.ui.UIState
import world.gregs.voidps.type.Tile

/** Outlines nearby NPCs each frame; it keeps no old addresses, since a freed render model may belong to a new entity. */
object HighlightTick {
    internal fun interface Highlighter {
        fun highlight(npc: NPC, r: Float, g: Float, b: Float, mode: Mode, scale: Int)
    }

    internal var highlighter: Highlighter = Highlighter { npc, r, g, b, mode, scale -> EntityHighlight.apply(npc, r, g, b, mode, scale) }

    internal var nearbyNpcs: (Int) -> List<NPC> = ::liveNpcsWithin

    fun tick(range: Int) {
        if (!UIState.showClickboxes.value) return
        val r = UIState.clickboxColorR.value.coerceIn(0f, 1f)
        val g = UIState.clickboxColorG.value.coerceIn(0f, 1f)
        val b = UIState.clickboxColorB.value.coerceIn(0f, 1f)
        val mode = Mode.from(UIState.clickboxOutlineMode.value)
        val scale = UIState.clickboxIntensity.value
        for (npc in nearbyNpcs(range)) highlighter.highlight(npc, r, g, b, mode, scale)
    }

    private fun liveNpcsWithin(range: Int): List<NPC> {
        val here = localPlayer.tile
        return npcs.filter { (index, npc) -> index > 0 && npc.exists() && inRange(here, npc.tile, range) }.values.toList()
    }

    internal fun inRange(player: Tile, tile: Tile, range: Int): Boolean = tile.plane == player.plane && player.getDistance(tile) <= range
}
