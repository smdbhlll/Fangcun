package org.fangcun.map

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF

internal fun withAlpha(color: Int, alpha: Int) = (color and 0x00ffffff) or (alpha shl 24)

internal class MapPalette(val dark: Boolean) {
    val paper = if (dark) 0xff132425.toInt() else 0xfff2f6f1.toInt()
    val halo = if (dark) 0xff142628.toInt() else Color.WHITE
    val ink = if (dark) 0xffe3f1ed.toInt() else 0xff1d3836.toInt()
    val muted = if (dark) 0xffb8d4ce.toInt() else 0xff415c59.toInt()
    val grid = if (dark) 0x164ac0ad else 0x12245e52
}

internal fun lineColor(leg: Leg, dark: Boolean): Int = when {
    leg.mode.routeMode.cycling -> if (dark) 0xff6adceb.toInt() else 0xff007c92.toInt()
    leg.traffic.isNotEmpty() -> 0xff637d99.toInt()
    leg.mode == Mode.DRIVE -> if (dark) 0xff41d3b0.toInt() else 0xff047966.toInt()
    leg.mode == Mode.WALK -> if (dark) 0xff83c7ff.toInt() else 0xff2871d3.toInt()
    leg.color != 0 -> withAlpha(leg.color, 255)
    leg.mode == Mode.BUS -> 0xffda792a.toInt()
    else -> 0xff10987e.toInt()
}

internal data class TileDraw(val bitmap: Bitmap, val crop: Rect, val out: RectF, val streets: List<Place> = emptyList())
internal class TileBatch {
    val images = ArrayList<TileDraw>()
    var complete = false
}

/** The render thread reads only this snapshot. Labels and picking use the same visible stops. */
internal class MapScene(
    val view: MapFrame, val tiles: TileBatch, val network: MapNetwork, val route: List<MapLine>,
    val palette: MapPalette, showTiles: Boolean, showLines: Boolean, val dense: Boolean,
    vehicle: Boolean, road: RoadTracker?
) {
    val dark get() = palette.dark
    val transit = !vehicle && (showLines || route.isNotEmpty())
    val showNetwork = !vehicle && (showLines || !tiles.complete)
    val cities = view.zoom < 9.2 && network.cityStops.isNotEmpty()
    val covered = if (showLines) emptyList() else tiles.images.map { it.out }
    val weight = if (!showNetwork || cities) 0f else ((view.zoom - 8.5) * 0.66).toFloat().coerceIn(1.2f, 4.2f)
    val alpha = when {
        route.isNotEmpty() -> 64
        showTiles -> 228
        else -> 244
    }
    private val active = route.indexOfFirst { it.leg === road?.leg && !it.leg.straightLine }
    private val progress = if (active >= 0) road?.state else null
    private val match = progress?.projected
    private val filter = (if (dark) 1 else 0) + (if (transit) 2 else 0)

    // Same order as Camera::new and NativeMap_draw in Rust. Keep world coordinates double precision.
    val params = doubleArrayOf(
        view.cx, view.cy, view.size, view.originX.toDouble(), view.originY.toDouble(), view.cosine, view.sine,
        view.density.toDouble(), view.zoom, view.left, view.top, view.right, view.bottom,
        palette.paper.toDouble(), palette.halo.toDouble(), palette.grid.toDouble(), weight.toDouble(),
        alpha.toDouble(), filter.toDouble(), if (showLines) 0.0 else 1.0, active.toDouble(),
        progress?.takeIf { it.projected != null }?.segment?.toDouble() ?: -1.0,
        match?.worldX() ?: 0.0, match?.worldY() ?: 0.0
    )

    fun sameImage(other: MapScene) = network === other.network && route === other.route && dense == other.dense &&
        params.contentEquals(other.params) && tiles.images == other.tiles.images

    class Symbol(val stop: MapStop, val bus: Boolean, val radius: Float, val color: Int) {
        inline fun circles(halo: Int, draw: (Float, Int) -> Unit) {
            draw(radius + if (bus) 1f else 0.9f, halo)
            draw(radius, color)
            if (!bus) draw(radius * 0.52f, halo)
        }
    }

    val stops by lazy {
        val result = ArrayList<Symbol>()
        if (weight == 0f || view.zoom < 10.0) return@lazy result
        fun hidden(stop: MapStop) = covered.any { it.contains(view.tileX(stop.x), view.tileY(stop.y)) }
        if (view.zoom >= (if (dense) 14.2 else 15.5)) {
            network.busStops.visible(view) { stop ->
                if (!hidden(stop)) result.add(Symbol(stop, true, 2.4f, 0xff428e8e.toInt()))
            }
        }
        network.railStops.visible(view) { stop ->
            if ((!stop.transfer && view.zoom < 11.1) || hidden(stop)) return@visible
            val radius = (if (stop.transfer) 1.25f else 0.6f) + weight
            val color = if (stop.transfer || stop.color == 0) palette.ink else withAlpha(stop.color, 255)
            result.add(Symbol(stop, false, radius, if (route.isEmpty()) color else withAlpha(color, 130)))
        }
        result
    }

    fun circles(): DoubleArray {
        val data = DoubleArray(stops.sumOf { if (it.bus) 8 else 12 })
        var i = 0
        for (symbol in stops) {
            val x = view.tileX(symbol.stop.x).toDouble()
            val y = view.tileY(symbol.stop.y).toDouble()
            symbol.circles(palette.halo) { radius, color ->
                data[i++] = x
                data[i++] = y
                data[i++] = (radius * view.density).toDouble()
                data[i++] = color.toDouble()
            }
        }
        return data
    }

    fun pack(lines: List<MapLine>): DoubleArray {
        val data = DoubleArray(lines.sumOf { 3 + it.leg.path.size * 2 })
        var offset = 0
        for (line in lines) offset = line.pack(data, offset, lineColor(line.leg, dark))
        return data
    }

    fun tileRects(): DoubleArray {
        val data = DoubleArray(tiles.images.size * 9)
        var i = 0
        for ((bitmap, crop, out) in tiles.images) {
            data[i++] = out.left.toDouble()
            data[i++] = out.top.toDouble()
            data[i++] = out.right.toDouble()
            data[i++] = out.bottom.toDouble()
            data[i++] = crop.left.toDouble() / bitmap.width
            data[i++] = crop.top.toDouble() / bitmap.height
            data[i++] = crop.right.toDouble() / bitmap.width
            data[i++] = crop.bottom.toDouble() / bitmap.height
            data[i++] = bitmap.generationId.toDouble()
        }
        return data
    }
}
