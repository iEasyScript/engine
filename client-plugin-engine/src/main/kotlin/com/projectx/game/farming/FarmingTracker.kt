package com.projectx.game.farming

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.memory.NativeAccess
import com.projectx.game.nxt.MainState
import com.projectx.script.api.timeLoggedInAt
import com.projectx.ui.UIState
import com.projectx.util.showNotification
import world.gregs.voidps.cache.Cache
import world.gregs.voidps.gameval.Gameval

/** Reads every farming patch's stage from the cache loc its varbit picks, and notifies when one needs attention. */
object FarmingTracker {
    private const val SCAN_INTERVAL_MS = 2_000L
    private const val LOGIN_GRACE_MS = 15_000L
    private const val GROWN = "grown"
    private const val DISEASED = "diseased"
    private const val FULL_PRODUCE = "fullproduce"

    private val trailingNumber = Regex("""\d+$""")
    private val stageNumber = Regex("""_\d+(_watered)?$""")
    private val stageSuffix = Regex(
        """(_seedling|_seed|_fullygrown.*|_diseased.*|_dead.*|_fruit_\d+|_berry_\d+|_spines_\d+|_\d+(_watered)?|_watered|_stump.*|_claim\w*|_picked.*)$""",
    )

    enum class Status(val label: String) {
        EMPTY("Empty"),
        WEEDS("Weeds"),
        GROWING("Growing"),
        GROWN("Grown"),
        PRODUCE("Produce"),
        DISEASED("Diseased"),
        DEAD("Dead"),
        HARVESTED("Harvested"),
        UNKNOWN("Unknown"),
    }

    data class Row(
        val locId: Int,
        val category: PatchCategory,
        val name: String,
        val produce: String,
        val status: Status,
        val statusLabel: String,
        val notifyKey: String,
    )

    @Volatile
    var rows: List<Row> = emptyList()
        private set

    private val history = NotifyHistory()
    private var lastScanAt: Long? = null

    fun reset() {
        history.clear()
        rows = emptyList()
    }

    fun tick() {
        if (!UIState.farmingTrackerEnabled.value || !loggedIn()) return
        val now = System.currentTimeMillis()
        lastScanAt?.let { if (now - it < SCAN_INTERVAL_MS) return }
        lastScanAt = now
        try {
            rows = scan(now)
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    private fun loggedIn() = NativeAccess.isAttached && Bootstrap.client.mainState == MainState.LOGGED_IN

    private fun scan(now: Long): List<Row> {
        val vars = Bootstrap.client.playerVarDomain
        val showSecondary = UIState.farmingShowSecondary.value
        val mayNotify = UIState.farmingNotificationsEnabled.value && now - timeLoggedInAt >= LOGIN_GRACE_MS
        return FarmingPatches.all.filter { it.category.primary || showSecondary }.mapNotNull { patch ->
            val loc = Cache.loc(patch.locId) ?: return@mapNotNull null
            val transforms = loc.transforms?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (loc.varbit == -1) return@mapNotNull null
            rowFor(patch, transforms, vars.getVarBit(loc.varbit), ::locName).also { notifyOnChange(it, mayNotify) }
        }
    }

    private fun locName(id: Int): String? = Gameval.loc(id)

    private fun notifyOnChange(row: Row, mayNotify: Boolean) {
        if (!history.changed(row.locId, row.notifyKey) || !mayNotify) return
        notificationText(row)?.let { showNotification("Farming - ${row.name}", it) }
    }

    internal fun rowFor(patch: PatchDef, transforms: IntArray, value: Int, locName: (Int) -> String?): Row {
        val name = childName(transforms, value, locName)
        val status = statusOf(name)
        val full = name != null && status == Status.PRODUCE && isFullProduce(name, childName(transforms, value + 1, locName))
        return Row(
            locId = patch.locId,
            category = patch.category,
            name = patch.name,
            produce = produceOf(name),
            status = status,
            statusLabel = statusLabel(status, patch.category, full),
            notifyKey = notifyKey(status, full),
        )
    }

    internal fun transformAt(transforms: IntArray, value: Int): Int =
        if (value in 0..transforms.size - 2) transforms[value] else transforms.last()

    private fun childName(transforms: IntArray, value: Int, locName: (Int) -> String?): String? =
        transformAt(transforms, value).takeIf { it > 0 }?.let(locName)

    internal fun statusOf(locName: String?): Status {
        val name = locName?.lowercase() ?: return Status.EMPTY
        return when {
            "dead" in name -> Status.DEAD
            "diseased" in name -> Status.DISEASED
            "weeds" in name -> Status.WEEDS
            name.endsWith("weeded") -> Status.EMPTY
            listOf("stump", "claim", "picked").any { it in name } -> Status.HARVESTED
            listOf("_fruit_", "_berry_", "_spines_").any { it in name } -> Status.PRODUCE
            name.endsWith("fullygrown") -> Status.GROWN
            "seedling" in name || name.endsWith("_seed") -> Status.GROWING
            "_watered" in name -> Status.GROWING
            stageNumber.containsMatchIn(name) -> Status.GROWING
            else -> Status.UNKNOWN
        }
    }

    /** A producing patch is full once the next stage is not the same run with its count one higher. */
    internal fun isFullProduce(name: String, nextName: String?): Boolean {
        val count = trailingNumber.find(name) ?: return true
        val run = name.substring(0, count.range.first)
        return nextName != run + (count.value.toInt() + 1)
    }

    internal fun produceOf(locName: String?): String {
        val name = locName ?: return ""
        if ("weed" in name || name.endsWith("weeded")) return ""
        val crop = stageSuffix.find(name)?.let { name.substring(0, it.range.first) } ?: name
        return crop.trim('_').split('_').filter { it.isNotEmpty() }
            .joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
    }

    private fun statusLabel(status: Status, category: PatchCategory, full: Boolean): String = when (status) {
        Status.GROWN -> if (category.checkHealth) "Grown - check health" else "Ready to harvest"
        Status.PRODUCE -> if (full) "Full produce - ready" else "Producing"
        else -> status.label
    }

    private fun notifyKey(status: Status, full: Boolean): String = when {
        status == Status.GROWN -> GROWN
        status == Status.DISEASED -> DISEASED
        status == Status.PRODUCE && full -> FULL_PRODUCE
        else -> ""
    }

    internal fun notificationText(row: Row): String? {
        val crop = if (row.produce.isNotBlank()) "${row.produce} " else ""
        return when (row.notifyKey) {
            GROWN -> if (row.category.checkHealth) "${crop}has fully grown - check its health." else "${crop}is fully grown and ready to harvest."
            DISEASED -> "${crop}has become diseased."
            FULL_PRODUCE -> "${crop}has full produce ready to pick."
            else -> null
        }
    }

    /** Remembers each patch's last notify key; only a change to a non-empty key after a first sighting counts. */
    internal class NotifyHistory {
        private val keys = HashMap<Int, String>()

        fun changed(locId: Int, key: String): Boolean {
            val previous = keys.put(locId, key)
            return previous != null && previous != key && key.isNotEmpty()
        }

        fun clear() = keys.clear()
    }
}
