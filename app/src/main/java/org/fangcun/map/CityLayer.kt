package org.fangcun.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.LruCache
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.min

internal class CityTile(val bitmap: Bitmap?, val streets: List<Place>)

/** Rasterize the local road graph into the same 256px tiles used by both map renderers. */
internal class CityLayer(private val graph: CityGraph, private val redraw: () -> Unit) {
    private val reader = Executors.newSingleThreadExecutor()
    private val memory = LruCache<Tile, CityTile>(96) // At most 12 MiB of RGB565 pixels.
    @Volatile private var wanted = emptySet<Tile>()

    operator fun get(key: Tile): CityTile? = memory.get(key)

    fun show(tiles: Set<Tile>) {
        if (wanted == tiles) return
        wanted = tiles
        if (tiles.isEmpty()) return
        reader.execute {
            for (tile in tiles) {
                if (wanted !== tiles) break
                if (memory.get(tile) != null) continue
                val image = try {
                    render(tile)
                } catch (_: CancellationException) {
                    break
                }
                if (tile in wanted) {
                    memory.put(tile, image)
                    redraw()
                }
            }
        }
    }

    fun clear() {
        wanted = emptySet()
        memory.evictAll()
    }

    fun close() {
        clear()
        reader.shutdownNow()
    }

    private class Label(val place: Place, val rank: Int, val lengthSquared: Double)

    private fun render(tile: Tile): CityTile {
        val level = tile.z
        val scale = (1 shl level).toDouble()
        val left = tile.x / scale
        val top = tile.y / scale
        val size = 256 * scale
        val nw = worldPoint(left, top)
        val se = worldPoint(left + 1 / scale, top + 1 / scale)
        // The pack splits long roads at 200 m. Include both ends of crossing segments
        // even if neither endpoint falls in this tile, plus the antialiased stroke.
        val padLat = 210.0 / 111195.0 + (nw.lat - se.lat) * 6 / 256
        val padLon = padLat / cos(Math.toRadians(nw.lat))
        val south = se.lat - padLat
        val north = nw.lat + padLat
        val west = nw.lon - padLon
        val east = nw.lon + 360 / scale + padLon
        val rankLimit = (level - 10).coerceIn(0, 5)
        val paths = Array(rankLimit + 1) { Path() }
        val labels = mutableMapOf<String, Label>()
        var count = 0
        graph.nodes(south, west, north, east) { node ->
            // A low-zoom tile may contain hundreds of thousands of vertices.
            if (++count % 512 == 0 && tile !in wanted) throw CancellationException()
            var ax = Double.NaN
            var ay = Double.NaN
            for (edge in graph.first(node) until graph.limit(node)) {
                val rank = graph.rank(edge)
                if (rank > rankLimit) continue
                val end = graph.end(edge)
                if (node >= end) continue
                if (ax.isNaN()) {
                    val a = graph.point(node)
                    // At street level a single graph cell can span many tiles.
                    if (a.lat < south || a.lat > north || a.lon < west || a.lon > east) break
                    ax = (a.worldX() - left) * size
                    ay = (a.worldY() - top) * size
                }
                val b = graph.point(end)
                val bx = (b.worldX() - left) * size
                val by = (b.worldY() - top) * size
                if (maxOf(ax, bx) < -6 || minOf(ax, bx) > 262 || maxOf(ay, by) < -6 || minOf(ay, by) > 262) continue
                paths[rank].moveTo(ax.toFloat(), ay.toFloat())
                paths[rank].lineTo(bx.toFloat(), by.toFloat())
                if (level < 13 || rank == 5) continue
                val dx = bx - ax
                val dy = by - ay
                val lengthSquared = dx * dx + dy * dy
                if (lengthSquared < 16) continue
                val name = graph.roadName(edge)
                if (name.isBlank() || (labels[name]?.lengthSquared ?: 0.0) >= lengthSquared) continue
                val t = (((128 - ax) * dx + (128 - ay) * dy) / lengthSquared).coerceIn(0.0, 1.0)
                val x = ax + dx * t
                val y = ay + dy * t
                if (x !in 0.0..256.0 || y !in 0.0..256.0) continue
                val point = worldPoint(left + x / size, top + y / size)
                labels[name] = Label(Place(name, point, graph.name, "离线道路"), rank, lengthSquared)
            }
        }
        if (paths.all { it.isEmpty }) return CityTile(null, emptyList())
        val image = Bitmap.createBitmap(256, 256, Bitmap.Config.RGB_565)
        val canvas = Canvas(image)
        canvas.drawColor(0xffeef3ec.toInt())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            style = Paint.Style.STROKE
        }
        val factor = min(1.7f, 0.5f + (level - 10) * 0.14f)
        for (rank in paths.indices.reversed()) {
            val path = paths[rank]
            if (path.isEmpty) continue
            val width = widths[rank] * factor
            if (rank < 5) {
                paint.strokeWidth = width + 1.5f
                paint.color = 0xffa1b5b0.toInt()
                canvas.drawPath(path, paint)
            }
            paint.strokeWidth = width
            paint.color = colors[rank]
            canvas.drawPath(path, paint)
        }
        val streets = labels.values.sortedWith(compareBy<Label> { it.rank }.thenByDescending { it.lengthSquared })
            .take(8).map { it.place }
        return CityTile(image, streets)
    }

    private companion object {
        val widths = floatArrayOf(5f, 4.5f, 3.8f, 3.1f, 2.2f, 1.3f)
        val colors = intArrayOf(0xffeda961.toInt(), 0xffffce7d.toInt(), 0xffffe5ac.toInt(),
            0xfffff5db.toInt(), 0xffffffff.toInt(), 0xff96b2ab.toInt())
    }
}
