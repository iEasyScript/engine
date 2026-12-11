package com.projectx.game.math

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.nxt.MainState
import com.projectx.script.api.varcs
import com.projectx.ui.backend.native.NativeBridge
import com.projectx.util.FeatureIds
import world.gregs.voidps.gameval.Gameval
import world.gregs.voidps.type.Tile

/** Projects fine world coordinates (x, y north, z height) through the scene's projection matrix onto the game viewport. */
object WorldToScreen {
    private const val FINE_PER_TILE = 512f
    private const val MATRIX_SIZE = 16

    private class ViewportVarcs(val x: Int, val y: Int, val width: Int, val height: Int)

    private val viewportVarcs = FeatureIds("WorldToScreen") {
        fun varc(name: String) = Gameval.requireId(Gameval.VAR_CLIENT, "toplevel_v2_visible_window_1_$name")
        ViewportVarcs(varc("x"), varc("y"), varc("width"), varc("height"))
    }

    internal class Viewport(val x: Float, val y: Float, val width: Float, val height: Float)

    fun worldToScreen(worldFine: Vector3f): Vector2f? {
        val matrix = Bootstrap.client.sceneManager.currentWorld?.projectionMatrix ?: return null
        if (matrix.size != MATRIX_SIZE) return null
        return project(matrix, worldFine, viewport())
    }

    fun getEstimatedTileCenter(tile: Tile, heightFine: Float = 0f): Vector2f? =
        getEstimatedTileCenter(Vector3f((tile.x + 0.5f) * FINE_PER_TILE, (tile.y + 0.5f) * FINE_PER_TILE, heightFine))

    /** For overlays: null when logged out, and a failed read is "not on screen" rather than a broken frame. */
    fun getEstimatedTileCenter(pointFine: Vector3f): Vector2f? {
        if (Bootstrap.client.mainState != MainState.LOGGED_IN) return null
        return try {
            worldToScreen(pointFine)
        } catch (_: Exception) {
            null
        }
    }

    /** Column-major matrix times the column vector (x, height, y, 1); null when the point is behind the camera. */
    internal fun project(matrix: FloatArray, point: Vector3f, viewport: Viewport): Vector2f? {
        val (worldX, worldY, height) = point
        fun row(i: Int) = matrix[i] * worldX + matrix[4 + i] * height + matrix[8 + i] * worldY + matrix[12 + i]
        val w = row(3)
        if (w <= 0f) return null
        val halfWidth = viewport.width / 2
        val halfHeight = viewport.height / 2
        return Vector2f(
            viewport.x + halfWidth + row(0) / w * (halfWidth - 1),
            viewport.y + halfHeight - row(1) / w * (halfHeight - 1),
        )
    }

    private fun viewport(): Viewport {
        val ids = viewportVarcs.get() ?: return displayViewport()
        return viewportOf(varcs.getVar(ids.x), varcs.getVar(ids.y), varcs.getVar(ids.width), varcs.getVar(ids.height), ::displayViewport)
    }

    internal fun viewportOf(x: Int, y: Int, width: Int, height: Int, display: () -> Viewport): Viewport =
        if (width > 0 && height > 0) {
            Viewport(x.coerceAtLeast(0).toFloat(), y.coerceAtLeast(0).toFloat(), width.toFloat(), height.toFloat())
        } else {
            display()
        }

    private fun displayViewport(): Viewport {
        val (width, height) = NativeBridge.getDisplaySize()
        return Viewport(0f, 0f, width.toFloat(), height.toFloat())
    }
}
