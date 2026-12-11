package com.projectx.mcp.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContentToolsTest {
    enum class Shape { ROUND, SQUARE }

    class Inner(val level: Int = 3, val empty: String = "")

    open class Base(val name: String = "Goblin")

    class Decoded(
        val id: Int = 12,
        val unset: Int = -1,
        val zero: Int = 0,
        val flag: Boolean = false,
        val ratio: Double = 0.0,
        val data: ByteArray = ByteArray(5),
        val ops: Array<String?> = arrayOf("Attack", null),
        val params: Map<Int, Any> = mapOf(1 to "x", 2 to 7),
        val shape: Shape = Shape.SQUARE,
        val inner: Inner = Inner(),
        val none: List<Int> = emptyList(),
    ) : Base()

    class Loop {
        val self: Loop get() = this
        val value: Int = 4
    }

    @Test
    fun `defaults are trimmed unless verbose`() {
        val fields = ContentTools.reflect(Decoded(), verbose = false).jsonObject
        assertEquals(setOf("id", "data", "ops", "params", "shape", "inner", "name"), fields.keys)
        val verbose = ContentTools.reflect(Decoded(), verbose = true).jsonObject
        assertTrue(verbose.keys.containsAll(listOf("unset", "zero", "flag", "ratio", "none")))
        assertEquals(JsonPrimitive(-1), verbose["unset"])
    }

    @Test
    fun `values convert by kind`() {
        val fields = ContentTools.reflect(Decoded(), verbose = false).jsonObject
        assertEquals(JsonPrimitive("ByteArray(5)"), fields["data"])
        assertEquals(JsonArray(listOf(JsonPrimitive("Attack"), JsonNull)), fields["ops"])
        assertEquals(JsonObject(mapOf("1" to JsonPrimitive("x"), "2" to JsonPrimitive(7))), fields["params"])
        assertEquals(JsonPrimitive("SQUARE"), fields["shape"])
        assertEquals(JsonObject(mapOf("level" to JsonPrimitive(3))), fields["inner"])
    }

    @Test
    fun `inherited properties such as name are read`() {
        assertEquals("Goblin", ContentTools.nameOf(Decoded()))
        assertNull(ContentTools.nameOf(Inner()))
    }

    @Test
    fun `a cycle is cut instead of recursing forever`() {
        val fields = ContentTools.reflect(Loop(), verbose = false).jsonObject
        assertEquals(JsonPrimitive(4), fields["value"])
        assertTrue((fields["self"] as JsonPrimitive).content.startsWith("(unserializable"))
    }

    @Test
    fun `default detection`() {
        listOf(JsonNull, JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive(0.0), JsonPrimitive(false), JsonPrimitive(""), JsonArray(emptyList()), JsonObject(emptyMap()))
            .forEach { assertTrue(ContentTools.isDefault(it), it.toString()) }
        listOf(JsonPrimitive(1), JsonPrimitive("0"), JsonPrimitive(true)).forEach { assertFalse(ContentTools.isDefault(it), it.toString()) }
    }

    @Test
    fun `kinds are case-insensitive and unknown kinds are refused`() {
        assertEquals(ContentTools.KINDS.getValue("npc"), ContentTools.kindOf("NPC"))
        assertFailsWith<BadRequest> { ContentTools.kindOf("spaceship") }
        val expected = setOf(
            "npc", "item", "obj", "loc", "enum", "struct", "param", "varbit", "seq", "bas", "inv", "quest", "varp", "varc",
            "varnpc", "varclan", "varclansetting", "vargroup", "achievement", "dbrow", "dbtable", "dbtableindex",
        )
        assertEquals(expected, ContentTools.KINDS.keys)
        assertNull(ContentTools.KINDS.getValue("dbrow").count)
        assertNull(ContentTools.KINDS.getValue("dbtable").count)
    }
}
