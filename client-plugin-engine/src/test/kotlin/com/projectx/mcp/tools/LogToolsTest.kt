package com.projectx.mcp.tools

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LogToolsTest {
    private val directory: File = Files.createTempDirectory("logs").toFile()

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    @Test
    fun `the newest engine log by modification time is chosen`() {
        assertNull(LogTools.newestLog(directory))
        File(directory, "projectx-1.log").apply { writeText("old"); setLastModified(1_000_000) }
        File(directory, "projectx-2.log").apply { writeText("new"); setLastModified(2_000_000) }
        File(directory, "other.log").apply { writeText("x"); setLastModified(3_000_000) }
        assertEquals("projectx-2.log", LogTools.newestLog(directory)!!.name)
    }

    @Test
    fun `the logs folder follows user home at call time`() {
        val saved = System.getProperty("user.home")
        try {
            System.setProperty("user.home", directory.path)
            assertEquals(File(File(directory, ".projectx"), "logs"), LogTools.logsDirectory())
        } finally {
            System.setProperty("user.home", saved)
        }
    }

    @Test
    fun `a cut tail drops its partial first line and decodes UTF-8`() {
        val file = File(directory, "projectx-1.log")
        file.writeText("first line\nsecond\nthird é\n", Charsets.UTF_8)
        assertEquals(listOf("second", "third é", ""), LogTools.tailLines(file, file.length() - 3))
        assertEquals(listOf("first line", "second", "third é", ""), LogTools.tailLines(file))
    }

    @Test
    fun `selection greps, keeps errors, drops blanks and keeps the last lines`() {
        val lines = listOf("INFO start", "", "WARN Error in loop", "\tat com.x.Y.z(Y.kt:1)", "INFO done", "Caused by: boom", "INFO again")
        assertEquals(listOf("INFO start", "INFO done", "INFO again"), LogTools.select(lines, "info", false, 10))
        assertEquals(listOf("WARN Error in loop", "\tat com.x.Y.z(Y.kt:1)", "Caused by: boom"), LogTools.select(lines, null, true, 10))
        assertEquals(listOf("Caused by: boom", "INFO again"), LogTools.select(lines, null, false, 2))
    }
}
