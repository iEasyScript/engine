package com.projectx.pathfinder

import com.projectx.game.net.ClientProtocol
import com.projectx.util.Logger
import org.projectx.core.net.prot.ProtRevisions

/** The instance zone map the server announces in `REBUILD_REGION`: each zone is void or a turned copy of a cache zone. */
object RebuildRegionMap {
    @Deprecated("Shipped API kept for binary compatibility; the packet is matched by name.")
    const val REBUILD_REGION_OPCODE = 5

    sealed interface ZoneEntry

    data object Void : ZoneEntry

    data class Source(
        val sourceMapSquareX: Int,
        val sourceMapSquareY: Int,
        val sourceLocalZoneX: Int,
        val sourceLocalZoneY: Int,
        val level: Int,
        val rotation: Int,
    ) : ZoneEntry

    private const val PACKET_NAME = "REBUILD_REGION"
    private val VERIFIED_REVISIONS = setOf(950, 951, 952)
    private const val HEADER_BYTES = 14
    private const val BASE_ZONE_X_AT = 8
    private const val BASE_ZONE_Y_AT = 10
    private const val WIDTH_AT = 12
    private const val HEIGHT_AT = 13
    private const val PLANES = 4

    private val sessionOpcode: Int? by lazy { opcodeFor(ClientProtocol.revision) }

    @Volatile
    private var entries: Map<Int, ZoneEntry> = emptyMap()
    private val writeLock = Any()

    fun observe(opcode: Int, body: ByteArray) {
        val expected = sessionOpcode ?: return
        if (opcode == expected) decode(body)
    }

    fun entryOf(zoneX: Int, zoneY: Int, plane: Int): ZoneEntry? = entries[zoneKey(zoneX, zoneY, plane)]

    fun clear() {
        synchronized(writeLock) { entries = emptyMap() }
    }

    internal fun opcodeFor(revision: Int?): Int? {
        if (revision == null || revision !in VERIFIED_REVISIONS) return null
        val codec = ProtRevisions.codec(revision) ?: return null
        return codec.serverProtInfo.entries.firstOrNull { it.value.name == PACKET_NAME }?.key
    }

    internal fun decode(body: ByteArray) {
        val layout = RegionLayout.read(body) ?: return
        val decoded = layout.zones(body) ?: return
        synchronized(writeLock) { entries = entries + decoded }
        DynamicMapSquareCollision.markDirty()
        Logger.log("RebuildRegionMap", "instance region ${layout.width}x${layout.height} zones from zone (${layout.baseZoneX}, ${layout.baseZoneY})")
    }

    private class RegionLayout(val baseZoneX: Int, val baseZoneY: Int, val width: Int, val height: Int) {
        fun zones(body: ByteArray): Map<Int, ZoneEntry>? {
            val bits = BitReader(body, HEADER_BYTES)
            val out = HashMap<Int, ZoneEntry>(PLANES * width * height)
            for (plane in 0 until PLANES) {
                for (dx in 0 until width) {
                    for (dy in 0 until height) {
                        val entry = readEntry(bits) ?: return null
                        out[zoneKey(baseZoneX + dx, baseZoneY + dy, plane)] = entry
                    }
                }
            }
            return out
        }

        private fun readEntry(bits: BitReader): ZoneEntry? {
            val copied = bits.readOrNull(1) ?: return null
            if (copied == 0) return Void
            val packed = bits.readOrNull(COPY_BITS) ?: return null
            val sourceZoneX = (packed ushr 14) and 0x3FF
            val sourceZoneY = (packed ushr 3) and 0x7FF
            return Source(
                sourceMapSquareX = sourceZoneX shr 3,
                sourceMapSquareY = sourceZoneY shr 3,
                sourceLocalZoneX = sourceZoneX and 7,
                sourceLocalZoneY = sourceZoneY and 7,
                level = (packed ushr 24) and 3,
                rotation = (packed ushr 1) and 3,
            )
        }

        companion object {
            private const val COPY_BITS = 26

            fun read(body: ByteArray): RegionLayout? {
                if (body.size < HEADER_BYTES) return null
                val width = body.unsignedByte(WIDTH_AT)
                val height = body.unsignedByte(HEIGHT_AT)
                if (width !in 1..255 || height !in 1..255) return null
                val gridBits = (body.size - HEADER_BYTES).toLong() * 8
                if (gridBits < PLANES.toLong() * width * height) return null
                return RegionLayout(body.unsignedShort(BASE_ZONE_X_AT), body.unsignedShort(BASE_ZONE_Y_AT), width, height)
            }
        }
    }

    /** Reads [bytes] as a bit stream from [startByte], most significant bit first. */
    class BitReader(private val bytes: ByteArray, startByte: Int) {
        private var position = startByte.toLong() * 8
        private val limit = bytes.size.toLong() * 8

        fun readBit(): Int = readBits(1)

        fun readBits(count: Int): Int = readOrNull(count) ?: throw IllegalStateException("bit stream ends before $count more bits")

        internal fun readOrNull(count: Int): Int? {
            require(count in 0..Int.SIZE_BITS) { "cannot read $count bits into an Int" }
            if (position + count > limit) return null
            var value = 0
            repeat(count) {
                val byte = bytes[(position ushr 3).toInt()].toInt()
                val bit = (byte ushr (7 - (position and 7).toInt())) and 1
                value = (value shl 1) or bit
                position++
            }
            return value
        }
    }

    private fun ByteArray.unsignedByte(at: Int): Int = this[at].toInt() and 0xFF

    private fun ByteArray.unsignedShort(at: Int): Int = (unsignedByte(at) shl 8) or unsignedByte(at + 1)
}
