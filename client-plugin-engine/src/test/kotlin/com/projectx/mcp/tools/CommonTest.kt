package com.projectx.mcp.tools

import com.projectx.game.nxt.MainState
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommonTest {
    private fun CallToolResult.json(): JsonObject = Json.parseToJsonElement((content.single() as TextContent).text).jsonObject

    @Test
    fun `a bad request is reported as bad_request without a stack`() {
        val result = safeJsonCallAsync("t") { throw BadRequest("nope") }
        val body = result.json()
        assertEquals(true, result.isError)
        assertEquals("bad_request", body["error"]!!.jsonPrimitive.content)
        assertEquals("nope", body["message"]!!.jsonPrimitive.content)
        assertEquals("t", body["tool"]!!.jsonPrimitive.content)
        assertNull(body["stack"])
        assertNull(body["main_state"])
    }

    @Test
    fun `an engine state carries the main state it knows`() {
        val body = safeJsonCallAsync("t") { throw EngineState("not logged in", "LOGIN_SCREEN") }.json()
        assertEquals("engine_state", body["error"]!!.jsonPrimitive.content)
        assertEquals("LOGIN_SCREEN", body["main_state"]!!.jsonPrimitive.content)
        assertNull(body["stack"])
    }

    @Test
    fun `an engine state with no reachable game leaves main_state out`() {
        val body = safeJsonCallAsync("t") { throw EngineState("tick_timeout after 1ms") }.json()
        assertEquals("engine_state", body["error"]!!.jsonPrimitive.content)
        assertNull(body["main_state"])
    }

    @Test
    fun `any other failure is internal with a stack`() {
        val result = safeJsonCallAsync("t") { error("broken") }
        val body = result.json()
        assertEquals(true, result.isError)
        assertEquals("internal", body["error"]!!.jsonPrimitive.content)
        assertTrue(body["message"]!!.jsonPrimitive.content.contains("broken"))
        assertTrue(body["stack"]!!.jsonPrimitive.content.isNotEmpty())
    }

    @Test
    fun `warnings appear only when there are some`() {
        val quiet = safeJsonCallAsync("t") { put("x", 1) }
        assertFalse(quiet.isError == true)
        assertNull(quiet.json()["warnings"])
        val noisy = safeJsonCallAsync("t") { warnings ->
            warnings.add("first")
            warnings.add("second")
        }.json()
        assertEquals(JsonArray(listOf(JsonPrimitive("first"), JsonPrimitive("second"))), noisy["warnings"])
    }

    @Test
    fun `addresses format as unsigned hex and zero is null`() {
        assertEquals(JsonNull, fmtAddr(0))
        assertEquals(JsonPrimitive("0xffffffffffffffff"), fmtAddr(-1))
        assertEquals(JsonPrimitive("0x1a2b"), fmtAddr(0x1a2b))
        val obj = buildJsonObject {
            putHex("h", 0)
            putPtrField("node", 0x10)
            putPtrField("none", 0)
        }
        assertEquals(JsonPrimitive("0x0"), obj["h"])
        assertEquals(JsonPrimitive("0x10"), obj["node_addr"])
        assertEquals(JsonNull, obj["none_addr"])
    }

    @Test
    fun `main states have their names and unknown values keep the number`() {
        val expected = mapOf(
            MainState.INITIALIZING to "INITIALIZING",
            MainState.LOGIN_SCREEN to "LOGIN_SCREEN",
            MainState.LOBBY_SCREEN to "LOBBY_SCREEN",
            MainState.ACCOUNT_CREATION to "ACCOUNT_CREATION",
            MainState.LOGGED_IN to "LOGGED_IN",
            MainState.ATTEMPTING_TO_REESTABLISH_NOTIFICATION to "ATTEMPTING_TO_REESTABLISH",
            MainState.RECONNECTING_TO_SERVER to "RECONNECTING",
            MainState.LOADING_NOTIFICATION to "LOADING_NOTIFICATION",
        )
        expected.forEach { (state, name) -> assertEquals(name, mainStateName(state)) }
        assertEquals("UNKNOWN(9999)", mainStateName(9999))
    }

    @Test
    fun `list filters default when there are no arguments`() {
        assertEquals(ListFilters(), parseListFilters(null))
        assertEquals(ListFilters(), parseListFilters(JsonObject(emptyMap())))
        assertEquals("addr", parseListFilters(null).sort)
    }

    @Test
    fun `list filters clamp limit and offset`() {
        assertEquals(1, parseListFilters(buildJsonObject { put("limit", 0) }).limit)
        assertEquals(500, parseListFilters(buildJsonObject { put("limit", 1000) }).limit)
        assertEquals(0, parseListFilters(buildJsonObject { put("offset", -4) }).offset)
    }

    @Test
    fun `numbers parse from either form and booleans are strict`() {
        assertEquals(5, parseListFilters(buildJsonObject { put("id", "5") }).id)
        assertEquals(5, parseListFilters(buildJsonObject { put("id", 5) }).id)
        assertFalse(parseListFilters(buildJsonObject { put("verbose", "TRUE") }).verbose)
        assertTrue(parseListFilters(buildJsonObject { put("within_zone", true) }).withinZone)
    }

    @Test
    fun `fields is a set only when given as an array`() {
        val listed = parseListFilters(buildJsonObject { put("fields", buildJsonArray { add(JsonPrimitive("id")); add(JsonPrimitive("name")) }) })
        assertEquals(setOf("id", "name"), listed.fields)
        assertNull(parseListFilters(buildJsonObject { put("fields", "id") }).fields)
    }

    @Test
    fun `a non-scalar under a scalar key is a bad request`() {
        assertFailsWith<BadRequest> { parseListFilters(buildJsonObject { put("limit", buildJsonArray { }) }) }
    }

    @Test
    fun `the list schema holds the eleven standard properties plus extras and requires nothing`() {
        val schema = listSchema { prop("extra", "string", "x") }
        val standard = setOf("id", "name", "kind", "within_tiles", "within_zone", "plane", "limit", "offset", "fields", "verbose", "sort")
        assertEquals(standard + "extra", schema.properties!!.keys)
        assertTrue(schema.required.isNullOrEmpty())
    }

    @Test
    fun `name matching covers the three cases`() {
        assertTrue(ListFilters().matchesName(null))
        assertFalse(ListFilters(name = "gob").matchesName(null))
        assertTrue(ListFilters(name = "gob").matchesName("Goblin"))
        assertFalse(ListFilters(name = "cow").matchesName("Goblin"))
    }
}
