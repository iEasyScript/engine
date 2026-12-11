package com.projectx.game.invention

import com.projectx.game.invention.InventionComponentTracker.Material
import com.projectx.game.invention.InventionComponentTracker.MaterialCounter
import com.projectx.game.invention.InventionXpTracker.Session
import com.projectx.game.invention.InventionXpTracker.Tier
import com.projectx.game.items.Item
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InventionTest {
    private val hour = 3_600_000L

    @Test
    fun `item level follows the client's thresholds`() {
        val cases = mapOf(0 to 1, -5 to 1, 1159 to 1, 1160 to 2, 40120 to 10, 972440 to 20, 1_000_000_000 to 20)
        for ((xp, level) in cases) assertEquals(level, InventionXpTracker.levelForXp(xp), "xp $xp")
    }

    @Test
    fun `siphon ratio scales with level and tier`() {
        assertEquals(6.7298, InventionXpTracker.ratio(10, 80), 1e-4)
        assertEquals(540_000 * 1.18 / 81_960, InventionXpTracker.ratio(12, 92), 1e-9)
        assertEquals(270_000 * 0.1 / 40_120, InventionXpTracker.ratio(10, 1), 1e-9)
    }

    @Test
    fun `tier comes from the override, then wield levels, then the charged version`() {
        val params = mapOf<Int, Map<Int, Any>>(
            1 to mapOf(5679 to 90, 750 to 70),
            2 to mapOf(750 to 70, 756 to 75),
            3 to mapOf(5527 to 2),
            4 to mapOf(5679 to 0),
            5 to mapOf(5527 to 5),
        )
        assertEquals(Tier(90, true), InventionXpTracker.tierFrom(1, params::get))
        assertEquals(Tier(75, true), InventionXpTracker.tierFrom(2, params::get))
        assertEquals(Tier(75, true), InventionXpTracker.tierFrom(3, params::get))
        assertEquals(Tier(80, false), InventionXpTracker.tierFrom(4, params::get))
        assertEquals(Tier(80, false), InventionXpTracker.tierFrom(5, params::get))
        assertEquals(Tier(80, false), InventionXpTracker.tierFrom(99, params::get))
    }

    @Test
    fun `per hour is zero under a second and clamped`() {
        assertEquals(0, InventionXpTracker.perHour(500.0, null, 10_000))
        assertEquals(0, InventionXpTracker.perHour(500.0, 10_000, 10_999))
        assertEquals(1_000, InventionXpTracker.perHour(500.0, 0, hour / 2))
        assertEquals(Int.MAX_VALUE, InventionXpTracker.perHour(1e15, 0, 1_000))
        assertEquals(0, InventionXpTracker.perHour(-5.0, 0, hour))
    }

    @Test
    fun `an item without a var domain earns no item xp`() {
        assertEquals(0, InventionXpTracker.itemXpOf(Item(4151)))
        assertEquals(false, InventionXpTracker.isAugmentedItem(Item(4151)))
    }

    @Test
    fun `item xp gains accumulate from the first sighting`() {
        val session = Session()
        val key = Session.Key(93, 0, 4151)
        session.observe(key, 1_000, 2.0, 0)
        assertEquals(0, session.itemXpPerHour(hour))
        val tracked = session.observe(key, 1_600, 2.0, hour / 2)
        assertEquals(600L, tracked.gainedItemXp)
        assertEquals(1_200.0, tracked.gainedInvXp)
        session.endScan(hour / 2, anyRows = true)
        assertEquals(1_200, session.itemXpPerHour(hour))
        assertEquals(2_400, session.effectiveInvXpPerHour(hour))
        session.observe(key, 1_500, 2.0, hour)
        assertEquals(600L, session.observe(key, 1_500, 2.0, hour).gainedItemXp)
        session.reset()
        assertEquals(0, session.itemXpPerHour(2 * hour))
    }

    @Test
    fun `items unseen for a minute are forgotten`() {
        val session = Session(forgetAfterMillis = 60_000)
        val key = Session.Key(94, 3, 1)
        session.observe(key, 10, 1.0, 0)
        session.endScan(0, anyRows = true)
        session.endScan(60_001, anyRows = false)
        assertEquals(0L, session.observe(key, 50, 1.0, 60_002).gainedItemXp)
    }

    @Test
    fun `materials come from the invent_material varps, named and sorted`() {
        val materials = InventionComponentTracker.materialsFrom(
            mapOf(5997 to "invent_material_junk", 6000 to "invent_material_simple_parts", 1 to "quest_points"),
        )
        assertEquals(listOf("Junk", "Simple Parts"), materials.map { it.name })
        assertEquals(listOf(5997, 6000), materials.map { it.varpId })
        assertTrue(InventionComponentTracker.materials.size > 50)
    }

    @Test
    fun `material counts gain only after the baseline and outside the login window`() {
        val materials = listOf(Material(1, "Junk"), Material(2, "Simple Parts"))
        val counts = mutableMapOf(1 to 100, 2 to 50)
        val counter = MaterialCounter(loginGraceMillis = 15_000)
        assertTrue(counter.scan(materials, 0, 20_000, counts::getValue).isEmpty())

        counts[1] = 400
        assertTrue(counter.scan(materials, 1_000, 5_000, counts::getValue).isEmpty())

        counts[1] = 300
        assertTrue(counter.scan(materials, 2_000, 30_000, counts::getValue).isEmpty())

        counts[1] = 310
        counts[2] = 90
        counter.scan(materials, 3_000, 30_000, counts::getValue)
        val rows = counter.scan(materials, 3_000 + hour, 30_000, counts::getValue)
        assertEquals(listOf("Simple Parts", "Junk"), rows.map { it.name })
        assertEquals(listOf(40, 10), rows.map { it.gained })
        assertEquals(listOf(40, 10), rows.map { it.perHour })

        counter.reset()
        assertTrue(counter.scan(materials, 4_000 + hour, 30_000, counts::getValue).isEmpty())
    }
}
