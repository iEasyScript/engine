package com.projectx.game.interfaces

import com.projectx.script.Script
import com.projectx.script.api.clickKey
import com.projectx.script.api.continueDialogueContaining
import com.projectx.script.api.dialogueOptionVisible
import com.projectx.script.api.interfaces
import com.projectx.script.api.isDialogOpen
import com.projectx.script.api.varcs
import com.projectx.script.api.varps
import com.projectx.util.FeatureIds
import com.projectx.util.gaussian
import world.gregs.voidps.gameval.Gameval
import java.util.Locale

data class InstanceDetails(
    val name: String,
    val cost: String,
    val maxPlayers: Int,
    val minCombat: Int,
    val spawnSpeed: String,
    val protection: String,
)

/** The boss-instance setup window, `boss_instance`. */
class InstanceSystem {
    private class Components(
        val cost: IFSlot,
        val bossName: IFSlot,
        val playerCountDown: IFSlot,
        val playerCountUp: IFSlot,
        val playerCount: IFSlot,
        val combatLevelDown: IFSlot,
        val combatLevelUp: IFSlot,
        val combatLevel: IFSlot,
        val spawnSpeedLeft: IFSlot,
        val spawnSpeedRight: IFSlot,
        val spawnSpeed: IFSlot,
        val protectionLeft: IFSlot,
        val protectionRight: IFSlot,
        val protection: IFSlot,
        val start: IFSlot,
        val join: IFSlot,
        val rejoin: IFSlot,
        val nameEntryList: IFSlot,
        val expiryVarp: Int,
        val timerVarc: Int,
        val elapsedVarc: Int,
        val offsetVarc: Int,
    )

