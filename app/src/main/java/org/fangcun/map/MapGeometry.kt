package org.fangcun.map

import android.graphics.Path
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.sinh
import kotlin.math.tan

/** Web Mercator, expressed in fractions of the world. Keep doubles down to screen space. */
internal fun Point.worldX() = (lon + 180.0) / 360.0
internal fun Point.worldY() = (1 - asinh(tan(Math.toRadians(lat.coerceIn(-85.05112878, 85.05112878)))) / PI) / 2

internal fun worldPoint(x: Double, y: Double) = Point(
    Math.toDegrees(atan(sinh(PI * (1 - 2 * y.coerceIn(0.0, 1.0))))),
    (x - kotlin.math.floor(x)) * 360 - 180
)

/** Positive camera bearings rotate the map counterclockwise about the visible center. */
internal class MapFrame(center: Point, val zoom: Double, val width: Int, val height: Int,
                        val originX: Float, val originY: Float, val density: Float, val bearing: Float = 0f,
                        private val provider: Provider? = null, centerProjected: Boolean = false) {
    val size = 256 * density * 2.0.pow(zoom)
    private val projectedCenter = if (centerProjected) center else Coords.project(center, provider)
    val cx = projectedCenter.worldX()
    val cy = projectedCenter.worldY()
    val cosine = cos(Math.toRadians(bearing.toDouble()))
    val sine = sin(Math.toRadians(bearing.toDouble()))

    // The screen center differs from the camera center with an open side or bottom panel.
    private val midX = cx + dx(width / 2f - originX, height / 2f - originY) / size
    private val midY = cy + dy(width / 2f - originX, height / 2f - originY) / size
    // A provider may clamp a country-wide fit. Convert the panel offset at the scale it can render.
    fun screenCenterAt(level: Double): Point {
        if (level == zoom) return worldPoint(midX, midY)
        val ratio = 2.0.pow(zoom - level)
        return worldPoint(cx + (midX - cx) * ratio, cy + (midY - cy) * ratio)
    }
    val screenCenter get() = screenCenterAt(zoom)
    private val halfWidth = (abs(cosine) * width + abs(sine) * height) / (2 * size)
    private val halfHeight = (abs(sine) * width + abs(cosine) * height) / (2 * size)
    val left = midX - halfWidth
    val right = midX + halfWidth
    val top = midY - halfHeight
    val bottom = midY + halfHeight

    // Unrotated pixels for the bitmap layer. All overlays use screen pixels for
    // upright labels, correct collision tests and stable tap targets.
    fun tileX(wx: Double) = (originX + (wx - cx) * size).toFloat()
    fun tileY(wy: Double) = (originY + (wy - cy) * size).toFloat()
    fun x(wx: Double, wy: Double) = (originX + ((wx - cx) * cosine + (wy - cy) * sine) * size).toFloat()
    fun y(wx: Double, wy: Double) = (originY + ((wy - cy) * cosine - (wx - cx) * sine) * size).toFloat()
    // A point picked across the antimeridian belongs on the visible world copy.
    private fun nearestX(p: Point): Double {
        val wx = p.worldX()
        return wx + kotlin.math.round(midX - wx)
    }
    // Markers and route labels request both axes in succession. Project each point once.
    private var lastPoint: Point? = null
    private var pointX = 0.0
    private var pointY = 0.0
    private fun project(p: Point) {
        if (p === lastPoint) return
        val projected = Coords.project(p, provider)
        pointX = nearestX(projected)
        pointY = projected.worldY()
        lastPoint = p
    }
    fun x(p: Point): Float {
        project(p)
        return x(pointX, pointY)
    }
    fun y(p: Point): Float {
        project(p)
        return y(pointX, pointY)
    }

    private fun dx(x: Float, y: Float) = x * cosine - y * sine
    private fun dy(x: Float, y: Float) = x * sine + y * cosine
    fun point(x: Float, y: Float) = Coords.unproject(worldPoint(cx + dx(x - originX, y - originY) / size,
        cy + dy(x - originX, y - originY) / size), provider)

    // With tilt disabled, two SDK samples determine the map's actual scale and rotation.
    // SDK zoom levels can use different physical pixel sizes on different devices.
    fun fromSdkAxis(mid: Point, rightPoint: Point, samplePixels: Int): MapFrame? {
        val delta = rightPoint.worldX() - mid.worldX()
        val dx = delta - kotlin.math.round(delta)
        val dy = rightPoint.worldY() - mid.worldY()
        val measured = log2(samplePixels / hypot(dx, dy) / (256 * density))
        if (measured !in 0.0..24.0) return null
        val angle = Math.toDegrees(atan2(dy, dx)).toFloat()
        return fromSdkCamera(mid, measured, angle)
    }

    fun fromSdkCamera(mid: Point, level: Double, angle: Float) = MapFrame(mid, level, width, height,
        (width / 2).toFloat(), (height / 2).toFloat(), density, angle, provider, centerProjected = true)

    fun streetLevel(): Int {
        // Match physical pixels without shrinking the baked-in labels below half their dp size.
        val native = log2(size / 256).roundToInt()
        val readable = floor(log2(size / (256 * density)) + 1).toInt()
        var level = minOf(native, readable, 19)
        // Include the rotated fringe in the 12 MiB budget for 256px RGB_565 tiles.
        while (level > 3) {
            val edge = size / (1 shl level)
            if (width / edge * (height / edge) + 2 * sqrt(2.0) * (width + height) / edge + 4 <= 95) break
            level--
        }
        return level
    }

    /** Separating-axis test. Exclude tiles in the corners of the rotated bounding box. */
    fun tileIntersects(tileX: Float, tileY: Float, halfEdge: Float, x: Float, y: Float,
                       halfW: Float, halfH: Float): Boolean {
        val a = tileX - originX - dx(x - originX, y - originY)
        val b = tileY - originY - dy(x - originX, y - originY)
        val c = abs(cosine)
        val s = abs(sine)
        val edge = (c + s) * halfEdge
        return abs(a) < halfEdge + c * halfW + s * halfH && abs(b) < halfEdge + s * halfW + c * halfH &&
            abs(a * cosine + b * sine) < edge + halfW && abs(b * cosine - a * sine) < edge + halfH
    }
}

