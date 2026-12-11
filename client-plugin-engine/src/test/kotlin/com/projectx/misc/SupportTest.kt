package com.projectx.misc

import com.projectx.scene.SceneSnapshot
import com.projectx.store.AnnouncedDrops
import com.projectx.util.DiscordWebhook
import com.projectx.util.JsonFileManager
import com.projectx.util.SerialPoster
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import world.gregs.voidps.type.Tile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class SupportTest {
    @Test
    fun `discord retry waits as asked, within bounds`() {
        assertEquals(2_000L, DiscordWebhook.retryDelayMillis(null))
        assertEquals(2_000L, DiscordWebhook.retryDelayMillis("soon"))
        assertEquals(100L, DiscordWebhook.retryDelayMillis(" 0.1 "))
        assertEquals(0L, DiscordWebhook.retryDelayMillis("-3"))
        assertEquals(30_000L, DiscordWebhook.retryDelayMillis("600"))
    }

    @Test
    fun `the poster drops posts once its queue is full`() {
        val poster = SerialPoster("serial-poster-test", capacity = 2, pauseMillis = 0)
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        val ran = AtomicInteger()
        poster.submit { started.countDown(); release.await(); ran.incrementAndGet() }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        repeat(5) { poster.submit { ran.incrementAndGet() } }
        release.countDown()
        poster.executor.shutdown()
        assertTrue(poster.executor.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(3, ran.get())
    }

    @Test
    fun `json files are replaced whole, leaving no part file`() {
        val dir = Files.createTempDirectory("json-atomic")
        try {
            val target = dir.resolve("config.json")
            JsonFileManager.writeAtomically(target, "{\"a\":1}")
            JsonFileManager.writeAtomically(target, "{\"a\":2}")
            assertEquals("{\"a\":2}", Files.readString(target))
            assertEquals(listOf("config.json"), Files.list(dir).use { files -> files.map { it.fileName.toString() }.toList() })
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a drop announced with no quantity matches nothing`() {
        val drops = AnnouncedDrops(holdMillis = 1_000)
        drops.announce("Dragon bones", -2, 0)
        drops.announce("Dragon bones", 0, 0)
        assertEquals(1, drops.unannounced("Dragon bones", 1, 10))
        assertEquals(0, drops.unannounced("Dragon bones", -1, 10))
        drops.announce("Dragon bones", 2, 0)
        assertEquals(0, drops.unannounced("dragon BONES", 2, 500))
        drops.announce("Dragon bones", 2, 0)
        assertEquals(2, drops.unannounced("Dragon bones", 2, 1_001))
    }

    @Test
    fun `ground items sit at their tile centre on the terrain`() {
        val fine = SceneSnapshot.groundFine(Tile(3200, 3201, 1)) { plane, x, y -> if (plane == 1 && x == 3200 * 512 + 256 && y == 3201 * 512 + 256) -480 else null }
        assertEquals(SceneSnapshot.FineCoord(1_638_656f, 1_639_168f, -480f), fine)
        assertEquals(0f, SceneSnapshot.groundFine(Tile(3200, 3201, 0)) { _, _, _ -> null }.z)
    }

    @Test
    fun `scene range counts the plane and the empty scene is shared`() {
        val player = Tile(3200, 3200, 0)
        assertTrue(SceneSnapshot.inRange(player, Tile(3207, 3207, 0), 10))
        assertFalse(SceneSnapshot.inRange(player, Tile(3208, 3208, 0), 10))
        assertFalse(SceneSnapshot.inRange(player, Tile(3200, 3200, 2), 10))
        val empty = SceneSnapshot.Scene.EMPTY
        assertSame(empty, SceneSnapshot.Scene.EMPTY)
        assertEquals(listOf(0, 0, 0), listOf(empty.playerTileX, empty.playerTileY, empty.playerPlane))
        assertTrue(listOf(empty.npcs, empty.objects, empty.spotAnims, empty.projectiles, empty.items).all { it.isEmpty() })
    }
}
