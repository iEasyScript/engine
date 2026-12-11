package com.projectx.game.invention

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.items.Item
import com.projectx.game.memory.NativeAccess
import com.projectx.game.nxt.MainState
import com.projectx.script.api.getRealLevel
import com.projectx.ui.UIState
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import org.projectx.core.game.skill.Skill
import world.gregs.voidps.cache.Cache

/** Estimates the Invention XP per hour that augmented gear earns, assuming the player siphons it. */
object InventionXpTracker {
    const val ITEM_XP_VARBIT = 30212
    const val INV_LEVEL_FOR_L12 = 60

    private const val SCAN_INTERVAL_MS = 500L
    private const val BACKPACK = 93
    private const val WORN = 94
    private const val TIER_OVERRIDE_PARAM = 5679
    private const val CHARGED_VERSION_PARAM = 5527
    private const val CONTRAPTION_TYPE_PARAM = 5524
    private const val DEFAULT_TIER = 80
    private val WIELD_LEVEL_PARAMS = intArrayOf(750, 752, 754, 756, 758, 760)

    internal val LEVEL_THRESHOLDS = intArrayOf(
        0, 0, 1160, 2607, 5176, 8285, 11760, 15835, 21152, 28761, 40120,
        57095, 81960, 117397, 166496, 232755, 320080, 432785, 575592, 753631, 972440,
    )

    data class Row(
        val itemId: Int,
        val name: String,
        val tier: Int,
        val tierKnown: Boolean,
        val itemLevel: Int,
        val itemXp: Int,
        val itemXpPerHour: Int,
        val effectiveInvXpPerHour: Int,
    )

    internal data class Tier(val value: Int, val known: Boolean)

    @Volatile
    var rows: List<Row> = emptyList()
        private set

    @Volatile
    var assumedSiphonLevel: Int = 10
        private set

    @Volatile
    var inventionLevel: Int = 1
        private set

    val totalEffectiveInvXpPerHour: Int get() = session.effectiveInvXpPerHour(System.currentTimeMillis())

    val totalItemXpPerHour: Int get() = session.itemXpPerHour(System.currentTimeMillis())

    private val session = Session()
    private val tiers = ConcurrentHashMap<Int, Tier>()
    private var lastScanAt: Long? = null

    fun levelForXp(xp: Int): Int = (LEVEL_THRESHOLDS.lastIndex downTo 1).first { it == 1 || xp >= LEVEL_THRESHOLDS[it] }

    fun itemXpOf(item: Item): Int {
        val domain = item.varDomain ?: return 0
        val fromVarbit = readOrZero { domain.getVarBit(ITEM_XP_VARBIT) }
        return if (fromVarbit > 0) fromVarbit else readOrZero { domain.getVar(ITEM_XP_VARBIT) }
    }

    fun isAugmentedItem(item: Item): Boolean {
        if (item.varDomain == null) return false
        if (itemXpOf(item) > 0) return true
        return try {
            (Cache.obj(item.id)?.params?.get(CONTRAPTION_TYPE_PARAM) as? Int ?: 0) != 0
        } catch (_: Exception) {
            false
        }
    }

    fun reset() {
        session.reset()
        rows = emptyList()
    }

    fun tick() {
        if (!(UIState.inventionXpTrackerEnabled.value || UIState.xpOverlayEnabled.value) || !loggedIn()) return
        val now = System.currentTimeMillis()
        lastScanAt?.let { if (now - it < SCAN_INTERVAL_MS) return }
        lastScanAt = now
        try {
            scan(now)
        } catch (t: Throwable) {
            t.printStackTrace()
        }
    }

    private fun loggedIn() = NativeAccess.isAttached && Bootstrap.client.mainState == MainState.LOGGED_IN

    private fun scan(now: Long) {
        val level = getRealLevel(Skill.INVENTION)
        inventionLevel = level
        assumedSiphonLevel = if (level >= INV_LEVEL_FOR_L12) 12 else 10
        val manager = Bootstrap.client.inventoryManager
        val scanned = ArrayList<Row>()
        for (inv in intArrayOf(BACKPACK, WORN)) {
            if (!manager.exists(inv)) continue
            for (item in manager.getWithInterface(inv, -1, -1)) {
                rowFor(inv, item, now)?.let(scanned::add)
            }
        }
        session.endScan(now, scanned.isNotEmpty())
        rows = scanned.sortedByDescending { it.effectiveInvXpPerHour }
    }

