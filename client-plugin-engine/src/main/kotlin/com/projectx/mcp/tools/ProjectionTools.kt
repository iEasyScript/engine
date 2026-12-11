package com.projectx.mcp.tools

import com.projectx.game.bootstrap.Bootstrap
import com.projectx.game.math.Vector3f
import com.projectx.game.math.WorldToScreen
import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.serialization.json.JsonObject

object ProjectionTools {
    private const val MATRIX_SIZE = 16

    fun register(server: Server): Int {
        server.tool(
            "eval_projection",
            "Projects a world-fine point (z is height) to the screen through the engine's WorldToScreen and the current " +
                "view-projection matrix, showing the clip coordinates, viewport and matrix along the way.",
            schema("x", "y", "z") {
                prop("x", "number", "World-fine x.")
                prop("y", "number", "World-fine y (north).")
                prop("z", "number", "Height.")
            },
        ) { args -> MemoryTools.safeCall { project(args) } }
        return 1
    }

    internal class Clip(val x: Float, val y: Float, val w: Float)

    internal fun clip(matrix: FloatArray, x: Float, y: Float, height: Float): Clip {
        fun row(i: Int) = matrix[i] * x + matrix[4 + i] * height + matrix[8 + i] * y + matrix[12 + i]
        val w = row(3)
        return Clip(row(0) / w, row(1) / w, w)
    }

    private fun JsonObject?.requireFloat(key: String): Float =
        double(key)?.toFloat() ?: throw BadRequest("missing or non-numeric argument '$key'")

    private fun project(args: JsonObject?): String {
        val x = args.requireFloat("x")
        val y = args.requireFloat("y")
        val z = args.requireFloat("z")
        val client = Bootstrap.client
        val matrix = client.sceneManager.currentWorld?.projectionMatrix ?: error("no current world (not in a scene)")
        check(matrix.size == MATRIX_SIZE) { "projection matrix has ${matrix.size} elements, expected $MATRIX_SIZE" }
        val clip = clip(matrix, x, y, z)
        return buildString {
            appendLine("input: x=$x y=$y z=$z")
            if (clip.w <= 0f) {
                appendLine("behind camera (w=${clip.w})")
            } else {
                appendLine("clip: x=${clip.x} y=${clip.y} w=${clip.w}")
                val (viewX, viewY, width, height) = GameStateTools.viewport(client)
                appendLine("viewport: offset (${viewX.coerceAtLeast(0)}, ${viewY.coerceAtLeast(0)}) size ${width}x$height")
                val screen = WorldToScreen.worldToScreen(Vector3f(x, y, z))
                appendLine(screen?.let { (sx, sy) -> "screen: x=$sx y=$sy" } ?: "screen: not projectable")
            }
            appendLine("matrix:")
            append(MemoryTools.matrixText(matrix))
        }
    }
}
