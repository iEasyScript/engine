package com.projectx.mcp.tools

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Cs2ToolsTest {
    private val lines = (1..10).map { "line $it" }

    @Test
    fun `head wins over tail which wins over a range`() {
        assertEquals(lines.take(2), Cs2Tools.slice(lines, 2, 3, "4-5"))
        assertEquals(lines.takeLast(3), Cs2Tools.slice(lines, null, 3, "4-5"))
        assertEquals(listOf("line 4", "line 5"), Cs2Tools.slice(lines, null, null, "4-5"))
        assertEquals(lines, Cs2Tools.slice(lines, null, null, null))
    }

    @Test
    fun `malformed range ends default to the first and last line`() {
        assertEquals(lines.drop(7), Cs2Tools.slice(lines, null, null, "8-"))
        assertEquals(lines.take(3), Cs2Tools.slice(lines, null, null, "x-3"))
        assertEquals(lines.drop(8), Cs2Tools.slice(lines, null, null, "9-500"))
    }

    @Test
    fun `a range starting past the end is refused`() {
        assertFailsWith<BadRequest> { Cs2Tools.slice(lines, null, null, "11-12") }
    }

    @Test
    fun `the opcode table skips comments, short rows and junk`() {
        val rows = Cs2Tools.parseOpcodeTable(
            listOf("# opcode | hex | addr | name", "", "0 | 0x0000 | 0x1a2b | push_constant_int", "1 | 0x0001 | 3c4d | push_var", "2 | 0x0002", "x | 0x3 | 10 | bad"),
        )
        assertEquals(listOf(Cs2Tools.OpcodeRow(0, "0x0000", 0x1a2b, "push_constant_int"), Cs2Tools.OpcodeRow(1, "0x0001", 0x3c4d, "push_var")), rows)
    }

    private fun matches(kind: String, id: Int, line: String, gameval: String? = null) = Cs2Tools.callerPatterns(kind, id, gameval).any { it.containsMatchIn(line) }

    @Test
    fun `caller patterns match every kind by raw id`() {
        assertTrue(matches("varbit", 123, "if (varbit_123 == 1)"))
        assertTrue(matches("varbit", 123, "getvarbit(123)"))
        assertFalse(matches("varbit", 123, "getvarbit(1234)"))
        assertTrue(matches("varp", 77, "x = varplayer_77;"))
        assertTrue(matches("varp", 77, "setvar(77, 1)"))
        assertTrue(matches("interface", 1477, "if_settext(\"x\", 1477, 3)"))
        assertTrue(matches("interface", 1477, "interface_1477"))
        assertTrue(matches("script", 4500, "gosub(4500, a)"))
        assertTrue(matches("script", 4500, "~script4500"))
        assertTrue(matches("enum", 9, "enum_getoutputvalue(9, k)"))
        assertTrue(matches("struct", 55, "struct_getparam(55, p)"))
        assertTrue(matches("struct", 55, "getparam(p, 55)"))
        assertTrue(matches("dbrow", 8, "dbrow_getfield(8, 0, 0)"))
        assertTrue(matches("dbrow", 8, "8 as dbrow"))
    }

    @Test
    fun `caller patterns match our decompiler's gameval names`() {
        assertTrue(matches("varbit", 123, "if (%quest_points_shown == 1)", "quest_points_shown"))
        assertFalse(matches("varbit", 123, "if (%quest_points_shown_old == 1)", "quest_points_shown"))
        assertTrue(matches("varbit", 123, "varbitId(123)"))
    }

    @Test
    fun `an unknown caller kind is a bad request`() {
        assertFailsWith<BadRequest> { Cs2Tools.callerPatterns("loc", 1, null) }
    }

    @Test
    fun `search reports lines with context and stops at the limit`() {
        val directory = Files.createTempDirectory("cs2-dump").toFile()
        try {
            File(directory, "clientscript-10.ts").writeText("a\nfind me\nb\nc\nfind me too\n")
            File(directory, "clientscript-11.ts").writeText("nothing here\n")
            File(directory, "notes.txt").writeText("find me\n")
            val files = Cs2Tools.scriptFiles(directory).sortedBy { it.name }
            assertEquals(2, files.size)
            val hits = Cs2Tools.search(files, Regex("find me"), 1, 1, 10)
            assertEquals(2, hits.size)
            assertEquals(10, hits[0].scriptId)
            assertEquals(2, hits[0].line)
            assertEquals(listOf("a"), hits[0].before)
            assertEquals(listOf("b"), hits[0].after)
            assertEquals(1, Cs2Tools.search(files, Regex("find me"), 0, 0, 1).size)
            assertEquals(10, Cs2Tools.scriptIdOf(Cs2Tools.scriptFile(directory, 10)))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `the dump directory candidates start with the environment override`() {
        val candidates = Cs2Tools.dumpCandidates("/dumps", "/work/engine")
        assertEquals(listOf(File("/dumps"), File("/work/engine", "cs2-dump"), File("/work", "cs2-dump")), candidates)
        assertEquals(2, Cs2Tools.dumpCandidates(" ", "/work/engine").size)
    }
}
