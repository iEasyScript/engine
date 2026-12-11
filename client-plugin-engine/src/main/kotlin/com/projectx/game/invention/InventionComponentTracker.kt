package com.projectx.game.invention

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.memory.NativeAccess
import com.projectx.game.nxt.MainState
import com.projectx.script.api.timeLoggedInAt
import com.projectx.ui.UIState
import world.gregs.voidps.gameval.Gameval

/** Counts the Invention materials gained this session, from the player varps that hold each material's stock. */
object InventionComponentTracker {
    private const val SCAN_INTERVAL_MS = 500L
    private const val MATERIAL_PREFIX = "invent_material_"

    data class Row(val varpId: Int, val name: String, val count: Int, val gained: Int, val perHour: Int)

    @Volatile
    var rows: List<Row> = emptyList()
        private set

    val totalPerHour: Int
        get() = rows.sumOf { it.perHour.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    internal class Material(val varpId: Int, val name: String)

    internal val materials: List<Material> by lazy { materialsFrom(Gameval.entries(Gameval.VAR_PLAYER)) }

    private val counter = MaterialCounter()
    private var lastScanAt: Long? = null

    fun reset() {
        counter.reset()
        rows = emptyList()
    }

    fun tick() {
        if (!UIState.inventionComponentTrackerEnabled.value || !loggedIn()) return
        val now = System.currentTimeMillis()
        lastScanAt?.let { if (now - it < SCAN_INTERVAL_MS) return }
        lastScanAt = now
        try {
            val vars = Bootstrap.client.playerVarDomain
            rows = counter.scan(materials, now, now - timeLoggedInAt) { vars.getVar(it) }
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    private fun loggedIn() = NativeAccess.isAttached && Bootstrap.client.mainState == MainState.LOGGED_IN

    internal fun materialsFrom(varps: Map<Int, String>): List<Material> = varps
        .filterValues { it.startsWith(MATERIAL_PREFIX) }
        .map { (id, name) -> Material(id, displayName(name.removePrefix(MATERIAL_PREFIX))) }
        .sortedBy { it.name }

    private fun displayName(rest: String) = rest.split('_').joinToString(" ") { token -> token.replaceFirstChar { it.uppercaseChar() } }

    internal class MaterialCounter(private val loginGraceMillis: Long = 15_000L) {
        private class Progress(var last: Int, var gained: Int = 0, var gainStart: Long? = null)

        private val progress = HashMap<Int, Progress>()

        fun reset() = progress.clear()

        fun scan(materials: List<Material>, now: Long, sinceLogin: Long, countOf: (Int) -> Int): List<Row> {
            val settling = sinceLogin < loginGraceMillis
            return materials.mapNotNull { material ->
                val count = countOf(material.varpId)
                val state = progress.getOrPut(material.varpId) { Progress(count) }
                val increase = count - state.last
                if (!settling && increase > 0) {
                    state.gained += increase
                    if (state.gainStart == null) state.gainStart = now
                }
                state.last = count
                state.gainStart?.takeIf { state.gained > 0 }?.let { start ->
                    Row(material.varpId, material.name, count, state.gained, InventionXpTracker.perHour(state.gained.toDouble(), start, now))
                }
            }.sortedByDescending { it.perHour }
        }
    }
}
