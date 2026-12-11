package com.projectx.mcp.tools

import com.projectx.game.cs2.CS2Executor
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ActionToolsTest {
    @Test
    fun `strings, ints and longs coerce by their JSON form`() {
        val args = buildJsonArray {
            add(JsonPrimitive("hello"))
            add(JsonPrimitive(7))
            add(JsonPrimitive(Int.MAX_VALUE.toLong() + 1))
            add(JsonPrimitive(Int.MIN_VALUE))
        }
        assertEquals(listOf("hello", 7, Int.MAX_VALUE.toLong() + 1, Int.MIN_VALUE), ActionTools.coerceArgs(args))
        assertEquals(emptyList(), ActionTools.coerceArgs(null))
    }

    @Test
    fun `typed objects pick their type`() {
        val args = buildJsonArray {
            add(buildJsonObject { put("type", "long"); put("value", "5") })
            add(buildJsonObject { put("type", "INT"); put("value", 6) })
            add(buildJsonObject { put("type", "string"); put("value", "12") })
        }
        assertEquals(listOf(5L, 6, "12"), ActionTools.coerceArgs(args))
    }

    @Test
    fun `fractions, booleans, nulls, arrays and bad typed objects are refused`() {
        val bad = listOf(
            JsonPrimitive(1.5), JsonPrimitive(true), JsonNull, JsonArray(emptyList()),
            buildJsonObject { put("type", "float"); put("value", "1") },
            buildJsonObject { put("type", "int") },
            buildJsonObject { put("type", "int"); put("value", "x") },
        )
        for (element in bad) assertFailsWith<BadRequest>(element.toString()) { ActionTools.coerceArgs(JsonArray(listOf(element))) }
    }

    @Test
    fun `more than the executor's argument limit is refused`() {
        val args = JsonArray(List(CS2Executor.MAX_ARGS + 1) { JsonPrimitive(it) })
        assertFailsWith<BadRequest> { ActionTools.coerceArgs(args) }
        assertEquals(CS2Executor.MAX_ARGS, ActionTools.coerceArgs(JsonArray(List(CS2Executor.MAX_ARGS) { JsonPrimitive(it) })).size)
    }

    @Test
    fun `key names are case-insensitive and unknown ones list the choices`() {
        assertEquals("SPACE", ActionTools.keyNamed("space").name)
        val error = assertFailsWith<BadRequest> { ActionTools.keyNamed("NOT_A_KEY") }
        assertEquals(true, error.message?.contains("ESCAPE"))
    }
}
