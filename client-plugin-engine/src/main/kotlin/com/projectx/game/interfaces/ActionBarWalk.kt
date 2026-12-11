package com.projectx.game.interfaces

import org.projectx.core.game.combat.ActionBarModel
import org.projectx.core.game.combat.ResolvedSlot
import org.projectx.core.game.combat.VarReader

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
