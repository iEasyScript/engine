package com.projectx.game.interfaces

import com.projectx.game.bootstrap.Bootstrap
import org.projectx.core.game.combat.AbilityRegistry
import org.projectx.core.game.combat.AbilityType
import org.projectx.core.game.combat.ActionBarModel
import org.projectx.core.game.combat.ResolvedSlot
import org.projectx.core.game.combat.VarReader
import world.gregs.voidps.gameval.Gameval

private val barInterfaces = listOf(
    "toplevel_v2_combat_bar",
    "toplevel_v2_combat_bar2",
    "toplevel_v2_combat_bar3",
    "toplevel_v2_combat_bar4",
    "toplevel_v2_combat_bar5",
)

/** The ability icons of each bar location (1..5), slot 1..14, found by gameval name so layout shifts keep clicks on the icon. */
val actionbarSlots: Map<Int, Map<Int, IFSlot>> by lazy {
    barInterfaces.withIndex().associate { (index, name) -> index + 1 to iconSlots(name) }
}

fun parseAllActionBarAbilities(): Map<AbilityType, IFSlot> {
    val abilities = LinkedHashMap<AbilityType, IFSlot>()
    walkActionBars(liveVarps()) { resolved, slot ->
        val structId = resolved.structId ?: return@walkActionBars
        abilities[AbilityRegistry[structId] ?: AbilityType(structId)] = slot
    }
    return abilities
}

fun parseAllActionBarItems(): List<Pair<Int, IFSlot>> {
    val items = ArrayList<Pair<Int, IFSlot>>()
    walkActionBars(liveVarps()) { resolved, slot -> if (resolved.isItem) items += resolved.obj to slot }
    return items
}

private fun iconSlots(barInterface: String): Map<Int, IFSlot> = (1..ActionBarModel.SLOTS).associateWith { slot ->
    val hash = Gameval.requireComponentHash("$barInterface:graphic_$slot")
    IFSlot(hash ushr 16, hash and 0xFFFF)
}

internal fun walkActionBars(
    varps: VarReader,
    slots: Map<Int, Map<Int, IFSlot>> = actionbarSlots,
    visit: (ResolvedSlot, IFSlot) -> Unit,
) {
    for ((barLocation, barNumber) in ActionBarModel.activeBars(varps)) {
        val bar = slots[barLocation] ?: continue
        for (slot in 1..ActionBarModel.SLOTS) {
            val icon = bar[slot] ?: continue
            visit(ActionBarModel.resolveSlot(barNumber, slot, varps), icon)
        }
    }
}

private fun liveVarps(): VarReader {
    val domain = Bootstrap.client.playerVarDomain
    return object : VarReader {
        override fun getVar(id: Int): Int = domain.getVar(id)
        override fun getVarBit(id: Int): Int = domain.getVarBit(id)
    }
}
