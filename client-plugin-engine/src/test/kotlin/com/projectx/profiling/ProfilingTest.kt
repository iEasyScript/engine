package com.projectx.profiling

import com.projectx.util.JsonFileManager
import java.io.File
import java.lang.reflect.Modifier
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProfilingTest {
    private fun <T> inTemporaryHome(block: (File) -> T): T {
        val saved = System.getProperty("user.home")
        val home = Files.createTempDirectory("projectx-home").toFile()
        System.setProperty("user.home", home.absolutePath)
        try {
            return block(home)
        } finally {
            System.setProperty("user.home", saved)
            home.deleteRecursively()
        }
    }

    @Test
    fun `a recording dumps to a non-empty file under the home's jfr folder`() = inTemporaryHome { home ->
        assertTrue(JfrManager.start())
        try {
            assertTrue(JfrManager.isRunning())
            assertFalse(JfrManager.start())
        } finally {
            val dump = JfrManager.stopAndDump()
            assertNotNull(dump)
            assertTrue(Files.size(dump) > 0)
            assertEquals(File(home, ".projectx/jfr").canonicalFile, dump.toFile().parentFile.canonicalFile)
            assertTrue(Regex("""projectx-\d{8}-\d{6}(-\d+)?\.jfr""").matches(dump.fileName.toString()))
            assertEquals(dump, JfrManager.getLastDumpPath())
        }
        assertFalse(JfrManager.isRunning())
        assertEquals(null, JfrManager.stopAndDump())
    }

    @Test
    fun `profile file names are sanitised and bounded`() {
        assertEquals("some_name_x", PlayerProfiles.fileNameFor("Some Name/x"))
        assertEquals(100, PlayerProfiles.fileNameFor("a".repeat(150)).length)
    }

    @Test
    fun `a stored null key loads as the default key`() = inTemporaryHome { home ->
        val name = "Null Key ${System.nanoTime()}"
        val file = File(home, ".projectx/profiles/${PlayerProfiles.fileNameFor(name)}.json")
        file.parentFile.mkdirs()
        file.writeText("""{"afkLogoutRefreshSeconds": 400, "afkLogoutRefreshKey": null}""")
        val profile = PlayerProfiles.getByName(name)
        assertEquals(PlayerProfiles.DEFAULTS.afkLogoutRefreshKey, profile.afkLogoutRefreshKey)
        assertTrue(profile.afkLogoutMaxMillis < 300_000)
        assertTrue(profile.afkLogoutMaxMillis > profile.afkLogoutMinMillis)
        assertTrue(file.readText().contains("\"afkLogoutRefreshKey\""))
    }

    @Test
    fun `a profile keeps every property through json`() {
        val profile = PlayerProfile().apply {
            synthModelPlayer = "model"
            synthInputEnabled = true
            gaussVariance = 0.7
        }
        val copy = JsonFileManager.fromJsonString<PlayerProfile>(JsonFileManager.toJson(profile), PlayerProfile::class.java)
        for (field in PlayerProfile::class.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) }) {
            field.isAccessible = true
            assertEquals(field.get(profile), field.get(copy), field.name)
        }
    }
}
