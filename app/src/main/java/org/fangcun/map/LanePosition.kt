package org.fangcun.map

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

/** Directions with a single carriageway centreline. A two-way street centre is not a lane reference. */
internal class LaneAtlas(data: JSONObject) {
    internal class Road(val id: Long, val layout: LaneGuide, val widths: List<Double>?, val usable: Boolean) {
        fun lane(offset: Double, accuracy: Float): Int? {
            if (!usable || !offset.isFinite() || !accuracy.isFinite() || accuracy <= 0 || accuracy > 1.2f) return null
            fun locate(widths: List<Double>): Int? {
                var left = -widths.sum() / 2
                val uncertainty = accuracy + 0.45
                for ((i, width) in widths.withIndex()) {
                    if (offset - uncertainty > left && offset + uncertainty < left + width) return i + 1
                    left += width
                }
                return null
            }
            if (widths != null) return locate(widths)
            // Only accept the same lane across a range of plausible widths.
            val count = layout.lanes.size
            val narrow = locate(List(count) { 3.0 }) ?: return null
            return narrow.takeIf { locate(List(count) { 3.8 }) == it }
        }
    }

    internal class Match(val road: Road, val offset: Double, val heading: Double)
    private class Segment(val road: Road, val a: Point, val b: Point) {
        val scale = 111195.0 * cos(Math.toRadians(a.lat))
        val dx = (b.lon - a.lon) * scale
        val dy = (b.lat - a.lat) * 111195.0
        val length = hypot(dx, dy)
        val heading = a.bearingTo(b)
        val south = minOf(a.lat, b.lat) - 0.00016
        val north = maxOf(a.lat, b.lat) + 0.00016
    }
    private val segments = mutableListOf<Segment>()

    init {
        val ways = data.getJSONArray("elements")
        val types = setOf("motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential")
        for (i in 0 until ways.length()) {
            val way = ways.getJSONObject(i)
            val tags = way.optJSONObject("tags") ?: continue
            if (tags.optString("highway").removeSuffix("_link") !in types) continue
            val oneWay = tags.optString("oneway")
            if (oneWay !in setOf("yes", "1", "true", "-1")) continue
            val count = tags.optString("lanes").toIntOrNull()?.takeIf { it in 2..10 } ?: continue
            val shape = way.optJSONArray("geometry") ?: continue
            val turns = tags.optString("turn:lanes").split('|').takeIf { it.size == count }
            val lanes = List(count) { index ->
                val arrows = turns?.get(index)?.split(';')?.mapNotNull { arrow[it] }?.joinToString("").orEmpty()
                Lane(arrows.ifBlank { "–" }, false)
            }
            val widths = when {
                tags.has("width:lanes") -> tags.optString("width:lanes").split('|').map { it.toDoubleOrNull() ?: 0.0 }
                tags.has("width") -> List(count) { tags.optDouble("width", 0.0) / count }
                else -> null
            }
            val usable = (widths == null || widths.size == count && widths.all { it in 2.6..4.2 }) &&
                tags.optString("lane_markings") != "no" && !tags.has("lanes:conditional") &&
                !tags.has("junction") && !tags.has("tunnel") && !tags.has("construction") &&
                !tags.has("lanes:both_ways") && !tags.has("lanes:backward") && tags.optString("cycleway:left") != "lane" &&
                tags.optString("cycleway:right") != "lane" && tags.optString("cycleway") != "lane"
            val road = Road(way.getLong("id"), LaneGuide(0, lanes), widths, usable)
            var previous: Point? = null
            for (j in 0 until shape.length()) {
                val pos = shape.getJSONObject(if (oneWay == "-1") shape.length() - 1 - j else j)
                val point = Point(pos.getDouble("lat"), pos.getDouble("lon"))
                val a = previous
                if (a != null && a != point) segments.add(Segment(road, a, point))
                previous = point
            }
        }
    }

    /** Associate the route with a road first, then measure the unsnapped fix perpendicular to it. */
    fun match(route: Point, heading: Double, fix: Point): Match? {
        var best = 3.0
        var match: Match? = null
        for (s in segments) {
            if (route.lat !in s.south..s.north || angleError(s.heading, heading) > 20) continue
            val x = (route.lon - s.a.lon) * s.scale
            val y = (route.lat - s.a.lat) * 111195.0
            val along = (x * s.dx + y * s.dy) / s.length
            val lateral = (x * s.dy - y * s.dx) / s.length
            val gap = hypot(lateral, along - along.coerceIn(0.0, s.length))
            if (gap > 3) continue
            if (match != null && match.road !== s.road) return null
            if (gap >= best) continue
            best = gap
            val east = (fix.lon - s.a.lon) * s.scale
            val north = (fix.lat - s.a.lat) * 111195.0
            match = Match(s.road, (east * s.dy - north * s.dx) / s.length, s.heading)
        }
        return match
    }

    companion object {
        private val arrow = mapOf("through" to "↑", "left" to "←", "right" to "→", "reverse" to "↶",
            "slight_left" to "↖", "slight_right" to "↗", "sharp_left" to "↙", "sharp_right" to "↘")
    }
}

private fun angleError(a: Double, b: Double) = abs((a - b + 540) % 360 - 180)

/** Discard the estimate on a weak fix or a lane boundary. Never substitute a recommended lane. */
internal class LanePosition {
    private var roadId = 0L
    private var candidate: Int? = null
    private var count = 0
    private var since = 0L
    private var last = 0L

    fun reset() {
        count = 0
        candidate = null
    }

    fun update(match: LaneAtlas.Match?, course: Float?, accuracy: Float, now: Long): Int? {
        if (match == null || course == null || !course.isFinite() || angleError(course.toDouble(), match.heading) > 12) {
            reset()
            return null
        }
        val lane = match.road.lane(match.offset, accuracy)
        if (lane == null || match.road.id != roadId || lane != candidate || now - last !in 1..2100) {
            since = now
            roadId = match.road.id
            candidate = lane
            count = 0
        }
        last = now
        count++
        return lane?.takeIf { count >= 3 && now - since >= 1000 }
    }
}
