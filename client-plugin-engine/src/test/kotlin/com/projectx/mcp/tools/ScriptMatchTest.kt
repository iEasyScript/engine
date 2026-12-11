package com.projectx.mcp.tools

import com.projectx.mcp.tools.ScriptTools.Candidate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScriptMatchTest {
    private val store = Candidate("store", "Easy Fisher", "EasyFisher", local = false)
    private val local = Candidate("local", "Easy Fisher", "EasyFisher", local = true)
    private val other = Candidate("other", "Fisher Helper", "Helper", local = false)
    private val all = listOf(store, other, local)

    @Test
    fun `a display name match wins and the local copy ranks first`() {
        assertEquals("local", ScriptTools.matchScript("easy fisher", all))
    }

    @Test
    fun `suffixes pick the local or store copy`() {
        assertEquals("local", ScriptTools.matchScript("Easy Fisher (local)", all))
        assertEquals("store", ScriptTools.matchScript("Easy Fisher (STORE)", all))
        assertNull(ScriptTools.matchScript("Fisher Helper (local)", all))
    }

    @Test
    fun `class name beats a substring of a display name`() {
        assertEquals("other", ScriptTools.matchScript("helper", all))
        assertEquals("local", ScriptTools.matchScript("EASYFISHER", all))
    }

    @Test
    fun `a substring is the last resort and nothing matches is null`() {
        assertEquals("local", ScriptTools.matchScript("fish", all))
        assertEquals("other", ScriptTools.matchScript("Help", listOf(store, other)))
        assertNull(ScriptTools.matchScript("woodcutter", all))
    }
}
