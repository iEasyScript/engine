package com.projectx.game.combat

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.script.event.impl.Varc
import com.projectx.util.format
import org.projectx.core.game.combat.AbilityCooldownVarcs
import org.projectx.core.game.combat.AbilityRegistry
import world.gregs.voidps.gameval.Gameval

/** Developer aid: prints which ability a cooldown-looking varc change belongs to. */
object AbilityDebug {
    private const val MIN_LEAD_CYCLES = 10
    private const val MAX_LEAD_CYCLES = 16_000
    private const val SECONDS_PER_TICK = 0.6

    private val ignoredVarcs: Set<Int> by lazy {
        listOf(
            "combatv2_global_cooldown_end_client",
            "combatv2_cooldown_defence_anticipation_end_effect_client",
            "combatv2_cooldown_defence_freedom_end_effect_client",
            "combatv2_just_used_ability",
            "tooltip_time",
        ).mapNotNull { Gameval.id(Gameval.VAR_CLIENT, it) }.toSet()
    }

    fun debugCooldownVarc(varc: Varc) {
        val cycle = Bootstrap.client.clientCycle
        if (varc.newValue <= cycle + MIN_LEAD_CYCLES || varc.newValue >= cycle + MAX_LEAD_CYCLES) return
        if (varc.id in ignoredVarcs) return
        val structId = AbilityCooldownVarcs.structByEndVarc[varc.id]
        if (structId == null) {
            println("Possible unidentified cooldown varc: ${varc.id}")
            return
        }
        val ability = AbilityRegistry[structId] ?: return
        val ticks = ability.cooldownTicks()
        println("[AbilityCooldown]: ${ability.name} -> ${format(ticks.toInt())} ticks (${format(ticks * SECONDS_PER_TICK)} secs)")
    }
}
