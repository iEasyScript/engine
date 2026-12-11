package com.projectx.game.interfaces

import com.projectx.game.nxt.DoActionOpcode
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import org.projectx.core.game.combat.CombatIds
import org.projectx.core.game.combat.VarReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InterfacesTest {
    @Test
    fun `every action bar resolves 14 icons by gameval name`() {
        assertEquals((1..5).toList(), actionbarSlots.keys.toList())
        for (bar in actionbarSlots.values) {
            assertEquals((1..14).toList(), bar.keys.toList())
            assertTrue(bar.values.all { it.interfaceId > 0 && it.componentId >= 0 })
        }
    }

    @Test
    fun `action bar items come back in walk order`() {
        val varps = object : VarReader {
            override fun getVar(id: Int): Int = 4151
            override fun getVarBit(id: Int): Int = if (id == CombatIds.CURRENT_BAR) 1 else 0
        }
        val icons = (1..14).associateWith { IFSlot(1430, 100 + it) }
        val visited = ArrayList<IFSlot>()
        walkActionBars(varps, mapOf(1 to icons)) { resolved, slot ->
            assertTrue(resolved.isItem)
            assertEquals(4151, resolved.obj)
            visited += slot
        }
        assertEquals(icons.values.toList(), visited)
    }

    @Test
    fun `a bank window match wins over the container fallback, which uses the container's slot`() {
        val window = listOf(0 to 995, 1 to 1511)
        val container = listOf(0 to 995, 1 to 1511, 412 to 4151)
        assertEquals(1, Bank.bankItemSlot(window, container) { it == 1511 })
        assertEquals(412, Bank.bankItemSlot(window, container) { it == 4151 })
        assertNull(Bank.bankItemSlot(window, container) { it == 1 })
    }

    @Test
    fun `an interface slot hashes interface and component`() {
        assertEquals(0x05C10005, IFSlot(1473, 5).hash)
        assertEquals("IFSlot(1473:5 slot 2)", IFSlot(1473, 5, 2).toString())
        val slot = IFSlot(1188, 1)
        assertTrue(slot == slot)
        assertFalse(IFSlot(1188, 1) == IFSlot(1188, 1))
    }

    @Test
    fun `options six and up use the six-plus component action`() {
        assertEquals(DoActionOpcode.COMPONENT, componentOpcodeFor(1))
        assertEquals(DoActionOpcode.COMPONENT, componentOpcodeFor(5))
        assertEquals(DoActionOpcode.COMPONENT_SIXPLUS, componentOpcodeFor(6))
        assertEquals(DoActionOpcode.COMPONENT_SIXPLUS, componentOpcodeFor(10))
    }

    @Test
    fun `a container slot finds its child at its index, else the first that holds it`() {
        val children = listOf(0, 1, 5, 3)
        assertEquals(1, slotChild(children, 1) { it })
        assertEquals(3, slotChild(children, 3) { it })
        assertNull(slotChild(children, 9) { it })
    }

    @Test
    fun `a slot that is not on screen fires nothing and says so`() {
        val printed = capture {
            assertFalse(IFSlot(-1, 5, 3).click(2))
            assertFalse(IFSlot(-1, 5).select())
        }
        assertTrue("SKIPPED SYNTHETIC COMPONENT -1:5 slot 3: not on screen" in printed, printed)
        assertTrue("SKIPPED SYNTHETIC SELECT_COMPONENT -1:5 slot -1: not on screen" in printed, printed)
        assertFalse(IFSlot(1473, 5).click(-1))
    }

    @Test
    fun `instance time follows the reference vectors`() {
        val vectors = listOf(
            listOf(0, 0, 0, 0) to 0L,
            listOf(1, 0, 0, 0) to 60_000L,
            listOf(1, 1500, 0, 0) to 30_000L,
            listOf(3, 1500, 10, 0) to 149_800L,
            listOf(2, 2999, 0, 0) to 60_020L,
            listOf(1, 3000, 0, 0) to 60_000L,
            listOf(1, 1500, 7, 60) to 29_800L,
            listOf(1, 1500, -7, 0) to 30_140L,
            listOf(1, 2990, 49, 0) to 0L,
            listOf(5, 100, 120, 75) to 297_500L,
        )
        for ((input, expected) in vectors) {
            val (minutesLeft, timer, offset, elapsed) = input
            assertEquals(expected, InstanceSystem.timeRemainingMs(1_000 + minutesLeft, 1_000, timer, offset, elapsed), "$input")
        }
        assertEquals(0L, InstanceSystem.timeRemainingMs(10, 20, 0, 0, 0))
    }

    @Test
    fun `instance time formats as minutes or hours`() {
        assertEquals("00:00", InstanceSystem.formatRemaining(0))
        assertEquals("01:02:05", InstanceSystem.formatRemaining(3_725_000))
        assertEquals("01:05", InstanceSystem.formatRemaining(65_000))
    }

    @Test
    fun `instance details default the numbers that do not parse`() {
        val details = InstanceSystem.detailsOf("Kerapac", "40,000", "?", "", "Fast", "Off")
        assertEquals(InstanceDetails("Kerapac", "40,000", 1, 3, "Fast", "Off"), details)
        assertEquals(5, InstanceSystem.detailsOf("", "", " 5 ", "100", "", "").maxPlayers)
        assertEquals(100, InstanceSystem.detailsOf("", "", " 5 ", "100", "", "").minCombat)
    }

    private fun capture(block: () -> Unit): String {
        val original = System.out
        val buffer = ByteArrayOutputStream()
        System.setOut(PrintStream(buffer, true))
        try {
            block()
        } finally {
            System.setOut(original)
        }
        return buffer.toString()
    }
}
