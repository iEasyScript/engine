package com.projectx.game.collision

import com.projectx.testsupport.RepositoryFiles
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import world.gregs.voidps.cache.ClientCacheDirs
import java.io.File
import java.sql.DriverManager
import kotlin.test.assertEquals

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NavpathTilesTest {
    private val upstreamMap = File(RepositoryFiles.root, "navpath/worldReachableTiles.db")

    @BeforeAll
    fun openCache() {
        assumeTrue(ClientCacheDirs.resolve() != null, "no game cache on this machine")
        NavpathTiles.openClientCache()
    }

    @Test
    fun `an area upstream maps comes out exactly as upstream has it`() {
        val ours = NavpathTiles.reachableFrom(3294, 10140, 0)
        val upstream = upstreamRows(ours.minOf { it.x }, ours.maxOf { it.x }, ours.minOf { it.y }, ours.maxOf { it.y })
        assertEquals(upstream, ours.toSet())
    }

    @Test
    fun `the TzekHaar Front we add still matches the game cache`() {
        val added = File(RepositoryFiles.root, "navpath/added/tzekhaar-front.csv").readLines().drop(1).map { line ->
            val (x, y, plane, mask) = line.split(',').map(String::toInt)
            NavpathTile(x, y, plane, mask)
        }
        assertEquals(added.toSet(), NavpathTiles.reachableFrom(992, 394, 0).toSet())
    }

    @Test
    fun `the dig-site areas we add still match the game cache`() {
        for ((file, hotspots) in DIG_SITE_AREAS) {
            assertEquals(added(file), NavpathTiles.reachableNear(hotspots).toSet(), file)
        }
    }

    @Test
    fun `no added area repeats a tile upstream already maps`() {
        for (file in DIG_SITE_AREAS.keys) {
            val tiles = added(file)
            val upstream = upstreamRows(tiles.minOf { it.x }, tiles.maxOf { it.x }, tiles.minOf { it.y }, tiles.maxOf { it.y }, tiles.map { it.plane }.toSet())
            assertEquals(emptySet(), tiles.map { Triple(it.x, it.y, it.plane) }.toSet() intersect upstream.map { Triple(it.x, it.y, it.plane) }.toSet(), file)
        }
    }

    private fun added(file: String): Set<NavpathTile> =
        File(RepositoryFiles.root, "navpath/added/$file").readLines().drop(1).map { line ->
            val (x, y, plane, mask) = line.split(',').map(String::toInt)
            NavpathTile(x, y, plane, mask)
        }.toSet()

    private fun upstreamRows(minX: Int, maxX: Int, minY: Int, maxY: Int, planes: Set<Int> = setOf(0)): Set<NavpathTile> =
        DriverManager.getConnection("jdbc:sqlite:file:${upstreamMap.absolutePath}?immutable=1").use { db ->
            db.prepareStatement("SELECT x, y, plane, walk_mask FROM tiles WHERE x BETWEEN ? AND ? AND y BETWEEN ? AND ?").use { q ->
                q.setInt(1, minX)
                q.setInt(2, maxX)
                q.setInt(3, minY)
                q.setInt(4, maxY)
                q.executeQuery().use { rows ->
                    generateSequence { if (rows.next()) NavpathTile(rows.getInt(1), rows.getInt(2), rows.getInt(3), rows.getInt(4)) else null }
                        .filter { it.plane in planes }.toSet()
                }
            }
        }

    private companion object {
        /** Each added dig-site area, by the hotspot patches it was generated from. */
        val DIG_SITE_AREAS = mapOf(
            "warforge.csv" to listOf(Triple(2312, 7330, 0), Triple(2284, 7392, 0), Triple(2290, 7360, 0), Triple(2395, 7318, 0), Triple(2395, 7342, 0)),
            "everlight-underwater-cave.csv" to listOf(Triple(2330, 7525, 1)),
            "stormguard-citadel.csv" to listOf(
                Triple(2467, 7128, 1), Triple(2534, 7136, 1), Triple(2396, 7125, 1), Triple(2331, 7252, 1), Triple(2403, 7147, 3), Triple(2405, 7161, 3),
            ),
            "infernal-source-depths.csv" to listOf(
                Triple(2606, 7464, 3), Triple(2655, 7452, 3), Triple(2589, 7417, 2), Triple(2591, 7438, 2), Triple(2607, 7444, 1), Triple(2601, 7415, 1),
            ),
            "orthen-nodon-west.csv" to listOf(Triple(5526, 2836, 1)),
            "moonrise-temple-depths.csv" to listOf(Triple(3751, 8036, 1)),
        )
    }
}
