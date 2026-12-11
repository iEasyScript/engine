package com.projectx.scheduler

import com.projectx.script.Script
import com.projectx.script.api.bankOpen
import com.projectx.script.api.equipment
import com.projectx.script.api.inventory
import com.projectx.script.api.loadBankPresetPaged
import com.projectx.script.api.login
import com.projectx.script.api.logout
import com.projectx.script.api.openNearestBank
import com.projectx.util.gaussian

/** How an engine job a plan ran ended: [failure] is null when it did what it was for. */
internal data class TaskOutcome(val failure: String?)

/**
 * A job the plan runs itself between scripts. It is ticked by [ScriptPlans] rather than started through the
 * executor, so the store's start checks, which are for the player's own scripts, never hold it up.
 */
internal abstract class PlanTask : Script() {
    @Volatile
    var outcome: TaskOutcome? = null
        private set

    /** Null once done, otherwise why it could not be. */
    protected abstract suspend fun perform(): String?

    final override suspend fun loop() {
        // A task failing must end the task, not the plan or the client, so its throw becomes its failure.
        val failure = try {
            perform()
        } catch (e: Exception) {
            "${e::class.java.simpleName}: ${e.message}"
        }
        outcome = TaskOutcome(failure)
        stop()
    }

    override fun onStart() = Unit
    override fun onStop() = Unit
}

/** Leaves the game for the lobby. */
internal class LogOutTask : PlanTask() {
    override suspend fun perform(): String? = if (logout()) null else "the game would not go back to the lobby"
}

/** Enters the game from the lobby. */
internal class LogInTask : PlanTask() {
    override suspend fun perform(): String? = if (login()) null else "the lobby's Play button did not get into the game"
}

/** Walks to the nearest bank and loads bank preset [preset], for the script that comes next. */
internal class PresetTask(private val preset: Int) : PlanTask() {
    override suspend fun perform(): String? {
        repeat(ATTEMPTS) {
            if (!openNearestBank()) return@repeat
            val before = carried()
            if (loadBankPresetPaged(preset)) {
                delayUntil(gaussian(4500L, 600L)) { !bankOpen || carried() != before }
                return null
            }
            delay(600, 200)
        }
        return if (bankOpen) "bank preset $preset could not be loaded" else "no bank could be reached to load preset $preset"
    }

    private fun carried() = inventory.map { it.id to it.amount } + equipment.map { it.id }

    private companion object {
        const val ATTEMPTS = 2
    }
}
