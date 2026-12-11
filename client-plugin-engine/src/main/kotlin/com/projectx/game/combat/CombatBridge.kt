package com.projectx.game.combat

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.items.Item
import com.projectx.script.api.equipment
import com.projectx.script.api.getCurrentLevel
import com.projectx.script.api.getRealLevel
import org.projectx.core.game.combat.ClockSource
import org.projectx.core.game.combat.CombatContext
import org.projectx.core.game.combat.VarReader
import org.projectx.core.game.skill.Skill

/** Binds core's combat model to the live client; every read goes through the client at call time, so a reconnect is seen. */
object CombatBridge {
    fun bind() {
        CombatContext.bind(
            CombatContext(
                varps = playerVars,
                varcs = clientVars,
                clock = ClockSource { Bootstrap.client.clientCycle },
                statLevel = ::statLevel,
                wornParam = ::wornParam,
                wornObjVar = ::wornObjVar,
            ),
        )
    }

    private val playerVars = object : VarReader {
        override fun getVar(id: Int): Int = Bootstrap.client.playerVarDomain.getVar(id)
        override fun getVarBit(id: Int): Int = Bootstrap.client.playerVarDomain.getVarBit(id)
    }

    private val clientVars = object : VarReader {
        override fun getVar(id: Int): Int = Bootstrap.client.clientVarDomain.getVar(id)
        override fun getVarBit(id: Int): Int = Bootstrap.client.clientVarDomain.getVarBit(id)
    }

    private fun statLevel(skillOrdinal: Int, real: Boolean): Int {
        val skill = Skill.entries[skillOrdinal]
        return if (real) getRealLevel(skill) else getCurrentLevel(skill)
    }

    private fun worn(slot: Int): Item? = equipment.firstOrNull { it.slot.slotId == slot && it.id > 0 }

    private fun wornParam(slot: Int, paramId: Int): Int = paramOf(worn(slot), paramId)

    private fun wornObjVar(slot: Int, objVarId: Int): Int = objVarOf(worn(slot), objVarId)

    internal fun paramOf(item: Item?, paramId: Int): Int = item?.getDef()?.params?.get(paramId) as? Int ?: -1

    internal fun objVarOf(item: Item?, objVarId: Int): Int = item?.varDomain?.getVar(objVarId) ?: 0
}
