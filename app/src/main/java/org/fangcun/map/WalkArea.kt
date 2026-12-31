package org.fangcun.map

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

/** OSM node identity preserves grade separation even where two roads cross on screen. */
internal class WalkArea(val center: Point, val radius: Int, data: JSONObject) {
    private class Vertex(val point: Point)
    private class Segment(val a: Vertex, val b: Vertex, val street: String, val steps: Boolean, val passage: Passage?)
    private class Snap(val segment: Segment, val fraction: Double, val vertex: Vertex)
    private class Edge(override val start: Vertex, override val end: Vertex, val name: String,
        override val length: Double) : WalkEdge<Vertex>
    private val segments = mutableListOf<Segment>()
    val roads = mutableListOf<MapLine>()
    val carLanes = LaneAtlas(data)
    val date = data.optJSONObject("osm3s")?.optString("timestamp_osm_base")?.take(10).orEmpty()
    private val xScale = 111195.0 * cos(Math.toRadians(center.lat))

    init {
        require(!data.has("remark")) { "路网服务未返回完整数据，请稍后重试" }
        val nodes = HashMap<Long, Vertex>()
        val ways = data.getJSONArray("elements")
        val types = setOf("footway", "pedestrian", "path", "corridor", "steps", "living_street", "residential", "service",
            "unclassified", "tertiary", "tertiary_link", "secondary", "secondary_link", "primary", "primary_link", "track")

        val noSidewalk = setOf("no", "none", "separate")
        for (i in 0 until ways.length()) {
            val way = ways.getJSONObject(i)
            val tags = way.optJSONObject("tags") ?: continue
            val type = tags.optString("highway")
            val foot = tags.optString("foot", tags.optString("access", "yes"))
            if (type !in types || foot !in publicAccess || tags.optString("motorroad") == "yes" ||
                tags.optString("area") == "yes" || tags.has("construction") || tags.has("foot:conditional")) continue
            if (!tags.has("foot") && (tags.has("access:conditional") || tags.optString("sidewalk") in noSidewalk ||
                    tags.optString("sidewalk:left") in noSidewalk && tags.optString("sidewalk:right") in noSidewalk)) continue
            val stairs = type == "steps"
            val name = tags.optString("name:zh").ifBlank { tags.optString("name") }
            val label = name.ifBlank { "步行道" }
            val access = Passage(tags)
            if (!access.forward && !access.backward) continue
            val passage = access.takeIf { it.facility.isNotEmpty() || !it.forward || !it.backward }
            val ids = way.getJSONArray("nodes")
            val coords = way.getJSONArray("geometry")
            val points = ArrayList<Point>()
            var previous: Vertex? = null
            for (j in 0 until ids.length()) {
                val v = nodes.getOrPut(ids.getLong(j)) {
                    val xy = coords.getJSONObject(j)
                    Vertex(Point(xy.getDouble("lat"), xy.getDouble("lon")))
                }
                val a = previous
                if (a != null && a !== v && a.point != v.point) {
                    segments.add(Segment(a, v, label, stairs, passage))
                }
                points.add(v.point)
                previous = v
            }
            if (points.size > 1) roads.add(MapLine(Leg(Mode.WALK, name, path = points)))
        }
        require(segments.isNotEmpty()) { "此范围内没有可用步行道路" }
    }

    private fun snap(p: Point, avoidSteps: Boolean): Snap {
        require(center.distanceTo(p) <= radius) { "起点或终点超出离线包范围，请重新下载周边路网" }
        var closest: Snap? = null
        var best = 75.0
        for (s in segments) {
            if (avoidSteps && s.steps) continue
            val a = s.a.point
            val b = s.b.point
            val dx = (b.lon - a.lon) * xScale
            val dy = (b.lat - a.lat) * 111195.0
            val x = (p.lon - a.lon) * xScale
            val y = (p.lat - a.lat) * 111195.0
            val t = ((x * dx + y * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
            val gap = hypot(x - dx * t, y - dy * t)
            if (gap >= best) continue
            best = gap
            val v = when (t) {
                0.0 -> s.a
                1.0 -> s.b
                else -> Vertex(Point(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t))
            }
            closest = Snap(s, t, v)
        }
        return requireNotNull(closest) { "选点距离可用步道超过 75 米，请靠近道路选点" }
    }

    fun route(start: Place, end: Place, avoidSteps: Boolean): Journey {
        val from = snap(start.point, avoidSteps)
        val to = snap(end.point, avoidSteps)
        val graph = HashMap<Vertex, MutableList<Edge>>()
        fun connect(a: Vertex, b: Vertex, road: Segment) {
            if (a === b) return
            val length = hypot((a.point.lon - b.point.lon) * xScale, (a.point.lat - b.point.lat) * 111195.0)
            val passage = road.passage
            fun label(reverse: Boolean) = if (passage == null || passage.facility.isBlank()) road.street
                else passage.description(reverse)
            if (passage?.forward != false) graph.getOrPut(a) { mutableListOf() }.add(Edge(a, b, label(false), length))
            if (passage?.backward != false) graph.getOrPut(b) { mutableListOf() }.add(Edge(b, a, label(true), length))
        }
        // Split the two nearest segments at the actual projections, including a shared segment.
        val cuts = listOf(from, to).sortedBy { it.fraction }
        for (s in segments) {
            if (avoidSteps && s.steps) continue
            var a = s.a
            for (cut in cuts) if (cut.segment === s) {
                connect(a, cut.vertex, s)
                a = cut.vertex
            }
            connect(a, s.b, s)
        }
        val edges = WalkPaths(graph, from.vertex, to.vertex).to(to.vertex)
        val length = edges.sumOf { it.length }.roundToInt()
        require(length >= 2) { "离线范围内没有连通步道，请调整选点或扩大范围" }
        val points = listOf(from.vertex.point) + edges.map { it.end.point }
        val steps = mutableListOf<RoadStep>()
        for ((index, edge) in edges.withIndex()) {
            val p = points[index]
            val bearing = p.bearingTo(points[index + 1])
            val delta = if (index == 0) 0.0 else (bearing - points[index - 1].bearingTo(p) + 540) % 360 - 180
            if (index > 0 && abs(delta) < 40 && edge.name == edges[index - 1].name) continue
            val turn = when {
                index == 0 -> "出发"
                abs(delta) >= 155 -> "掉头"
                delta >= 40 -> "右转"
                delta <= -40 -> "左转"
                else -> "直行"
            }
            steps.add(RoadStep(index, "$turn，沿${edge.name}步行", turn, edge.name))
        }
        val meters = length + start.point.distanceTo(points.first()) + end.point.distanceTo(points.last())
        val leg = Leg(Mode.WALK, "离线步行", start.name, end.name, path = points, meters = meters,
            minutes = (meters + 74) / 75, steps = steps, instructions = steps.map { it.instruction },
            accessStart = start.point, accessEnd = end.point)
        return Journey(listOf(leg), leg.minutes, "离线步行", walkSource = WalkSource.LOCAL, avoidSteps = avoidSteps,
            note = "基于已下载的 OSM 步道，起终点按附近道路匹配。通行限制和临时封闭以现场为准。")
    }
}
