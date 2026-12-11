package com.projectx.game.highlight

import com.projectx.game.memory.NativeAccess.readLong
import com.projectx.game.memory.NativeAccess.toMemorySegment
import com.projectx.game.nxt.OEntity
import com.projectx.game.nxt.ORenderModel
import com.projectx.game.nxt.entity.Entity
import com.projectx.game.nxt.entity.PathingEntity
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_FLOAT_UNALIGNED

/**
 * Drives the client's own outline/glow by writing the highlight fields of an entity's render model, the per-entity
 * path the shader reads, so nothing leaks to other entities of the same category.
 */
object EntityHighlight {
    private const val DEFAULT_SCALE = 20
    private const val MAX_STRENGTH = 255

    /** Below this an address is "no render model": 0 is the script-visible contract for absent. */
    private const val LOWEST_RENDER_MODEL = 0x100000L

    enum class Mode(val byte: Byte) {
        OFF(0),
        SOLID(1),
        OUTLINE(2),
        GLOW(3);

        companion object {
            fun from(value: Int): Mode = entries.firstOrNull { it.byte.toInt() == value } ?: OUTLINE
        }
    }

    fun apply(entity: Entity, color: Int, mode: Mode = Mode.OUTLINE, scale: Int = DEFAULT_SCALE) {
        apply(entity, channel(color, 16), channel(color, 8), channel(color, 0), mode, scale)
    }

    fun apply(entity: Entity, r: Float, g: Float, b: Float, mode: Mode = Mode.OUTLINE, scale: Int = DEFAULT_SCALE) {
        val address = renderModelAddr(entity)
        if (address == 0L) return
        writeHighlight(renderModel(address), r, g, b, mode, scale)
    }

    fun clear(entity: Entity) {
        val address = renderModelAddr(entity)
        if (address != 0L) writeClear(renderModel(address))
    }

    fun clearByRenderModelAddr(rmAddr: Long) {
        if (isRenderModel(rmAddr)) writeClear(renderModel(rmAddr))
    }

    fun renderModelAddr(entity: Entity): Long {
        if (entity !is PathingEntity) return 0L
        val address = entity.ptr.readLong(OEntity.RENDER_MODEL)
        return if (isRenderModel(address)) address else 0L
    }

    internal fun writeHighlight(model: MemorySegment, r: Float, g: Float, b: Float, mode: Mode, scale: Int) {
        model.set(JAVA_FLOAT_UNALIGNED, ORenderModel.HL_COLOR_R, r.coerceIn(0f, 1f))
        model.set(JAVA_FLOAT_UNALIGNED, ORenderModel.HL_COLOR_G, g.coerceIn(0f, 1f))
        model.set(JAVA_FLOAT_UNALIGNED, ORenderModel.HL_COLOR_B, b.coerceIn(0f, 1f))
        model.set(JAVA_FLOAT_UNALIGNED, ORenderModel.HL_BASE_ALPHA, 1f)
        model.set(JAVA_FLOAT_UNALIGNED, ORenderModel.HL_STRENGTH, scale.coerceIn(0, MAX_STRENGTH).toFloat())
        model.set(JAVA_FLOAT_UNALIGNED, ORenderModel.HL_FACTOR, 1f)
        model.set(JAVA_BYTE, ORenderModel.HL_MODE, mode.byte)
    }

    internal fun writeClear(model: MemorySegment) {
        model.set(JAVA_FLOAT_UNALIGNED, ORenderModel.HL_STRENGTH, 0f)
        model.set(JAVA_FLOAT_UNALIGNED, ORenderModel.HL_BASE_ALPHA, 0f)
        model.set(JAVA_BYTE, ORenderModel.HL_MODE, Mode.OFF.byte)
    }

    internal fun highlightExtent(): Long = maxOf(
        ORenderModel.HL_COLOR_R, ORenderModel.HL_COLOR_G, ORenderModel.HL_COLOR_B, ORenderModel.HL_BASE_ALPHA,
        ORenderModel.HL_STRENGTH, ORenderModel.HL_FACTOR,
    ) + Float.SIZE_BYTES

    private fun renderModel(address: Long): MemorySegment = address.toMemorySegment(maxOf(highlightExtent(), ORenderModel.HL_MODE + 1))

    private fun isRenderModel(address: Long): Boolean = address.toULong() >= LOWEST_RENDER_MODEL.toULong()

    private fun channel(color: Int, shift: Int): Float = (color shr shift and 0xFF) / 255f
}
