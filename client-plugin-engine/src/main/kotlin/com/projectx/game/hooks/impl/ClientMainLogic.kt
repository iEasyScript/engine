package com.projectx.game.hooks.impl

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.bootstrap.GameThread
import com.projectx.game.bootstrap.MainStateWatch
import com.projectx.game.cs2.CS2Executor
import com.projectx.game.highlight.HighlightTick
import com.projectx.game.farming.FarmingTracker
import com.projectx.game.invention.InventionComponentTracker
import com.projectx.game.invention.InventionXpTracker
import com.projectx.game.hooks.Hook
import com.projectx.game.hooks.HookManager
import com.projectx.game.hooks.Priority
import com.projectx.game.input.InputRecorder
import com.projectx.game.net.packetlog.PacketRecorder
import com.projectx.game.input.SyntheticInputShadow
import com.projectx.game.nxt.OFunctions
import com.projectx.mcp.MainLogicTickQueue
import com.projectx.puzzle.invention.InventionDiscoveryFeature
import com.projectx.script.ScriptExecutor
import com.projectx.scheduler.ScriptPlans
import com.projectx.store.RareDrops
import com.projectx.store.RunReports
import com.projectx.store.Entitlements
import com.projectx.traversal.MasterFarmerHat
import com.projectx.traversal.local.LocalNav
import com.projectx.ui.UIState
import com.projectx.ui.backend.rendering.UiFrameProducer
import com.projectx.game.collision.CollisionMap
import com.projectx.script.BlockingFibers
import java.lang.foreign.MemorySegment

object ClientMainLogic {
    @JvmStatic
    @Hook("CLIENT_MAINLOGIC", priority = Priority.LAST)
    fun clientMainLogicHook(clientBaseAddr: MemorySegment, unkByte: Byte) {
        GameThread.mark()
        // During teardown become a pure passthrough (no engine logic, no lock) so a frame landing
        // mid-shutdown can't run against half-torn state. Checked before taking Bootstrap.lock,
        // which the teardown holds while quiescing.
        if (Bootstrap.stopping) {
            HookManager.trampoline(::clientMainLogicHook.name).invoke(clientBaseAddr, 1.toByte())
            return
        }
        synchronized(Bootstrap.lock) {
            try {
                HookManager.rearmSlotHooks()
                MainLogicTickQueue.drain()
                MainStateWatch.tick()
                LocalNav.tick()
                CollisionMap.serveReads()
                ScriptExecutor.mainLogic()
                RunReports.tick()
                RareDrops.tick()
                Entitlements.tickLapsed()
                ScriptPlans.tick()
                MasterFarmerHat.tick()
                CS2Executor.mainLogicTick()
                InputRecorder.tickFlush()
                PacketRecorder.tickFlush()
                SyntheticInputShadow.tick()
            } catch (e: Throwable) {
                e.printStackTrace()
            }
            HookManager.trampoline(::clientMainLogicHook.name).invoke(clientBaseAddr, 1.toByte())
            // Run AFTER the engine's per-frame UpdateHighlight so our direct writes
            // to render_model+0x100..0x134 aren't immediately zeroed by its CATEGORY-path
            // fade-out branch.
            try {
                HighlightTick.tick(range = UIState.entityRange.value.coerceAtLeast(40))
                InventionDiscoveryFeature.tick(UIState.inventionDiscoverySolver.value)
                // Sample augmented-item XP on the main-logic thread (owns inventory memory); the
                // Skills tab reads the published snapshot. Isolated so a stale read can't skip build().
                try {
                    InventionXpTracker.tick()
                    InventionComponentTracker.tick()
                    FarmingTracker.tick()
                } catch (e: Throwable) {
                    e.printStackTrace()
                }
                // Build the next UI frame HERE, on the main-logic thread, after all tick state is
                // updated. Every render() can read live native state directly (no snapshotting) because
                // this thread owns that state and isn't mutating it concurrently. The render thread only
                // replays the published command buffer.
                UiFrameProducer.build()
            } catch (e: Throwable) {
                e.printStackTrace()
            }
        }
        if (Bootstrap.stopping) return
        try {
            BlockingFibers.runPending()
        } catch (e: Throwable) {
            e.printStackTrace()
        }
    }
}
