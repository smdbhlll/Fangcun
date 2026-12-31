package org.fangcun.map

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/** The direction of an escalator is relative to the OSM way, independently of the slope. */
internal class Passage(tags: JSONObject) {
    private val highway = tags.optString("highway")
    private val conveyor = tags.optString("conveying")
    private val moving = conveyor in setOf("yes", "forward", "backward", "reversible")
    private val floor = tags.optString("level")
    private val incline = tags.optString("incline").let {
        when (it) {
            "up" -> 1
            "down" -> -1
            else -> (it.removeSuffix("%").toDoubleOrNull() ?: 0.0).compareTo(0.0)
        }
    }
    private val tunnel = tags.optString("tunnel") == "yes" || tags.optString("location") == "underground"
    val facility = when {
        highway == "steps" && moving -> "自动扶梯"
        highway == "steps" -> "楼梯"
        moving -> "自动步道"
        highway == "corridor" || tags.optString("indoor") in setOf("corridor", "yes") -> "室内通道"
        tunnel || (floor.toIntOrNull() ?: 0) < 0 -> "地下通道"
        else -> ""
    }
    private val way = tags.optString("oneway:foot").ifBlank {
        if (highway == "steps") tags.optString("oneway") else ""
    }
    val forward = conveyor != "backward" && way != "-1" && tags.optString("foot:forward", "yes") in publicAccess
    val backward = conveyor != "forward" && way !in setOf("yes", "1", "true") &&
        tags.optString("foot:backward", "yes") in publicAccess

    fun description(reverse: Boolean): String {
        val slope = if (reverse) -incline else incline
        val action = when {
            slope == 0 || highway != "steps" -> facility
            slope > 0 -> "上行$facility"
            else -> "下行$facility"
        }
        val level = if (floor.isBlank()) "" else " · 楼层 $floor"
        return action + level
    }
}

internal val publicAccess = setOf("yes", "designated", "permissive", "official")

internal data class StationStep(val path: List<Point>, val instruction: String, val meters: Int)
internal data class StationPath(val from: String, val to: String, val steps: List<StationStep>) {
    val meters = steps.sumOf { it.meters }
    val title = "$from → $to"
    val journey = Journey(listOf(Leg(Mode.WALK, title, from, to, meters = meters,
        path = listOf(steps.first().path.first()) + steps.flatMap { it.path.drop(1) },
        instructions = steps.map { it.instruction })), 0, "站内引导")
}

/** Keep only facilities connected by node identity to this station's actual entrances. */
internal class StationWalks(station: Place, known: List<Gate>, data: JSONObject) {
    private class Link(override val start: Long, override val end: Long, val label: String,
                       override val length: Double) : WalkEdge<Long> {
        fun flipped() = Link(end, start, label, length)
    }
    private val points = mutableMapOf<Long, Point>()
    private val gates = mutableMapOf<Long, String>()
    private val graph = mutableMapOf<Long, MutableList<Link>>()
    private val reverse = mutableMapOf<Long, MutableList<Link>>()
    private val neighbors = mutableMapOf<Long, MutableSet<Long>>()
    val paths: List<StationPath>
    val date = data.optJSONObject("osm3s")?.optString("timestamp_osm_base")?.take(10).orEmpty()

    init {
        require(!data.has("remark")) { "站内数据不完整，请稍后重试" }
        val elements = data.getJSONArray("elements")
        for (i in 0 until elements.length()) {
            val item = elements.getJSONObject(i)
            val tags = item.optJSONObject("tags") ?: continue
            val access = tags.optString("foot", tags.optString("access", "yes"))
            if (access !in publicAccess && access != "customers") continue
            if (tags.has("construction") || tags.has("access:conditional") || tags.has("foot:conditional")) continue
            if (item.optString("type") == "node") {
                if (tags.optString("railway") != "subway_entrance") continue
                val p = Point(item.getDouble("lat"), item.getDouble("lon"))
                val gate = known.firstOrNull { (it.point?.distanceTo(p) ?: Int.MAX_VALUE) <= 5 }
                val name = tags.optString("name:zh").ifBlank { tags.optString("name") }.removeSuffix("站")
                if (gate == null && (name.isBlank() || name != station.name.removeSuffix("站"))) continue
                val ref = tags.optString("ref")
                val title = gate?.name ?: if (ref.isNotBlank()) ref.removeSuffix("口") + "口"
                    else "${station.point.directionTo(p)}侧入口"
                gates[item.getLong("id")] = title
            } else if (tags.optString("area") != "yes") {
                addWay(item, Passage(tags))
            }
        }
        val ends = neighbors.filter { (id, adjacent) -> id in gates || adjacent.size == 1 }.keys
        val results = mutableListOf<StationPath>()
        for ((id, gate) in gates) {
            if (id !in neighbors) continue
            val out = WalkPaths(graph, id)
            val back = WalkPaths(reverse, id)
            for (target in ends) {
                if (target == id) continue
                val direction = points.getValue(id).directionTo(points.getValue(target))
                val title = gates[target] ?: "${direction}侧通道尽头"
                makePath(gate, title, out.to(target))?.let(results::add)
                if (target !in gates) {
                    val links = back.to(target).asReversed().map { it.flipped() }
                    makePath(title, gate, links)?.let(results::add)
                }
            }
        }
        paths = results.sortedWith(compareByDescending<StationPath> { it.from in gates.values && it.to in gates.values }
            .thenByDescending { it.steps.size }.thenBy { it.meters })
    }

    private fun addWay(item: JSONObject, passage: Passage) {
        if (passage.facility.isBlank()) return
        val nodes = item.getJSONArray("nodes")
        if (nodes.length() < 2 || nodes.getLong(0) == nodes.getLong(nodes.length() - 1)) return
        val geometry = item.getJSONArray("geometry")
        for (i in 0 until nodes.length()) {
            val id = nodes.getLong(i)
            val xy = geometry.getJSONObject(i)
            points[id] = Point(xy.getDouble("lat"), xy.getDouble("lon"))
            if (i == 0) continue
            val prev = nodes.getLong(i - 1)
            if (prev == id) continue
            val length = points.getValue(prev).distanceTo(points.getValue(id)).coerceAtLeast(1).toDouble()
            if (passage.forward) connect(Link(prev, id, passage.description(false), length))
            if (passage.backward) connect(Link(id, prev, passage.description(true), length))
        }
    }

    private fun connect(link: Link) {
        graph.getOrPut(link.start) { mutableListOf() }.add(link)
        reverse.getOrPut(link.end) { mutableListOf() }.add(link.flipped())
        neighbors.getOrPut(link.start) { mutableSetOf() }.add(link.end)
        neighbors.getOrPut(link.end) { mutableSetOf() }.add(link.start)
    }

    private fun makePath(from: String, to: String, links: List<Link>): StationPath? {
        if (links.isEmpty()) return null
        val steps = mutableListOf<StationStep>()
        var first = 0
        for ((i, edge) in links.withIndex()) {
            val next = links.getOrNull(i + 1)
            val a = points.getValue(edge.start)
            val b = points.getValue(edge.end)
            val angle = if (next == null) 0.0 else (b.bearingTo(points.getValue(next.end)) - a.bearingTo(b) + 540) % 360 - 180
            if (next?.label == edge.label && abs(angle) < 45) continue
            val part = links.subList(first, i + 1)
            val path = part.map { points.getValue(it.start) } + b
            val meters = part.sumOf { it.length }.roundToInt()
            steps.add(StationStep(path, "${edge.label} · 向${path.first().directionTo(b)}", meters))
            first = i + 1
        }
        return StationPath(from, to, steps)
    }
}