/** Project a line once. Whole networks outside the visible city are rejected by their bounds. */
internal class MapLine(val leg: Leg, provider: Provider? = null) {
    private val xs = DoubleArray(leg.path.size)
    private val ys = DoubleArray(leg.path.size)
    init {
        leg.path.forEachIndexed { i, point ->
            val p = Coords.project(point, provider)
            xs[i] = p.worldX()
            ys[i] = p.worldY()
        }
    }
    fun pack(output: DoubleArray, start: Int, color: Int): Int {
        var offset = start
        output[offset++] = xs.size.toDouble()
        output[offset++] = color.toDouble()
        output[offset++] = if (leg.mode == Mode.WALK) 1.0 else 0.0
        for (i in xs.indices) {
            output[offset++] = xs[i]
            output[offset++] = ys[i]
        }
        return offset
    }

    // Keep both endpoints at block boundaries so a segment crossing the viewport is never skipped.
    private class Block(val start: Int, val end: Int, xs: DoubleArray, ys: DoubleArray) {
        private var west = xs[start]
        private var east = west
        private var north = ys[start]
        private var south = north
        init {
            for (i in start + 1..end) {
                west = min(west, xs[i])
                east = max(east, xs[i])
                north = min(north, ys[i])
                south = max(south, ys[i])
            }
        }
        fun visible(frame: MapFrame) = west <= frame.right && east >= frame.left &&
            south >= frame.top && north <= frame.bottom
    }
    private val blocks = (0 until xs.lastIndex step 128).map { start ->
        Block(start, min(start + 128, xs.lastIndex), xs, ys)
    }

    fun trace(path: Path, frame: MapFrame, end: Int = xs.lastIndex, start: Int = 0): Boolean {
        path.rewind()
        var connected = false
        for (block in blocks) {
            if (block.start >= end) break
            if (block.end <= start) continue
            if (!block.visible(frame)) {
                connected = false
                continue
            }
            for (i in max(start, block.start) + 1..min(block.end, end)) {
                if (min(xs[i - 1], xs[i]) > frame.right || max(xs[i - 1], xs[i]) < frame.left ||
                    min(ys[i - 1], ys[i]) > frame.bottom || max(ys[i - 1], ys[i]) < frame.top) {
                    connected = false
                    continue
                }
                if (!connected) path.moveTo(frame.x(xs[i - 1], ys[i - 1]), frame.y(xs[i - 1], ys[i - 1]))
                path.lineTo(frame.x(xs[i], ys[i]), frame.y(xs[i], ys[i]))
                connected = true
            }
        }
        return !path.isEmpty
    }
}

internal class MapStop(val place: Place, val color: Int) {
    val x = place.point.worldX()
    val y = place.point.worldY()
    val transfer = '、' in place.detail
}

/** Bus lines are drawn only for a selected journey. Sort stops by latitude for fast culling. */
internal class MapNetwork(legs: List<Leg>, stations: List<Place>, cities: List<Place>) {
    val lines = legs.filter { it.mode == Mode.METRO || it.mode == Mode.RAIL }.map(::MapLine)
    val cityStops = cities.map { MapStop(it, 0) }
    val railStops: List<MapStop>
    val busStops: List<MapStop>

    init {
        val colors = HashMap<Point, Int>()
        for (line in lines) for (point in line.leg.path) colors[point] = line.leg.color
        val rail = ArrayList<MapStop>()
        val bus = ArrayList<MapStop>()
        for (place in stations) {
            val list = if (place.detail.startsWith("公交")) bus else rail
            list.add(MapStop(place, colors[place.point] ?: 0))
        }
        rail.sortBy { it.y }
        bus.sortBy { it.y }
        railStops = rail
        busStops = bus
    }
}

internal inline fun List<MapStop>.visible(frame: MapFrame, draw: (MapStop) -> Unit) {
    var low = 0
    var high = size
    while (low < high) {
        val mid = (low + high) / 2
        if (this[mid].y < frame.top) low = mid + 1 else high = mid
    }
    for (index in low until size) {
        val stop = this[index]
        if (stop.y > frame.bottom) break
        if (stop.x in frame.left..frame.right) draw(stop)
    }
}
