package com.projectx.game.items

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ItemOptionsTest {
    @Test
    fun `backpack ops map from the definition index to the component option`() {
        assertEquals(listOf(1, 2, 3, 7, 8), (0..4).map { Item.inventoryOptionFor(it) })
        assertNull(Item.inventoryOptionFor(5))
        assertNull(Item.inventoryOptionFor(-1))
    }

    @Test
    fun `worn ops sit two after their definition index`() {
        assertEquals(2, Item.wornOptionFor(0))
        assertEquals(6, Item.wornOptionFor(4))
    }

    @Test
    fun `bank withdraw names map to their options and others fall back`() {
        val expected = mapOf(
            "Withdraw-1" to 1, "Withdraw-5" to 3, "Withdraw-10" to 4,
            "Withdraw-All" to 7, "Withdraw-X" to 6, "Withdraw-Placeholder" to 8,
        )
        for ((name, option) in expected) assertEquals(option, Item.bankOptionFor(name))
        assertNull(Item.bankOptionFor("withdraw-1"))
    }

    @Test
    fun `items compare by slot identity`() {
        assertFalse(Item(5) == Item(5))
        val item = Item(5)
        assertEquals(item, item.copy())
    }

    @Test
    fun `recipe ingredients read type, amount and enum params in order`() {
        val params = mapOf(
            2655 to 1511, 2665 to 5,
            2656 to 314,
            2667 to 3, 2677 to 900,
            2668 to 2, 2678 to 901,
        )
        val enums = mapOf(900 to mapOf(2657 to 1513))
        val materials = materialsFrom({ params[it] ?: -1 }) { enumId, key -> enums[enumId]?.get(key) }
        assertEquals(listOf(1511 to 5, 314 to 1, 1513 to 3), materials.map { it.id to it.amount })
        assertEquals(-1, materials.first().slot.slotId)
        assertNull(materials.first().varDomain)
    }

    @Test
    fun `an ingredient walk that fails keeps what it found`() {
        val materials = materialsFrom({ if (it == 2656) error("bad param") else if (it == 2655) 1511 else -1 }) { _, _ -> null }
        assertEquals(listOf(1511), materials.map { it.id })
    }
}