    companion object {
        private const val INTERFACE_ID = 1591
        private const val DEFAULT_MAX_PLAYERS = 1
        private const val DEFAULT_MIN_COMBAT = 3
        private const val YES = "Yes"

        private val ids = FeatureIds("InstanceSystem") {
            fun slot(name: String) = Gameval.requireComponentHash(name).let { IFSlot(it ushr 16, it and 0xFFFF) }
            fun window(name: String) = slot("boss_instance:$name")
            val nameEntry = Gameval.requireComponentHash("meslayer:mes_layer")
            Components(
                cost = window("item_text"),
                bossName = window("bossname_text"),
                playerCountDown = window("playercount_sub_button"),
                playerCountUp = window("playercount_add_button"),
                playerCount = window("playercount_text"),
                combatLevelDown = window("combatlevel_sub_button"),
                combatLevelUp = window("combatlevel_add_button"),
                combatLevel = window("combatlevel_text"),
                spawnSpeedLeft = window("spawnspeed_sub_button"),
                spawnSpeedRight = window("spawnspeed_add_button"),
                spawnSpeed = window("spawnspeed_text"),
                protectionLeft = window("protection_sub_button"),
                protectionRight = window("protection_add_button"),
                protection = window("protection_text"),
                start = window("start_instance"),
                join = window("join_instance"),
                rejoin = window("rejoin_instance"),
                nameEntryList = IFSlot(nameEntry ushr 16, nameEntry and 0xFFFF, 0),
                expiryVarp = Gameval.requireId(Gameval.VAR_PLAYER, "boss_instance_expiry_time_timer"),
                timerVarc = Gameval.requireId(Gameval.VAR_CLIENT, "boss_instance_timer_seconds"),
                elapsedVarc = Gameval.requireId(Gameval.VAR_CLIENT, "boss_instance_client_timer_seconds_elapsed"),
                offsetVarc = Gameval.requireId(Gameval.VAR_CLIENT, "boss_instance_timer_second_offset"),
            )
        }

        @JvmStatic
        fun isOpen(): Boolean = interfaces.isOpen(INTERFACE_ID)

        @JvmStatic
        val instanceDetails: InstanceDetails?
            get() {
                val window = ids.get() ?: return null
                if (!isOpen()) return null
                return detailsOf(
                    name = textOf(window.bossName),
                    cost = textOf(window.cost),
                    playerCount = textOf(window.playerCount),
                    combatLevel = textOf(window.combatLevel),
                    spawnSpeed = textOf(window.spawnSpeed),
                    protection = textOf(window.protection),
                )
            }

        @JvmStatic
        fun setMaxPlayers(increase: Boolean) {
            ids.get()?.let { (if (increase) it.playerCountUp else it.playerCountDown).click() }
        }

        @JvmStatic
        fun setMinCombat(increase: Boolean) {
            ids.get()?.let { (if (increase) it.combatLevelUp else it.combatLevelDown).click() }
        }

        @JvmStatic
        fun cycleSpawnSpeed(cycleRight: Boolean) {
            ids.get()?.let { (if (cycleRight) it.spawnSpeedRight else it.spawnSpeedLeft).click() }
        }

        @JvmStatic
        fun cycleProtection(cycleRight: Boolean) {
            ids.get()?.let { (if (cycleRight) it.protectionRight else it.protectionLeft).click() }
        }

        @JvmStatic
        fun startInstance(): Boolean = ids.get()?.start?.click() == true

        @JvmStatic
        fun rejoinInstance(): Boolean = ids.get()?.rejoin?.click() == true

        /** Joins another player's instance: the name-entry list opens and its first row is the last name entered. */
        @JvmSynthetic
        suspend fun Script.joinInstance() {
            val window = ids.get() ?: return
            if (!window.join.click()) return
            val nameEntry = window.nameEntryList
            waitThenDelayUntil(gaussian(300L, 2_500L), gaussian(3_000L, 90_000L)) { interfaces.isOpen(nameEntry.interfaceId) }
            nameEntry.click()
        }

        @JvmStatic
        fun debugComponents() {
            println("[InstanceSystem] interface $INTERFACE_ID is ${if (isOpen()) "open" else "closed"}")
            if (!isOpen()) return
            val details = instanceDetails
            if (details == null) {
                println("[InstanceSystem] No instance details available")
                return
            }
            println("[InstanceSystem] Boss: ${details.name}")
            println("[InstanceSystem] Cost: ${details.cost}")
            println("[InstanceSystem] Max players: ${details.maxPlayers}")
            println("[InstanceSystem] Min combat: ${details.minCombat}")
            println("[InstanceSystem] Spawn speed: ${details.spawnSpeed}")
            println("[InstanceSystem] Protection: ${details.protection}")
        }

        @JvmStatic
        fun getTimeRemainingMs(): Long {
            val vars = ids.get() ?: return 0L
            return timeRemainingMs(
                expiryMinute = varps.getVar(vars.expiryVarp),
                nowMinute = (System.currentTimeMillis() / MILLIS_PER_MINUTE).toInt(),
                timer = varcs.getVar(vars.timerVarc),
                offset = varcs.getVar(vars.offsetVarc),
                elapsed = varcs.getVar(vars.elapsedVarc),
            )
        }

        @JvmStatic
        fun getFormattedTimeRemaining(): String = formatRemaining(getTimeRemainingMs())

        @JvmStatic
        fun isExpired(): Boolean = getTimeRemainingMs() == 0L

        @JvmStatic
        fun hasOngoingInstance(): Boolean = getTimeRemainingMs() > 0L

        private fun textOf(slot: IFSlot): String = interfaces.getComponent(slot.interfaceId, slot.componentId)?.text.orEmpty()

        internal fun detailsOf(
            name: String,
            cost: String,
            playerCount: String,
            combatLevel: String,
            spawnSpeed: String,
            protection: String,
        ) = InstanceDetails(
            name = name,
            cost = cost,
            maxPlayers = playerCount.trim().toIntOrNull() ?: DEFAULT_MAX_PLAYERS,
            minCombat = combatLevel.trim().toIntOrNull() ?: DEFAULT_MIN_COMBAT,
            spawnSpeed = spawnSpeed,
            protection = protection,
        )

        private const val MILLIS_PER_MINUTE = 60_000L
        private const val TICK_MS = 20L
        private const val TICKS_PER_SECOND = 50
        private const val TICKS_PER_MINUTE = 3_000

        /**
         * Whole minutes from the expiry varp, plus what is left of this minute from the client's own countdown, which
         * runs in 20 ms ticks. Mixing the wall-clock minute with client ticks can read 0 early in the last minute.
         */
        internal fun timeRemainingMs(expiryMinute: Int, nowMinute: Int, timer: Int, offset: Int, elapsed: Int): Long {
            val wholeMinutes = expiryMinute - nowMinute - 1
            if (wholeMinutes < 0) return 0L
            val minuteTicks = timer % TICKS_PER_MINUTE
            val position = minuteTicks + secondOffset(minuteTicks, offset, elapsed) % TICKS_PER_SECOND
            val total = wholeMinutes * MILLIS_PER_MINUTE + (TICKS_PER_MINUTE - position) * TICK_MS
            return total.coerceAtLeast(0L)
        }

        private fun secondOffset(minuteTicks: Int, offset: Int, elapsed: Int): Int {
            if (elapsed <= TICKS_PER_SECOND) return offset
            val uncorrected = minuteTicks + offset % TICKS_PER_SECOND
            val drift = elapsed % TICKS_PER_SECOND - uncorrected % TICKS_PER_SECOND
            return offset + drift
        }

        internal fun formatRemaining(millis: Long): String {
            if (millis == 0L) return "00:00"
            val seconds = millis / 1000
            val hours = seconds / 3600
            val minutes = seconds % 3600 / 60
            val secs = seconds % 60
            return if (hours > 0) {
                String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, secs)
            } else {
                String.format(Locale.ROOT, "%02d:%02d", minutes, secs)
            }
        }

        internal fun yesOptionVisible(): Boolean = dialogueOptionVisible(YES)
    }
}

/** Answers yes to the instance confirmation, or presses space to move the dialogue on to it. */
@JvmSynthetic
suspend fun Script.confirmInstanceDialogue(): Boolean {
    if (InstanceSystem.yesOptionVisible()) {
        continueDialogueContaining("Yes")
        waitThenDelayUntil(1200L, 10_000L) { !isDialogOpen() }
        return true
    }
    if (isDialogOpen()) {
        clickKey(' ')
        waitThenDelayUntil(900L, 5_000L) { InstanceSystem.yesOptionVisible() || !isDialogOpen() }
        return true
    }
    return false
}

@JvmSynthetic
suspend fun Script.startOrRejoinInstance(): Boolean {
    if (confirmInstanceDialogue()) return true
    if (!InstanceSystem.isOpen()) return false
    val fired = if (InstanceSystem.hasOngoingInstance()) InstanceSystem.rejoinInstance() else InstanceSystem.startInstance()
    if (!fired) return false
    waitThenDelayUntil(1200L, 10_000L) { !InstanceSystem.isOpen() || isDialogOpen() }
    return true
}
