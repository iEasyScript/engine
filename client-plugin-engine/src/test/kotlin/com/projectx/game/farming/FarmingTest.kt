package com.projectx.game.farming

import com.projectx.game.farming.FarmingTracker.Status
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FarmingTest {
    private val names = mapOf(
        1 to "cactus_patch_weeds_2",
        2 to "cactus_patch_weeded",
        3 to "cactus_seedling",
        4 to "cactus_3",
        5 to "cactus_fullygrown",
        6 to "redberry_bush_berry_3",
        7 to "redberry_bush_berry_4",
        8 to "redberry_bush_claim_xp",
        9 to "cadavaberry_bush_3_diseased",
        10 to "cadavaberry_bush_fullygrown_dead",
    )
    private val transforms = intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 10)
    private val bush = PatchDef(7577, PatchCategory.BUSH)

    private fun row(value: Int) = FarmingTracker.rowFor(bush, transforms, value - 1, names::get)

    @Test
    fun `there are ten categories of 59 distinct patches`() {
        assertEquals(10, PatchCategory.entries.size)
        assertEquals(59, FarmingPatches.all.size)
        assertEquals(FarmingPatches.all.size, FarmingPatches.all.map { it.locId }.toSet().size)
        assertEquals(PatchCategory.entries, FarmingPatches.byCategory.keys.toList())
        assertEquals("Herb Patches", PatchCategory.HERB.plural)
    }

    @Test
    fun `patches are named by place, then by gameval, then by id`() {
        assertEquals("Falador", FarmingPatches.displayName(8150))
        assertEquals("Falador", PatchDef(8150, PatchCategory.HERB).name)
        assertEquals("Herb Wilderness", FarmingPatches.labelFromGameval("farming_herb_patch_wildy"))
        assertEquals("Allotment 9", FarmingPatches.labelFromGameval("farming_veg_patch_9"))
        assertEquals("Patch -5", FarmingPatches.displayName(-5))
    }

    @Test
    fun `growth stages read from the transform's loc name`() {
        assertEquals(Status.WEEDS, row(1).status)
        assertEquals("", row(1).produce)
        assertEquals(Status.EMPTY, row(2).status)
        assertEquals(Status.GROWING, row(3).status)
        assertEquals("Cactus", row(3).produce)
        assertEquals(Status.GROWING, row(4).status)
        assertEquals(Status.GROWN, row(5).status)
        assertEquals(Status.HARVESTED, row(8).status)
        assertEquals(Status.DISEASED, row(9).status)
        assertEquals(Status.DEAD, row(10).status)
        assertEquals(Status.EMPTY, FarmingTracker.statusOf(null))
    }

    @Test
    fun `produce is full once the next stage leaves the run`() {
        val producing = row(6)
        assertEquals(Status.PRODUCE, producing.status)
        assertEquals("Producing", producing.statusLabel)
        assertEquals("", producing.notifyKey)
        val full = row(7)
        assertEquals("Full produce - ready", full.statusLabel)
        assertEquals("fullproduce", full.notifyKey)
        assertEquals("Redberry Bush has full produce ready to pick.", FarmingTracker.notificationText(full))
        assertTrue(FarmingTracker.isFullProduce("redberry_bush_berry_4", null))
        assertFalse(FarmingTracker.isFullProduce("redberry_bush_berry_3", "redberry_bush_berry_4"))
    }

    @Test
    fun `a grown patch that needs a health check says so`() {
        val grown = row(5)
        assertEquals("Grown - check health", grown.statusLabel)
        assertEquals("grown", grown.notifyKey)
        assertEquals("Cactus has fully grown - check its health.", FarmingTracker.notificationText(grown))
    }

    @Test
    fun `a varbit value outside the transforms picks the last one`() {
        assertEquals(10, FarmingTracker.transformAt(transforms, 99))
        assertEquals(10, FarmingTracker.transformAt(transforms, -1))
        assertEquals(1, FarmingTracker.transformAt(transforms, 0))
    }

    @Test
    fun `only a change to a non-empty key after the first sighting notifies`() {
        val history = FarmingTracker.NotifyHistory()
        assertFalse(history.changed(1, "grown"))
        assertFalse(history.changed(1, "grown"))
        assertFalse(history.changed(1, ""))
        assertTrue(history.changed(1, "diseased"))
        history.clear()
        assertFalse(history.changed(1, "grown"))
        assertNull(FarmingTracker.notificationText(row(3)))
    }
}
