package org.fangcun.map

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet
import kotlin.math.floor

/** Read-only mapped snapshot. All offsets are absolute so drawing and routing can run concurrently. */
internal class CityGraph(val name: String, data: ByteBuffer) {
    private val bytes = data.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN)
    val nodeCount = bytes.getInt(4)
    val edgeCount = bytes.getInt(8)
    private val turnCount = bytes.getInt(12)
    private val southCell = bytes.getInt(16)
    private val westCell = bytes.getInt(20)
    private val rows = bytes.getInt(24)
    private val columns = bytes.getInt(28)
    private val vertices = 32 + (rows * columns + 1) * 4
    private val edges = vertices + (nodeCount + 1) * 12
    private val turns = edges + edgeCount * 16
    private val names = turns + turnCount * 12
    private val restricted = BitSet()

    init {
        require(bytes.getInt(0) == 0x314d4346 && rows > 0 && columns > 0 &&
            names in 1 until bytes.limit() && first(nodeCount) == edgeCount) { "城市路网格式有误" }
        for (index in 0 until turnCount) restricted.set(bytes.getInt(turns + index * 12))
    }

    private fun row(lat: Double) = floor(lat * 100).toInt() - southCell
    private fun column(lon: Double) = floor(lon * 100).toInt() - westCell
    fun contains(point: Point) = row(point.lat) in 0 until rows && column(point.lon) in 0 until columns

    // Each cell contains consecutive nodes. Visit a whole horizontal span per row.
    fun nodes(south: Double, west: Double, north: Double, east: Double, visit: (Int) -> Unit) {
        val left = column(west).coerceAtLeast(0)
        val right = column(east).coerceAtMost(columns - 1)
        if (left > right) return
        for (y in row(south).coerceAtLeast(0)..row(north).coerceAtMost(rows - 1)) {
            val base = 32 + y * columns * 4
            val start = bytes.getInt(base + left * 4)
            val end = bytes.getInt(base + (right + 1) * 4)
            for (index in start until end) visit(index)
        }
    }

    fun point(node: Int): Point {
        val pos = vertices + node * 12
        return Point(bytes.getInt(pos) / 1e7, bytes.getInt(pos + 4) / 1e7)
    }
    fun first(node: Int) = bytes.getInt(vertices + node * 12 + 8)
    fun limit(node: Int) = first(node + 1)
    fun end(edge: Int) = bytes.getInt(edges + edge * 16)
    fun reverse(edge: Int) = bytes.getInt(edges + edge * 16 + 4)
    fun roadName(edge: Int): String {
        val start = names + bytes.getInt(edges + edge * 16 + 8)
        var pos = start
        while (bytes.get(pos).toInt() != 0) pos++
        if (pos == start) return ""
        val text = ByteArray(pos - start)
        bytes.duplicate().apply { position(start) }.get(text)
        return text.decodeToString()
    }
    fun rank(edge: Int) = bytes.get(edges + edge * 16 + 15).toInt() and 7
    fun stairs(edge: Int) = bytes.get(edges + edge * 16 + 15).toInt() and 8 != 0
    fun speed(edge: Int, mode: RouteMode): Int {
        val offset = when (mode) {
            RouteMode.DRIVE -> 12
            RouteMode.BIKE -> 13
            RouteMode.WALK -> 14
            else -> return 0
        }
        return bytes.get(edges + edge * 16 + offset).toInt()
    }

    // Restrictions are sorted by incoming edge. A single turn can have several access masks.
    fun allowed(incoming: Int, outgoing: Int, mode: RouteMode): Boolean {
        if (incoming < 0 || !restricted[incoming]) return true
        val mask = when (mode) {
            RouteMode.DRIVE -> 1
            RouteMode.BIKE -> 2
            RouteMode.WALK -> 4
            else -> return false
        }
        var low = 0
        var high = turnCount
        while (low < high) {
            val mid = (low + high) ushr 1
            if (bytes.getInt(turns + mid * 12) < incoming) low = mid + 1 else high = mid
        }
        var pos = turns + low * 12
        while (pos < names && bytes.getInt(pos) == incoming) {
            if (bytes.getInt(pos + 4) == outgoing && bytes.getInt(pos + 8) and mask != 0) return false
            pos += 12
        }
        return true
    }
}
