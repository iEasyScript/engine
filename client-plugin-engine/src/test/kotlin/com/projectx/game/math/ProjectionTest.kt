package com.projectx.game.math

import com.projectx.game.math.WorldToScreen.Viewport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ProjectionTest {
    private val identity = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
    private val viewport = Viewport(100f, 50f, 800f, 600f)

    @Test
    fun `the identity matrix maps the origin to the viewport centre`() {
        assertEquals(Vector2f(500f, 350f), WorldToScreen.project(identity, Vector3f(0f, 0f, 0f), viewport))
    }

    @Test
    fun `x feeds column 0, height column 1 and y column 2`() {
        val onScreen = WorldToScreen.project(identity, Vector3f(0.5f, 0.25f, -0.5f), viewport)
        assertEquals(Vector2f(500f + 0.5f * 399f, 350f + 0.5f * 299f), onScreen)
    }

    @Test
    fun `a point behind the camera is not on screen`() {
        val flipped = identity.copyOf().also { it[15] = -1f }
        assertNull(WorldToScreen.project(flipped, Vector3f(0f, 0f, 0f), viewport))
        val zeroW = identity.copyOf().also { it[15] = 0f }
        assertNull(WorldToScreen.project(zeroW, Vector3f(0f, 0f, 0f), viewport))
    }

    @Test
    fun `a window without a size uses the whole display`() {
        val display = Viewport(0f, 0f, 1920f, 1080f)
        assertEquals(display, listOf(WorldToScreen.viewportOf(10, 10, 0, 600) { display }).single())
        val window = WorldToScreen.viewportOf(-4, 20, 800, 600) { display }
        assertEquals(listOf(0f, 20f, 800f, 600f), listOf(window.x, window.y, window.width, window.height))
    }

    @Test
    fun `a clickbox bounds every projected corner`() {
        val box = boundingClickbox(Vector3f(0f, 0f, 0f), Vector3f(10f, 20f, 30f)) { Vector2f(it.x + it.z, it.y) }
        assertEquals(Clickbox(0f, 0f, 40f, 20f), box)
        assertEquals(40f, box!!.width)
        assertEquals(20f, box.height)
    }

    @Test
    fun `a clickbox needs a corner on screen and a pixel of size`() {
        assertNull(boundingClickbox(Vector3f(0f, 0f, 0f), Vector3f(1f, 1f, 1f)) { null })
        assertNull(boundingClickbox(Vector3f(0f, 0f, 0f), Vector3f(0.1f, 0.1f, 0.1f)) { Vector2f(it.x, it.y) })
    }
}