    private fun rowFor(inv: Int, item: Item, now: Long): Row? {
        val domain = item.varDomain ?: return null
        if (!domain.isValid) return null
        val xp = itemXpOf(item)
        if (xp < 0 || !isAugmentedItem(item)) return null
        val tier = tierOf(item.id)
        val tracked = session.observe(Session.Key(inv, item.slot.slotId, item.id), xp, ratio(assumedSiphonLevel, tier.value), now)
        return Row(
            itemId = item.id,
            name = nameOf(item),
            tier = tier.value,
            tierKnown = tier.known,
            itemLevel = levelForXp(xp),
            itemXp = xp,
            itemXpPerHour = perHour(tracked.gainedItemXp.toDouble(), tracked.firstSeen, now),
            effectiveInvXpPerHour = perHour(tracked.gainedInvXp, tracked.firstSeen, now),
        )
    }

    private fun nameOf(item: Item): String = try {
        item.name
    } catch (_: Exception) {
        "item ${item.id}"
    }

    private fun tierOf(itemId: Int): Tier = tiers.computeIfAbsent(itemId) { id ->
        try {
            tierFrom(id) { Cache.obj(it)?.params }
        } catch (_: Exception) {
            Tier(DEFAULT_TIER, false)
        }
    }

    internal fun tierFrom(itemId: Int, paramsOf: (Int) -> Map<Int, Any>?): Tier {
        val visited = HashSet<Int>()
        var id = itemId
        while (visited.add(id)) {
            val params = paramsOf(id).orEmpty()
            val tier = (params[TIER_OVERRIDE_PARAM] as? Int)?.takeIf { it > 0 }
                ?: WIELD_LEVEL_PARAMS.maxOf { params[it] as? Int ?: 0 }
            if (tier > 0) return Tier(tier, true)
            id = (params[CHARGED_VERSION_PARAM] as? Int)?.takeIf { it > 0 } ?: break
        }
        return Tier(DEFAULT_TIER, false)
    }

    internal fun ratio(siphonLevel: Int, tier: Int): Double {
        val siphonXp = if (siphonLevel >= 12) 540_000.0 else 270_000.0
        val multiplier = max(0.1, 1 + 0.015 * (tier - DEFAULT_TIER))
        return siphonXp * multiplier / LEVEL_THRESHOLDS[if (siphonLevel >= 12) 12 else 10]
    }

    internal fun perHour(total: Double, startMillis: Long?, nowMillis: Long): Int {
        if (startMillis == null) return 0
        val elapsed = nowMillis - startMillis
        if (elapsed < 1_000L) return 0
        val rate = total / (elapsed / 3_600_000.0)
        return rate.coerceIn(0.0, Int.MAX_VALUE.toDouble()).toInt()
    }

    private inline fun readOrZero(read: () -> Int): Int = try {
        read()
    } catch (_: Exception) {
        0
    }

    internal class Session(private val forgetAfterMillis: Long = 60_000L) {
        data class Key(val inventory: Int, val slot: Int, val itemId: Int)

        class Tracked(var lastXp: Int, val firstSeen: Long) {
            var lastSeen: Long = firstSeen
            var gainedItemXp: Long = 0
            var gainedInvXp: Double = 0.0
        }

        private val items = HashMap<Key, Tracked>()
        private val seenThisScan = HashSet<Key>()
        @Volatile private var start: Long? = null
        @Volatile private var totalItemXp: Long = 0
        @Volatile private var totalInvXp: Double = 0.0

        fun observe(key: Key, xp: Int, ratio: Double, now: Long): Tracked {
            val tracked = items.getOrPut(key) { Tracked(xp, now) }
            val increase = xp - tracked.lastXp
            if (increase > 0) {
                tracked.gainedItemXp += increase
                tracked.gainedInvXp += increase * ratio
                totalItemXp += increase
                totalInvXp += increase * ratio
                if (start == null) start = now
            }
            tracked.lastXp = xp
            tracked.lastSeen = now
            seenThisScan += key
            return tracked
        }

        fun endScan(now: Long, anyRows: Boolean) {
            if (start == null && anyRows) start = now
            items.entries.removeIf { (key, tracked) -> key !in seenThisScan && now - tracked.lastSeen > forgetAfterMillis }
            seenThisScan.clear()
        }

        fun itemXpPerHour(now: Long): Int = perHour(totalItemXp.toDouble(), start, now)

        fun effectiveInvXpPerHour(now: Long): Int = perHour(totalInvXp, start, now)

        fun reset() {
            items.clear()
            seenThisScan.clear()
            start = null
            totalItemXp = 0
            totalInvXp = 0.0
        }
    }
}
